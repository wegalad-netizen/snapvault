package com.vidgrab.app.ui

import android.content.ContentValues
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.vidgrab.app.VidGrabApp
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

fun statusRoots(context: Context): List<File> =
    statusRootsUnder(Environment.getExternalStorageDirectory())

/**
 * Candidate status folders under [ext] (normally the shared storage root).
 * Newer WhatsApp builds keep each account's media in
 * `WhatsApp/accounts/<id>/Media/.Statuses` (and the same under `Android/media`),
 * while WhatsApp Business still uses the flat `Media/.Statuses` layout — scan both.
 */
internal fun statusRootsUnder(ext: File): List<File> {
    val suffixes = listOf(".Status", ".Statuses", "Status", "Statuses")
    val roots = LinkedHashSet<File>()
    fun addBase(base: File) {
        for (suffix in suffixes) roots.add(File(base, "Media/$suffix"))
        val accounts = File(base, "accounts")
        accounts.listFiles()?.forEach { account ->
            if (account.isDirectory) {
                for (suffix in suffixes) roots.add(File(account, "Media/$suffix"))
            }
        }
    }
    for (pkg in listOf("com.whatsapp", "com.whatsapp.wpp", "com.whatsapp.w4b", "com.gbwhatsapp")) {
        for (folder in listOf("WhatsApp", "WhatsApp Business")) {
            addBase(File(ext, "Android/media/$pkg/$folder"))
        }
    }
    for (base in listOf("WhatsApp", "WhatsApp Business")) {
        addBase(File(ext, base))
    }
    return roots.toList()
}

fun scanStatuses(context: Context): List<StatusFile> =
    scanStatusesUnder(Environment.getExternalStorageDirectory())

internal fun scanStatusesUnder(extRoot: File): List<StatusFile> {
    val videoExts = setOf("mp4", "3gp", "mkv", "webm")
    val imageExts = setOf("jpg", "jpeg", "png", "webp")
    val seen = mutableSetOf<String>()
    val result = mutableListOf<StatusFile>()
    for (root in statusRootsUnder(extRoot)) {
        if (!root.isDirectory) continue
        val listing = root.listFiles() ?: continue
        for (file in listing) {
            if (!file.isFile) continue
            val name = file.name
            if (name.startsWith(".") || name.contains(".tmp", ignoreCase = true)) continue
            val ext = name.substringAfterLast('.', "").lowercase()
            val isVideo = ext in videoExts
            val isImage = ext in imageExts
            if (!isVideo && !isImage) continue
            if (!seen.add(file.absolutePath)) continue
            var durationMs = 0L
            if (isVideo) {
                durationMs = runCatching {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(file.absolutePath)
                        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                    } finally {
                        retriever.release()
                    }
                }.getOrDefault(0L)
            }
            val mime = runCatching {
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            }.getOrNull() ?: if (isVideo) "video/*" else "image/*"
            result.add(
                StatusFile(
                    path = file.absolutePath,
                    name = name,
                    sizeBytes = file.length(),
                    modifiedMs = file.lastModified(),
                    isVideo = isVideo,
                    mimeType = mime,
                    durationMs = durationMs
                )
            )
        }
    }
    return result.sortedByDescending { it.modifiedMs }.take(300)
}

fun loadSavedKeys(context: Context): Set<String> {
    val keys = mutableSetOf<String>()
    val resolver = context.contentResolver
    val projection = arrayOf(
        MediaStore.MediaColumns.DISPLAY_NAME,
        MediaStore.MediaColumns.SIZE
    )
    fun query(collection: Uri, folder: String) {
        runCatching {
            resolver.query(
                collection, projection,
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                arrayOf("$folder%"), null
            )
        }.getOrNull()?.use { cursor ->
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            while (cursor.moveToNext()) {
                val name = cursor.getString(nameCol) ?: continue
                keys.add("$name|${cursor.getLong(sizeCol)}")
            }
        }
    }
    query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "Movies/SnapVault/")
    query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "Pictures/SnapVault/")
    query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "Movies/VidGrab/")
    query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "Pictures/VidGrab/")
    return keys
}

fun saveStatusFile(context: Context, file: StatusFile): Uri {
    val resolver = context.contentResolver
    val collection = if (file.isVideo) {
        MediaStore.Video.Media.EXTERNAL_CONTENT_URI
    } else {
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    }
    val relativePath = if (file.isVideo) {
        "${Environment.DIRECTORY_MOVIES}/SnapVault"
    } else {
        "${Environment.DIRECTORY_PICTURES}/SnapVault"
    }
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
        put(MediaStore.MediaColumns.MIME_TYPE, file.mimeType)
        put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
    }
    val uri = resolver.insert(collection, values)
        ?: throw IOException("Could not create file in gallery")
    try {
        resolver.openOutputStream(uri)?.use { out ->
            File(file.path).inputStream().use { it.copyTo(out) }
        } ?: throw IOException("Could not open output stream")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            runCatching { resolver.update(uri, done, null, null) }
        }
        return uri
    } catch (e: Exception) {
        runCatching { resolver.delete(uri, null, null) }
        throw e
    }
}

/** Hourly background job: copies any new WhatsApp statuses into the gallery before they expire. */
class StatusAutoSaveWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            return Result.success()
        }
        return try {
            val statuses = scanStatuses(applicationContext)
            val saved = loadSavedKeys(applicationContext)
            val fresh = statuses.filter { "${it.name}|${it.sizeBytes}" !in saved }.take(50)
            var savedCount = 0
            for (file in fresh) {
                try {
                    saveStatusFile(applicationContext, file)
                    savedCount++
                } catch (_: Exception) {
                }
            }
            if (savedCount > 0) {
                val notification = NotificationCompat.Builder(applicationContext, VidGrabApp.CHANNEL_DOWNLOADS)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("WhatsApp statuses saved")
                    .setContentText("$savedCount new status${if (savedCount == 1) "" else "es"} saved to SnapVault")
                    .setAutoCancel(true)
                    .build()
                runCatching {
                    NotificationManagerCompat.from(applicationContext)
                        .notify(3001, notification)
                }
            }
            Result.success()
        } catch (e: Exception) {
            Result.retry()
        }
    }
}

object StatusAutoSave {
    private const val WORK_NAME = "wa-status-autosave"

    fun schedule(context: Context) {
        val request = PeriodicWorkRequestBuilder<StatusAutoSaveWorker>(1, TimeUnit.HOURS).build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_NAME)
    }
}
