package com.vidgrab.app.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.vidgrab.app.network.Net
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import kotlin.coroutines.coroutineContext

object Updater {

    const val GITHUB_OWNER = "wegalad-netizen"
    const val GITHUB_REPO = "snapvault"

    data class Release(
        val tagName: String,
        val versionName: String,
        val notes: String,
        val apkUrl: String,
        val apkName: String
    )

    fun localVersion(context: Context): String {
        return try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            info.versionName ?: "0.0.0"
        } catch (e: Exception) {
            "0.0.0"
        }
    }

    fun isNewer(remote: String, local: String): Boolean {
        fun parts(v: String): List<Int> =
            v.trim().trimStart('v', 'V').split('.', '-')
                .map { part -> part.takeWhile { it.isDigit() }.toIntOrNull() ?: 0 }
        val r = parts(remote)
        val l = parts(local)
        val len = maxOf(r.size, l.size)
        for (i in 0 until len) {
            val rv = r.getOrElse(i) { 0 }
            val lv = l.getOrElse(i) { 0 }
            if (rv != lv) return rv > lv
        }
        return false
    }

    suspend fun checkLatest(context: Context): Release? = withContext(Dispatchers.IO) {
        if (!com.vidgrab.app.BuildConfig.UPDATER_ENABLED) return@withContext null
        val url = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"
        val headers = mapOf(
            "User-Agent" to "SnapVault/${localVersion(context)}",
            "Accept" to "application/vnd.github+json"
        )
        val requestBuilder = Request.Builder().url(url)
        for ((k, v) in headers) requestBuilder.header(k, v)
        val request = requestBuilder.get().build()
        val (_, body) = Net.fetchTextShort(request)
        val json = JSONObject(body)
        val tag = json.optString("tag_name")
        val name = json.optString("name").ifBlank { tag }
        val notes = json.optString("body")
        val assets = json.optJSONArray("assets")
        var apkUrl: String? = null
        var apkName = "SnapVault.apk"
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val assetName = a.optString("name")
                if (assetName.endsWith(".apk", ignoreCase = true)) {
                    apkUrl = a.optString("browser_download_url")
                    apkName = assetName
                    // Prefer a release asset over a debug asset when both exist.
                    if (!assetName.contains("debug", ignoreCase = true)) break
                }
            }
        }
        val urlValue = apkUrl ?: return@withContext null
        // Only ever download updates from GitHub: a compromised/odd release JSON
        // must not be able to point the updater at an arbitrary host.
        val host = runCatching { Uri.parse(urlValue).host?.lowercase() }.getOrNull()
        val trustedHost = host != null && (
            host == "github.com" || host.endsWith(".github.com") ||
                host == "githubusercontent.com" || host.endsWith(".githubusercontent.com")
            )
        if (!trustedHost) return@withContext null
        Release(
            tagName = tag,
            versionName = name.ifBlank { tag },
            notes = notes,
            apkUrl = urlValue,
            apkName = apkName
        )
    }

    suspend fun downloadApk(
        context: Context,
        release: Release,
        onProgress: (Float?) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val dest = File(dir, release.apkName)
        if (dest.exists()) dest.delete()
        val request = Request.Builder()
            .url(release.apkUrl)
            .header("User-Agent", "SnapVault/${localVersion(context)}")
            .get().build()
        Net.executeDownload(request).use { resp ->
            if (!resp.isSuccessful) throw IOException("Update download failed: HTTP ${resp.code}")
            val body = resp.body ?: throw IOException("Empty update response")
            val total = body.contentLength().takeIf { it > 0 } ?: -1L
            body.byteStream().use { input ->
                dest.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var downloaded = 0L
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        downloaded += read
                        onProgress(if (total > 0) downloaded.toFloat() / total.toFloat() else null)
                    }
                }
            }
        }
        if (!verifyApk(context, dest)) {
            dest.delete()
            throw IOException("Update APK failed verification (wrong app or signing certificate)")
        }
        dest
    }

    /**
     * True when [apk] is this same app and signed with a certificate this install
     * trusts. Guards against corrupted downloads and spoofed update assets.
     */
    fun verifyApk(context: Context, apk: File): Boolean {
        if (!apk.exists() || apk.length() == 0L) return false
        return try {
            val pm = context.packageManager
            val archive = pm.getPackageArchiveInfo(
                apk.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES
            ) ?: return false
            if (archive.packageName != context.packageName) return false
            val installed = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            val localCerts = installed.signingInfo?.apkContentsSigners.orEmpty().map { it.toByteArray() }
            val remoteCerts = archive.signingInfo?.apkContentsSigners.orEmpty().map { it.toByteArray() }
            localCerts.isNotEmpty() && remoteCerts.any { r -> localCerts.any { l -> l.contentEquals(r) } }
        } catch (e: Exception) {
            false
        }
    }

    fun canInstall(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else true
    }

    /** Launches the system installer (or the unknown-apps permission screen first). */
    fun install(context: Context, apk: File) {
        if (!canInstall(context)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            return
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        context.startActivity(intent)
    }
}
