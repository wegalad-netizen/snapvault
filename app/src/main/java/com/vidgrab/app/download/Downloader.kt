package com.vidgrab.app.download

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaExtractor
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.vidgrab.app.VidGrabApp
import com.vidgrab.app.data.FormatOption
import com.vidgrab.app.data.HistoryItem
import com.vidgrab.app.data.VideoInfo
import com.vidgrab.app.data.sanitizeFileName
import com.vidgrab.app.network.Net
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.coroutineContext

class Downloader(private val context: Context) {

    fun cancelNotification(notificationId: Int) {
        NotificationManagerCompat.from(context).cancel(notificationId)
    }

    /**
     * Downloads [format] of [info] into Movies/SnapVault (or Music/SnapVault for audio).
     * Combined YouTube formats are remuxed on-device. Returns the saved item.
     */
    suspend fun download(
        info: VideoInfo,
        format: FormatOption,
        onProgress: (Float?, String) -> Unit
    ): HistoryItem = withContext(Dispatchers.IO) {
        val notifId = (System.currentTimeMillis() and 0xFFFF).toInt() + 1000
        val baseName = sanitizeFileName(info.title)
        val extension = when {
            format.kind == "Audio" -> if (format.container == "m4a") "m4a" else format.container
            format.container == "webm" -> "webm"
            else -> "mp4"
        }
        val fileName = "$baseName.$extension"
        val mime = if (format.kind == "Audio") {
            if (extension == "m4a") "audio/mp4" else "audio/*"
        } else if (extension == "webm") "video/webm" else "video/mp4"

        try {
            val uri: Uri = if (format.isCombined) {
                onProgress(null, "Downloading HD video track…")
                val workDir = File(context.cacheDir, "dl").apply { mkdirs() }
                val videoFile = partialFileFor(format.videoUrl!!)
                val audioFile = partialFileFor(format.audioUrl!!)
                val outFile = File(workDir, "o_${UUID.randomUUID()}.mp4")
                var combinedDone = false
                try {
                    downloadRaw(format.videoUrl!!, format.videoHeaders, videoFile) { p, _ ->
                        onProgress(p?.times(0.85f), "Downloading video…")
                    }
                    downloadRaw(format.audioUrl!!, format.audioHeaders, audioFile) { p, _ ->
                        onProgress(0.85f + (p ?: 0f) * 0.1f, "Downloading audio…")
                    }
                    onProgress(0.96f, "Merging HD video + audio…")
                    remux(videoFile, audioFile, outFile)
                    ensureActive()
                    onProgress(0.99f, "Saving to gallery…")
                    val copied = copyToMediaStore(outFile, fileName, mime, isAudio = false)
                    combinedDone = true
                    copied
                } finally {
                    // Partials stay on pause/cancel so a later resume continues; deleted only after success.
                    if (combinedDone) {
                        videoFile.delete()
                        audioFile.delete()
                    }
                    outFile.delete()
                }
            } else {
                val url = format.url ?: throw IOException("Missing download URL")
                val candidates = (listOf(url) + format.fallbackUrls).distinct()
                var lastError: Exception? = null
                var downloadedUri: Uri? = null
                for ((index, candidate) in candidates.withIndex()) {
                    val dest = partialFileFor(candidate)
                    try {
                        downloadRaw(candidate, format.headers, dest) { p, _ ->
                            onProgress(p, if (index == 0) "Downloading…" else "Downloading (mirror ${index + 1})…")
                        }
                        downloadedUri = copyToMediaStore(dest, fileName, mime, format.kind == "Audio")
                        break
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        lastError = e
                        if (index < candidates.lastIndex) {
                            onProgress(null, "Primary link failed, trying another mirror…")
                        }
                    } finally {
                        // Keep the partial file on pause/failure for restart-safe resume.
                        if (downloadedUri != null) dest.delete()
                    }
                }
                downloadedUri ?: throw IOException(
                    "All download links failed. Last error: ${lastError?.message ?: "unknown"}")
            }

            notifyComplete(notifId, info.title, uri)
            HistoryItem(
                platform = info.platform,
                title = info.title,
                sourceUrl = info.sourceUrl,
                formatLabel = "${format.label} • ${format.kind}",
                fileName = fileName,
                fileUri = uri.toString(),
                thumbnailUrl = info.thumbnailUrl
            )
        } catch (e: CancellationException) {
            cancelNotification(notifId)
            throw e
        } catch (e: Exception) {
            notifyFailed(notifId, info.title, e.message ?: "Download failed")
            throw e
        }
    }

    private suspend fun copyToMediaStore(
        file: File,
        fileName: String,
        mime: String,
        isAudio: Boolean
    ): Uri {
        val uri = insertMedia(mediaStoreValues(fileName, mime, isAudio, pending = true), isAudio)
            ?: throw IOException("Could not create file in Movies/Music")
        try {
            context.contentResolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { input -> input.copyTo(out) }
            } ?: throw IOException("Could not open output stream")
            markPendingDone(uri)
            return uri
        } catch (e: Exception) {
            runCatching { context.contentResolver.delete(uri, null, null) }
            throw e
        }
    }

    private fun mediaStoreValues(fileName: String, mime: String, isAudio: Boolean, pending: Boolean): ContentValues {
        val relativePath = if (isAudio) {
            "${Environment.DIRECTORY_MUSIC}/SnapVault"
        } else {
            "${Environment.DIRECTORY_MOVIES}/SnapVault"
        }
        return ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            if (pending && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }
    }

    private fun insertMedia(values: ContentValues, isAudio: Boolean = false): Uri? {
        val collection = if (isAudio) {
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        return context.contentResolver.insert(collection, values)
    }

    private fun markPendingDone(uri: Uri) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }
        runCatching { context.contentResolver.update(uri, values, null, null) }
    }

    /** Deterministic partial-file path per URL, so paused downloads can resume later (even after restart). */
    private fun partialFileFor(url: String): File {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(url.toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }.take(32)
        val dir = File(context.cacheDir, "partials").apply { mkdirs() }
        return File(dir, "$hex.part")
    }

    fun deletePartialFiles(format: FormatOption) {
        val urls = mutableListOf<String>()
        format.url?.let { urls.add(it) }
        urls.addAll(format.fallbackUrls)
        format.videoUrl?.let { urls.add(it) }
        format.audioUrl?.let { urls.add(it) }
        for (u in urls) runCatching { partialFileFor(u).delete() }
    }

    /** Downloads with up to 3 attempts, resuming from the partial file when the server supports Range. */
    private suspend fun downloadRaw(
        url: String,
        headers: Map<String, String>,
        dest: File,
        onProgress: (Float?, Long) -> Unit
    ) {
        dest.parentFile?.mkdirs()
        var attempt = 0
        while (true) {
            try {
                val existing = if (dest.exists()) dest.length() else 0L
                val reqHeaders = if (existing > 0) {
                    headers + ("Range" to "bytes=$existing-")
                } else {
                    headers
                }
                attemptDownload(url, reqHeaders, dest, existing, onProgress)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                attempt++
                if (attempt >= 3) throw e
                onProgress(null, dest.length())
                delay(1000L * attempt)
            }
        }
    }

    private suspend fun attemptDownload(
        url: String,
        headers: Map<String, String>,
        dest: File,
        existing: Long,
        onProgress: (Float?, Long) -> Unit
    ) {
        val request = Net.newRequest(url, headers).get().build()
        Net.execute(request).use { resp ->
            if (resp.code == 416 && existing > 0) return
            if (!resp.isSuccessful) throw IOException(
                "Download failed: HTTP ${resp.code} from ${resp.request.url.host}")
            val body = resp.body ?: throw IOException("Empty response body")
            val append = resp.code == 206 && existing > 0
            val total = body.contentLength().takeIf { it > 0 }
                ?.let { if (append) existing + it else it } ?: -1L
            body.byteStream().use { input ->
                FileOutputStream(dest, append).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var downloaded = if (append) existing else 0L
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        downloaded += read
                        val fraction = if (total > 0) downloaded.toFloat() / total.toFloat() else null
                        onProgress(fraction, downloaded)
                    }
                }
            }
        }
    }

    private fun remux(videoFile: File, audioFile: File, outFile: File) {
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            videoExtractor.setDataSource(videoFile.absolutePath)
            audioExtractor.setDataSource(audioFile.absolutePath)

            val videoTrack = findTrack(videoExtractor, expectVideo = true)
            val audioTrack = findTrack(audioExtractor, expectVideo = false)
            if (videoTrack < 0) throw IOException("No video track in downloaded file")

            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outVideoTrack = muxer.addTrack(videoExtractor.getTrackFormat(videoTrack))
            var outAudioTrack = -1
            if (audioTrack >= 0) {
                outAudioTrack = muxer.addTrack(audioExtractor.getTrackFormat(audioTrack))
            }
            muxer.start()

            copyTrack(videoExtractor, videoTrack, muxer, outVideoTrack)
            if (audioTrack >= 0 && outAudioTrack >= 0) {
                copyTrack(audioExtractor, audioTrack, muxer, outAudioTrack)
            }
            muxer.stop()
        } finally {
            runCatching { videoExtractor.release() }
            runCatching { audioExtractor.release() }
            runCatching { muxer?.release() }
        }
    }

    private fun findTrack(extractor: MediaExtractor, expectVideo: Boolean): Int {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(android.media.MediaFormat.KEY_MIME) ?: continue
            val isVideo = mime.startsWith("video/")
            val isAudio = mime.startsWith("audio/")
            if ((expectVideo && isVideo) || (!expectVideo && isAudio)) return i
        }
        return -1
    }

    private fun copyTrack(
        extractor: MediaExtractor,
        track: Int,
        muxer: MediaMuxer,
        outTrack: Int
    ) {
        extractor.selectTrack(track)
        val buffer = java.nio.ByteBuffer.allocate(1024 * 1024)
        val info = android.media.MediaCodec.BufferInfo()
        while (true) {
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) break
            info.offset = 0
            info.size = size
            info.presentationTimeUs = extractor.sampleTime.coerceAtLeast(0)
            info.flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME
            } else 0
            runCatching { muxer.writeSampleData(outTrack, buffer, info) }
            extractor.advance()
        }
        extractor.unselectTrack(track)
    }

    private fun notifyComplete(notificationId: Int, title: String, uri: Uri) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, context.contentResolver.getType(uri) ?: "video/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val pi = android.app.PendingIntent.getActivity(
            context, notificationId, intent,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(context, VidGrabApp.CHANNEL_DOWNLOADS)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Download complete")
            .setContentText(title)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        runCatching {
            NotificationManagerCompat.from(context).notify(notificationId, notif)
        }
    }

    private fun notifyFailed(notificationId: Int, title: String, reason: String) {
        val notif = NotificationCompat.Builder(context, VidGrabApp.CHANNEL_DOWNLOADS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Download failed")
            .setContentText("$title — $reason")
            .setAutoCancel(true)
            .build()
        runCatching {
            NotificationManagerCompat.from(context).notify(notificationId, notif)
        }
    }
}
