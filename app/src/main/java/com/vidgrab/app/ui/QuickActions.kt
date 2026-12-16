package com.vidgrab.app.ui

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.RemoteViews
import com.vidgrab.app.MainActivity
import com.vidgrab.app.R
import com.vidgrab.app.data.Platform
import com.vidgrab.app.download.DownloadHub
import com.vidgrab.app.extractors.UrlUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Shared helper: finds a supported video URL on the clipboard and queues its best video format. */
object ClipboardDownload {

    fun peekUrl(context: Context): String? {
        val manager = context.getSystemService(ClipboardManager::class.java) ?: return null
        val clip = manager.primaryClip ?: return null
        if (clip.itemCount == 0) return null
        val text = runCatching { clip.getItemAt(0).coerceToText(context)?.toString() }.getOrNull()
            ?: return null
        return Regex("""https?://\S+""").find(text)?.value?.trimEnd(',', '"', '\'')
    }

    suspend fun tryDownload(context: Context): Boolean = withContext(Dispatchers.IO) {
        val url = peekUrl(context) ?: return@withContext false
        if (UrlUtils.detect(url) == Platform.UNKNOWN) return@withContext false
        try {
            val info = UrlUtils.extract(url, context)
            val format = info.formats.firstOrNull { it.kind != "Audio" } ?: info.formats.firstOrNull()
                ?: return@withContext false
            DownloadHub.enqueue(context, info, format, includeSound = true)
            // Clear the clipboard so the (possibly signed) link doesn't linger there.
            runCatching {
                val manager = context.getSystemService(ClipboardManager::class.java)
                manager?.setPrimaryClip(android.content.ClipData.newPlainText("", ""))
            }
            true
        } catch (e: Exception) {
            false
        }
    }
}

/** Quick Settings tile: one tap downloads the video link currently on the clipboard. */
class QuickDownloadTileService : TileService() {

    override fun onTileAdded() {
        super.onTileAdded()
        updateTile()
    }

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        val appContext = applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            val ok = ClipboardDownload.tryDownload(appContext)
            withContext(Dispatchers.Main) {
                val tile = qsTile
                tile?.subtitle = if (ok) "Downloading…" else "No link copied"
                tile?.state = if (ok) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
                tile?.updateTile()
                if (!ok) openApp()
            }
        }
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        tile.label = "SnapVault download"
        tile.subtitle = if (ClipboardDownload.peekUrl(this) != null) {
            "Download clipboard link"
        } else {
            "Copy a link first"
        }
        tile.state = Tile.STATE_INACTIVE
        tile.updateTile()
    }

    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            val pending = PendingIntent.getActivity(
                this, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pending)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}

/** Home-screen widget: tap to download the video link currently on the clipboard. */
class QuickDownloadWidget : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (widgetId in appWidgetIds) {
            updateWidget(context, appWidgetManager, widgetId)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_DOWNLOAD) {
            val pendingResult = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val ok = ClipboardDownload.tryDownload(context)
                    context.showToast(
                        if (ok) "Downloading from clipboard…" else "Copy a video link first, then tap again"
                    )
                    val manager = AppWidgetManager.getInstance(context)
                    val ids = manager.getAppWidgetIds(ComponentName(context, QuickDownloadWidget::class.java))
                    for (id in ids) updateWidget(context, manager, id)
                } finally {
                    pendingResult.finish()
                }
            }
        }
    }

    companion object {
        const val ACTION_DOWNLOAD = "com.vidgrab.app.WIDGET_DOWNLOAD"

        fun updateWidget(context: Context, manager: AppWidgetManager, widgetId: Int) {
            val views = RemoteViews(context.packageName, R.layout.widget_quick_download)
            val broadcastIntent = Intent(context, QuickDownloadWidget::class.java).apply {
                action = ACTION_DOWNLOAD
            }
            val pendingIntent = PendingIntent.getBroadcast(
                context, 0, broadcastIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_root, pendingIntent)
            views.setTextViewText(
                R.id.widget_subtitle,
                if (ClipboardDownload.peekUrl(context) != null) "Tap to download link" else "Copy a video link, then tap"
            )
            manager.updateAppWidget(widgetId, views)
        }
    }
}
