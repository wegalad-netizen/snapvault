package com.vidgrab.app.update

import android.content.Context
import com.vidgrab.app.network.Net
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Anonymous install counter via the public Abacus counter service.
 * Each install pings /hit exactly once (first launch, gated by a local flag);
 * after that only /info is read. No personal data or device IDs are sent.
 * Also provides the total GitHub release download count.
 */
object UserStats {
    private const val PREFS = "snapvault_stats"
    private const val KEY_REGISTERED = "counter_registered"
    private const val KEY_CACHED_USERS = "cached_users"
    private const val NAMESPACE = "snapvault"
    private const val COUNTER_KEY = "users"

    suspend fun userCount(context: Context): Long? = withContext(Dispatchers.IO) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val cached = prefs.getLong(KEY_CACHED_USERS, -1L).takeIf { it >= 0 }
        try {
            val headers = mapOf("User-Agent" to "SnapVault")
            val registered = prefs.getBoolean(KEY_REGISTERED, false)
            val endpoint = if (!registered) {
                "https://abacus.jasoncameron.dev/hit/$NAMESPACE/$COUNTER_KEY"
            } else {
                "https://abacus.jasoncameron.dev/info/$NAMESPACE/$COUNTER_KEY"
            }
            val (_, body) = Net.fetchTextShort(
                Net.newRequest(endpoint, headers).get().build()
            )
            val value = JSONObject(body).optLong("value", -1L)
            if (value >= 0) {
                prefs.edit()
                    .putBoolean(KEY_REGISTERED, true)
                    .putLong(KEY_CACHED_USERS, value)
                    .apply()
                value
            } else {
                cached
            }
        } catch (e: Exception) {
            cached
        }
    }

    suspend fun githubDownloads(): Long? = withContext(Dispatchers.IO) {
        try {
            val headers = mapOf(
                "User-Agent" to "SnapVault",
                "Accept" to "application/vnd.github+json"
            )
            val (_, body) = Net.fetchTextShort(
                Net.newRequest(
                    "https://api.github.com/repos/wegalad-netizen/snapvault/releases?per_page=100",
                    headers
                ).get().build()
            )
            val releases = JSONArray(body)
            var total = 0L
            for (i in 0 until releases.length()) {
                val assets = releases.optJSONObject(i)?.optJSONArray("assets") ?: continue
                for (j in 0 until assets.length()) {
                    val name = assets.optJSONObject(j)?.optString("name") ?: continue
                    if (name.endsWith(".apk")) {
                        total += assets.optJSONObject(j)?.optLong("download_count", 0L) ?: 0L
                    }
                }
            }
            total
        } catch (e: Exception) {
            null
        }
    }
}
