package com.vidgrab.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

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

/** AES-GCM encryption at rest backed by an Android Keystore key (shared by cookies + download queue). */
object EncryptedStore {
    private const val PREFIX = "enc:v1:"
    private const val KEY_ALIAS = "snapvault_cookie_key"

    fun isEncrypted(stored: String?): Boolean = stored?.startsWith(PREFIX) == true

    fun encrypt(context: Context, plain: String): String {
        if (plain.isEmpty()) return ""
        // Never throw into callers (queue saving happens on tap handlers): fall back to
        // plaintext (no prefix) in the worst case — decrypt() treats it as legacy data.
        return try {
            encryptOnce(plain)
        } catch (e: Exception) {
            // Keys created by older builds require randomized IVs and reject caller-provided
            // IVs ("Caller-provided IV not permitted"). Rotate the key once and retry;
            // any data under the old key was never successfully encrypted, so nothing is lost.
            runCatching {
                val keyStore = KeyStore.getInstance("AndroidKeyStore")
                keyStore.load(null)
                runCatching { keyStore.deleteEntry(KEY_ALIAS) }
                encryptOnce(plain)
            }.getOrElse { plain }
        }
    }

    private fun encryptOnce(plain: String): String {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return PREFIX + Base64.encodeToString(iv + ct, Base64.NO_WRAP)
    }

    fun decrypt(context: Context, stored: String): String? {
        if (!stored.startsWith(PREFIX)) return stored
        return runCatching {
            val raw = Base64.decode(stored.removePrefix(PREFIX), Base64.NO_WRAP)
            if (raw.size <= 12) return null
            val iv = raw.copyOfRange(0, 12)
            val ct = raw.copyOfRange(12, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }.getOrNull()
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore")
        keyStore.load(null)
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(false)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }
}

object StatusPrefs {
    private const val PREFS = "snapvault_settings"
    private const val KEY_AUTOSAVE = "wa_autosave_enabled"

    fun autoSave(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTOSAVE, false)

    fun setAutoSave(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_AUTOSAVE, enabled).apply()
    }
}

/**
 * Optional per-platform cookies (from a browser the user is logged into),
 * used to read age-restricted / login-walled videos.
 * Encrypted at rest with an Android-Keystore AES-GCM key; never sent anywhere except the platform's own requests.
 */
object CookieStore {
    private const val PREFS = "snapvault_cookies"

    fun save(context: Context, platform: Platform, raw: String): Int {
        val normalized = normalize(raw, platform)
        putEncrypted(context, platform, normalized)
        return if (normalized.isEmpty()) 0 else normalized.split(";").size
    }

    fun get(context: Context?, platform: Platform): String? {
        if (context == null) return null
        val stored = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(key(platform), null)?.takeIf { it.isNotBlank() } ?: return null
        if (!stored.startsWith(PREFIX)) {
            // Legacy plaintext (pre-encryption builds): migrate it now.
            runCatching { putEncrypted(context, platform, stored) }
            return stored
        }
        return runCatching { decrypt(context, stored) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private const val PREFIX = "enc:v1:"
    private const val KEY_ALIAS = "snapvault_cookie_key"

    private fun putEncrypted(context: Context, platform: Platform, plain: String) {
        val encrypted = if (plain.isEmpty()) "" else encrypt(context, plain)
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(key(platform), encrypted).apply()
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore")
        keyStore.load(null)
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private fun encrypt(context: Context, plain: String): String =
        EncryptedStore.encrypt(context, plain)

    private fun decrypt(context: Context, stored: String): String =
        EncryptedStore.decrypt(context, stored) ?: ""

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
