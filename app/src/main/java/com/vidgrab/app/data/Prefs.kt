package com.vidgrab.app.data

import android.content.Context

object DownloadPrefs {
    private const val PREFS = "snapvault_settings"
    private const val KEY_WIFI_ONLY = "wifi_only"

    fun wifiOnly(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_WIFI_ONLY, false)

    fun setWifiOnly(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_WIFI_ONLY, enabled).apply()
    }
}

/**
 * Optional per-platform cookies (from a browser the user is logged into),
 * used to read age-restricted / login-walled videos. Stored only on-device.
 */
object CookieStore {
    private const val PREFS = "snapvault_cookies"

    fun save(context: Context, platform: Platform, raw: String): Int {
        val normalized = normalize(raw, platform)
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(key(platform), normalized).apply()
        return if (normalized.isEmpty()) 0 else normalized.split(";").size
    }

    fun get(context: Context?, platform: Platform): String? {
        if (context == null) return null
        val value = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(key(platform), null)
        return value?.takeIf { it.isNotBlank() }
    }

    fun hasAny(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return Platform.entries.any { !prefs.getString(key(it), null).isNullOrBlank() }
    }

    fun clearAll(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().clear().apply()
    }

    private fun key(platform: Platform) = "cookies_${platform.name}"

    /** Accepts a raw Cookie header ("a=b; c=d") or a Netscape cookies.txt export. */
    fun normalize(raw: String, platform: Platform): String {
        var text = raw.trim()
        if (text.startsWith("Cookie:", ignoreCase = true)) {
            text = text.substring("Cookie:".length).trim()
        }
        val domainHint = when (platform) {
            Platform.YOUTUBE -> "youtube"
            Platform.TIKTOK -> "tiktok"
            Platform.FACEBOOK -> "facebook"
            Platform.UNKNOWN -> ""
        }
        val pairs = mutableListOf<String>()
        for (line in text.lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            if (trimmed.contains("\t")) {
                // Netscape cookies.txt: domain, tailmatch, path, secure, expiry, name, value
                val fields = trimmed.split("\t")
                if (fields.size >= 7) {
                    if (domainHint.isNotEmpty() && !fields[0].contains(domainHint)) continue
                    pairs.add("${fields[5].trim()}=${fields[6].trim()}")
                }
                continue
            }
            for (part in trimmed.split(";")) {
                val p = part.trim()
                val eq = p.indexOf('=')
                if (eq > 0) pairs.add(p)
            }
        }
        return pairs.joinToString("; ")
    }

    /** Parses a normalized "a=b; c=d" cookie string into pairs. */
    fun parsePairs(cookieHeader: String?): Map<String, String> {
        if (cookieHeader.isNullOrBlank()) return emptyMap()
        val result = linkedMapOf<String, String>()
        for (part in cookieHeader.split(";")) {
            val p = part.trim()
            val eq = p.indexOf('=')
            if (eq > 0) result[p.substring(0, eq).trim()] = p.substring(eq + 1).trim()
        }
        return result
    }
}
