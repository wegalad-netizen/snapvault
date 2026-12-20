package com.vidgrab.app.download

import android.app.Notification
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.vidgrab.app.VidGrabApp
import com.vidgrab.app.data.DatabaseHelper
import com.vidgrab.app.data.DownloadPrefs
import com.vidgrab.app.data.HistoryItem
import com.vidgrab.app.extractors.UrlUtils
import com.vidgrab.app.data.FormatOption
import com.vidgrab.app.data.Platform
import com.vidgrab.app.data.VideoInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

data class QueuedDownload(
    val info: VideoInfo,
    val format: FormatOption,
    val includeSound: Boolean = true
)

/** Persists the queue (and a paused item) so downloads survive app restarts. */
object QueueStore {
    private const val PREFS = "snapvault_downloads"
    private const val KEY_QUEUE = "queue_json"
    private const val KEY_PAUSED = "paused_json"

    fun save(context: Context, queue: List<QueuedDownload>, paused: QueuedDownload?) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = JSONArray()
        for (q in queue) arr.put(serialize(q))
        // Signed download URLs are encrypted at rest (Android Keystore), never plaintext prefs.
        prefs.edit()
            .putString(KEY_QUEUE, com.vidgrab.app.data.EncryptedStore.encrypt(context, arr.toString()))
            .putString(
                KEY_PAUSED,
                paused?.let { com.vidgrab.app.data.EncryptedStore.encrypt(context, serialize(it).toString()) }
            )
            .apply()
    }

    fun load(context: Context): Pair<List<QueuedDownload>, QueuedDownload?> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val queue = mutableListOf<QueuedDownload>()
        val queueJson = prefs.getString(KEY_QUEUE, null)?.let {
            com.vidgrab.app.data.EncryptedStore.decrypt(context, it) ?: it
        }
        if (!queueJson.isNullOrBlank()) {
            runCatching {
                val arr = JSONArray(queueJson)
                for (i in 0 until arr.length()) {
                    deserialize(arr.getJSONObject(i))?.let { queue.add(it) }
                }
            }
        }
        val paused = prefs.getString(KEY_PAUSED, null)?.let { stored ->
            val s = com.vidgrab.app.data.EncryptedStore.decrypt(context, stored) ?: stored
            runCatching { deserialize(JSONObject(s)) }.getOrNull()
        }
        return queue to paused
    }

    private fun serialize(q: QueuedDownload): JSONObject {
        val info = q.info
        val f = q.format
        val infoObj = JSONObject()
            .put("platform", info.platform.name)
            .put("title", info.title)
            .put("sourceUrl", info.sourceUrl)
        info.author?.let { infoObj.put("author", it) }
        info.durationSeconds?.let { infoObj.put("duration", it) }
        info.thumbnailUrl?.let { infoObj.put("thumbnail", it) }

        val fmt = JSONObject()
            .put("id", f.id)
            .put("label", f.label)
            .put("kind", f.kind)
            .put("container", f.container)
            .put("headers", JSONObject(f.headers as Map<*, *>))
            .put("videoHeaders", JSONObject(f.videoHeaders as Map<*, *>))
            .put("audioHeaders", JSONObject(f.audioHeaders as Map<*, *>))
            .put("fallbacks", JSONArray(f.fallbackUrls))
        f.url?.let { fmt.put("url", it) }
        f.videoUrl?.let { fmt.put("videoUrl", it) }
        f.audioUrl?.let { fmt.put("audioUrl", it) }
        f.sizeBytes?.let { fmt.put("sizeBytes", it) }

        return JSONObject().put("info", infoObj).put("format", fmt)
            .put("includeSound", q.includeSound)
    }

    private fun deserialize(obj: JSONObject): QueuedDownload? {
        return try {
            val infoObj = obj.getJSONObject("info")
            val fmtObj = obj.getJSONObject("format")
            val platform = runCatching { Platform.valueOf(infoObj.optString("platform")) }
                .getOrDefault(Platform.UNKNOWN)
            val info = VideoInfo(
                platform = platform,
                title = infoObj.optString("title").ifBlank { "video" },
                author = infoObj.optString("author").takeIf { it.isNotBlank() },
                durationSeconds = if (infoObj.has("duration") && !infoObj.isNull("duration")) {
                    infoObj.optLong("duration")
                } else null,
                thumbnailUrl = infoObj.optString("thumbnail").takeIf { it.isNotBlank() },
                sourceUrl = infoObj.optString("sourceUrl"),
                formats = emptyList()
            )
            fun mapOf(name: String): Map<String, String> {
                val o = fmtObj.optJSONObject(name) ?: return emptyMap()
                val result = mutableMapOf<String, String>()
                val keys = o.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    result[k] = o.optString(k)
                }
                return result
            }
            val fallbacks = mutableListOf<String>()
            fmtObj.optJSONArray("fallbacks")?.let { a ->
                for (i in 0 until a.length()) fallbacks.add(a.optString(i))
            }
            val format = FormatOption(
                id = fmtObj.optString("id"),
                label = fmtObj.optString("label"),
                kind = fmtObj.optString("kind"),
                container = fmtObj.optString("container"),
                url = fmtObj.optString("url").takeIf { it.isNotBlank() },
                videoUrl = fmtObj.optString("videoUrl").takeIf { it.isNotBlank() },
                audioUrl = fmtObj.optString("audioUrl").takeIf { it.isNotBlank() },
                sizeBytes = if (fmtObj.has("sizeBytes") && !fmtObj.isNull("sizeBytes")) {
                    fmtObj.optLong("sizeBytes")
                } else null,
                headers = mapOf("headers"),
                videoHeaders = mapOf("videoHeaders"),
                audioHeaders = mapOf("audioHeaders"),
                fallbackUrls = fallbacks
            )
            QueuedDownload(info, format, obj.optBoolean("includeSound", true))
        } catch (e: Exception) {
            null
        }
    }
}

/**
 * Shared queue + UI state for background downloads. The UI enqueues here;
 * [DownloadService] processes items one at a time as a foreground service,
 * so downloads keep running (with a progress notification) even if the
 * app UI is closed. Queue and paused item are persisted across restarts.
 */
object DownloadHub {
    val state = DownloadUiState()

    private val queue = ArrayDeque<QueuedDownload>()

    @Volatile
    var currentRequest: QueuedDownload? = null
        private set

    @Volatile
    var pausedRequest: QueuedDownload? = null
        private set

    @Volatile
    var clipboardChecked: Boolean = false

    /** Invoked after each successful download (safe to call from any thread). */
    @Volatile
    var onFinished: (() -> Unit)? = null

    @Synchronized
    fun enqueue(context: Context, info: VideoInfo, format: FormatOption, includeSound: Boolean = true) {
        queue.addLast(QueuedDownload(info, format, includeSound))
        persist(context)
        state.queuedCount = queue.size
        startService(context)
    }

    @Synchronized
    fun takeNext(context: Context): QueuedDownload? {
        val next = if (queue.isEmpty()) null else queue.removeFirst()
        currentRequest = next
        state.queuedCount = queue.size
        persist(context)
        return next
    }

    @Synchronized
    fun hasPending(): Boolean = queue.isNotEmpty()

    @Synchronized
    fun clearCurrent() {
        currentRequest = null
    }

    @Synchronized
    fun setCurrent(request: QueuedDownload?) {
        currentRequest = request
    }

    fun pauseCurrent(context: Context) {
        val current = currentRequest ?: return
        synchronized(this) {
            pausedRequest = current
            persistLocked(context)
        }
        state.job?.cancel()
    }

    fun cancelCurrent(context: Context) {
        // Cancel first so the writer stops before its partial files are removed.
        state.job?.cancel()
        synchronized(this) {
            pausedRequest = null
            persistLocked(context)
        }
        state.paused = false
        currentRequest?.format?.let { format ->
            runCatching { Downloader(context).deletePartialFiles(format) }
        }
    }

    fun resumePaused(context: Context) {
        val paused = pausedRequest ?: return
        synchronized(this) {
            pausedRequest = null
            queue.addFirst(paused)
            state.queuedCount = queue.size
            persistLocked(context)
        }
        state.paused = false
        startService(context)
    }

    /** Restores persisted queue/paused state once per process; resumes queued items. */
    @Synchronized
    fun restore(context: Context) {
        if (queue.isEmpty() && pausedRequest == null) {
            val (loadedQueue, loadedPaused) = QueueStore.load(context)
            queue.addAll(loadedQueue)
            pausedRequest = loadedPaused
            state.queuedCount = queue.size
            if (pausedRequest != null) {
                state.paused = true
                state.title = pausedRequest?.info?.title ?: ""
                state.message = "Paused — tap Resume to continue"
            }
        }
        if (queue.isNotEmpty()) startService(context)
    }

    private fun persist(context: Context) {
        QueueStore.save(context, queue.toList(), pausedRequest)
    }

    private fun persistLocked(context: Context) {
        QueueStore.save(context, queue.toList(), pausedRequest)
    }

    private fun startService(context: Context) {
        val intent = Intent(context, DownloadService::class.java)
        runCatching { ContextCompat.startForegroundService(context, intent) }
    }
}

/** Writes a readable error file to Downloads so failures can be diagnosed without screenshots. */
object DownloadErrorLog {
    fun write(context: Context, request: QueuedDownload, error: Throwable) {
        val report = com.vidgrab.app.CrashReporter.redactUrls(buildString {
            append("SnapVault download error\n")
            append("Time: ${java.util.Date()}\n")
            append("Title: ${request.info.title}\n")
            append("Source: ${request.info.sourceUrl}\n")
            append("Format: ${request.format.label} (${request.format.kind}) includeSound=${request.includeSound}\n\n")
            append(error.stackTraceToString())
        })
        runCatching {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "vidgrab-download-error-${System.currentTimeMillis()}.txt")
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val uri = context.contentResolver.insert(MediaStore.Files.getContentUri("external"), values)
            uri?.let { u ->
                context.contentResolver.openOutputStream(u)?.use { out ->
                    out.write(report.toByteArray(Charsets.UTF_8))
                }
            }
        }
    }
}

class DownloadService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var processing = false

    @Volatile
    private var lastStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        startForeground(
            NOTIF_ID,
            buildNotification("Preparing download…", null, "SnapVault download"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
        synchronized(this) {
            if (!processing) {
                processing = true
                serviceScope.launch { processLoop(startId) }
            }
        }
        return START_STICKY
    }

    private suspend fun processLoop(startId: Int) {
        val state = DownloadHub.state
        try {
            while (true) {
                val request = DownloadHub.takeNext(applicationContext) ?: break
                state.begin(request.info.title)
                updateNotification(null, "Downloading…", request.info.title)

                var attemptRequest = request
                var refreshed = false
                while (true) {
                    state.begin(attemptRequest.info.title)
                    DownloadHub.setCurrent(attemptRequest)
                    updateNotification(null, "Downloading…", attemptRequest.info.title)
                    val deferred = serviceScope.async { performDownload(attemptRequest, state) }
                    state.job = deferred
                    try {
                        val item = deferred.await()
                        state.completedFileName = item.fileName
                        state.completedUri = item.fileUri
                        state.message = "Done"
                        DownloadHub.onFinished?.invoke()
                        break
                    } catch (e: CancellationException) {
                        // A pause/cancel of this download keeps the loop alive. But if the
                        // whole service scope was cancelled (service destroyed), stop here
                        // instead of draining the persisted queue item by item.
                        currentCoroutineContext().ensureActive()
                        if (DownloadHub.pausedRequest == attemptRequest) {
                            state.paused = true
                            state.message = "Paused — tap Resume to continue"
                        } else {
                            state.error = "Download cancelled"
                        }
                        break
                    } catch (e: Exception) {
                        val msg = e.message ?: ""
                        if (!refreshed && msg.contains("403")) {
                            refreshed = true
                            state.message = "Link blocked or expired — refreshing download links…"
                            updateNotification(null, "Refreshing download links…", attemptRequest.info.title)
                            val freshInfo = try {
                                UrlUtils.extract(attemptRequest.info.sourceUrl, applicationContext)
                            } catch (_: Exception) {
                                null
                            }
                            val freshFormat = freshInfo?.formats?.firstOrNull { it.id == attemptRequest.format.id }
                                ?: freshInfo?.formats?.firstOrNull { it.label == attemptRequest.format.label }
                                ?: freshInfo?.formats?.firstOrNull { it.kind != "Audio" }
                            if (freshInfo != null && freshFormat != null) {
                                attemptRequest = QueuedDownload(freshInfo, freshFormat, attemptRequest.includeSound)
                                continue
                            }
                        }
                        state.error = e.message ?: "Download failed"
                        DownloadErrorLog.write(applicationContext, attemptRequest, e)
                        break
                    } finally {
                        DownloadHub.clearCurrent()
                        state.active = false
                        state.progress = null
                        state.job = null
                    }
                }
            }
        } finally {
            synchronized(this) {
                processing = false
                // A start command may have raced in after the queue looked empty:
                // keep the service alive for it instead of killing its loop.
                if (DownloadHub.hasPending()) {
                    processing = true
                    serviceScope.launch { processLoop(lastStartId) }
                } else {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelfResult(startId)
                }
            }
        }
    }

    private suspend fun performDownload(request: QueuedDownload, state: DownloadUiState): HistoryItem {
        waitForWifi()
        var lastBytes = -1L
        var lastNanos = 0L
        var speedBps = 0.0
        val item = Downloader(applicationContext).download(request.info, request.format, request.includeSound) { p, msg ->
            var displayMsg = msg
            if (p != null && p > 0f && p < 1f) {
                val now = System.nanoTime()
                val totalBytes = request.format.sizeBytes ?: 0L
                if (totalBytes > 0) {
                    val bytes = (p * totalBytes).toLong()
                    if (lastBytes >= 0 && now > lastNanos) {
                        val dtSec = (now - lastNanos) / 1_000_000_000.0
                        if (dtSec > 0.05) {
                            val inst = (bytes - lastBytes) / dtSec
                            if (inst > 0) speedBps = if (speedBps == 0.0) inst else speedBps * 0.7 + inst * 0.3
                        }
                    }
                    lastBytes = bytes
                    lastNanos = now
                    if (speedBps > 0) {
                        val remaining = ((1f - p) / p.coerceAtLeast(0.001f) * bytes).toLong()
                        val etaSec = (remaining / speedBps).toLong()
                        displayMsg = "$msg • ${formatSpeed(speedBps)} • ${formatEta(etaSec)} left"
                    }
                }
                state.progress = p
            } else {
                state.progress = p
            }
            state.message = displayMsg
            updateNotification(p, displayMsg, request.info.title)
        }
        DatabaseHelper(applicationContext).addHistory(item)
        return item
    }

    private suspend fun waitForWifi() {
        if (!DownloadPrefs.wifiOnly(applicationContext)) return
        while (!isOnWifi()) {
            DownloadHub.state.message = "Waiting for Wi-Fi… (Wi-Fi only is on)"
            updateNotification(null, "Waiting for Wi-Fi…", "SnapVault download")
            delay(3000)
            currentCoroutineContext().ensureActive()
        }
    }

    private fun isOnWifi(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return true
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun formatSpeed(bps: Double): String {
        val mb = bps / (1024.0 * 1024.0)
        val kb = bps / 1024.0
        return when {
            mb >= 1.0 -> "%.1f MB/s".format(mb)
            kb >= 1.0 -> "%.1f KB/s".format(kb)
            else -> "${bps.toInt()} B/s"
        }
    }

    private fun formatEta(totalSec: Long): String {
        val s = totalSec.coerceAtLeast(0)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return when {
            h > 0 -> "%dh %02dm".format(h, m)
            m > 0 -> "%dm %02ds".format(m, sec)
            else -> "${sec}s"
        }
    }

    private fun updateNotification(progress: Float?, message: String, title: String) {
        runCatching {
            NotificationManagerCompat.from(this)
                .notify(NOTIF_ID, buildNotification(message, progress, title))
        }
    }

    private fun buildNotification(message: String, progress: Float?, title: String): Notification {
        val builder = NotificationCompat.Builder(this, VidGrabApp.CHANNEL_DOWNLOADS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title.take(60))
            .setContentText(message)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (progress != null) {
            builder.setProgress(100, (progress * 100).toInt().coerceIn(0, 100), false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val NOTIF_ID = 2001
    }
}
