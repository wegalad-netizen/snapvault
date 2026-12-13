package com.vidgrab.app.download

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.vidgrab.app.VidGrabApp
import com.vidgrab.app.data.DatabaseHelper
import com.vidgrab.app.data.FormatOption
import com.vidgrab.app.data.VideoInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

data class QueuedDownload(
    val info: VideoInfo,
    val format: FormatOption
)

/**
 * Shared queue + UI state for background downloads. The UI enqueues here;
 * [DownloadService] processes items one at a time as a foreground service,
 * so downloads keep running (with a progress notification) even if the
 * app UI is closed.
 */
object DownloadHub {
    val state = DownloadUiState()

    private val queue = ArrayDeque<QueuedDownload>()

    /** Invoked (off the main thread is fine) after each successful download. */
    @Volatile
    var onFinished: (() -> Unit)? = null

    @Synchronized
    fun enqueue(context: Context, info: VideoInfo, format: FormatOption) {
        queue.addLast(QueuedDownload(info, format))
        state.queuedCount = queue.size
        val intent = Intent(context, DownloadService::class.java)
        ContextCompat.startForegroundService(context, intent)
    }

    @Synchronized
    fun takeNext(): QueuedDownload? {
        val next = if (queue.isEmpty()) null else queue.removeFirst()
        state.queuedCount = queue.size
        return next
    }
}

class DownloadService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var processing = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(
            NOTIF_ID,
            buildNotification("Preparing download…", null, "SnapVault download"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
        synchronized(this) {
            if (!processing) {
                processing = true
                serviceScope.launch { processLoop() }
            }
        }
        return START_STICKY
    }

    private suspend fun processLoop() {
        try {
            while (true) {
                val request = DownloadHub.takeNext() ?: break
                val state = DownloadHub.state
                state.begin(request.info.title)
                updateNotification(null, "Downloading…", request.info.title)

                val deferred = serviceScope.async {
                    val item = Downloader(applicationContext).download(request.info, request.format) { p, msg ->
                        state.progress = p
                        state.message = msg
                        updateNotification(p, msg, request.info.title)
                    }
                    DatabaseHelper(applicationContext).addHistory(item)
                    item
                }
                state.job = deferred

                try {
                    val item = deferred.await()
                    state.completedFileName = item.fileName
                    state.completedUri = item.fileUri
                    state.message = "Done"
                    DownloadHub.onFinished?.invoke()
                } catch (e: CancellationException) {
                    state.error = "Download cancelled"
                } catch (e: Exception) {
                    state.error = e.message ?: "Download failed"
                } finally {
                    state.active = false
                    state.progress = null
                    state.job = null
                }
            }
        } finally {
            synchronized(this) { processing = false }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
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
