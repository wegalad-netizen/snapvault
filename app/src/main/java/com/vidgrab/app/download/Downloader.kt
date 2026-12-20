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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
        includeSound: Boolean = true,
        onProgress: (Float?, String) -> Unit
    ): HistoryItem = withContext(Dispatchers.IO) {
        val notifId = (System.currentTimeMillis() and 0xFFFF).toInt() + 1000
        val baseName = sanitizeFileName(info.title)
        // Track the real output container: remux/strip always write MP4, whatever
        // the source stream was, so the file name and MIME must follow the output.
        var extension = when {
            format.kind == "Audio" -> if (format.container == "m4a") "m4a" else format.container
            format.container == "webm" -> "webm"
            else -> "mp4"
        }
        var mime = when {
            format.kind == "Audio" -> when (extension) {
                "m4a", "mp4" -> "audio/mp4"
                "mp3" -> "audio/mpeg"
                "webm" -> "audio/webm"
                "ogg", "opus" -> "audio/ogg"
                else -> "audio/$extension"
            }
            extension == "webm" -> "video/webm"
            else -> "video/mp4"
        }
        fun saveName() = "$baseName.$extension"

        if (!includeSound && format.kind == "Audio") {
            throw IOException("Audio-only formats need the sound option turned on")
        }

        try {
            val uri: Uri = if (format.isCombined && includeSound) {
                onProgress(null, "Downloading HD video track…")
                val workDir = File(context.cacheDir, "dl").apply { mkdirs() }
                val videoFile = partialFileFor(format.videoUrl!!)
                val audioFile = partialFileFor(format.audioUrl!!)
                val outFile = File(workDir, "o_${UUID.randomUUID()}.mp4")
                var combinedDone = false
                try {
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
                        extension = "mp4"
                        mime = "video/mp4"
                        onProgress(0.99f, "Saving to gallery…")
                        val copied = copyToMediaStore(outFile, saveName(), mime, isAudio = false)
                        combinedDone = true
                        copied
                    } catch (e: CancellationException) {
                        throw e
                    } catch (mergeError: Exception) {
                        // Some devices reject certain track combos (e.g. HEVC/MP3) in the
                        // muxer. Fall back to the standard muxed stream (with sound)
                        // instead of failing the whole download.
                        val fallbacks = format.fallbackUrls.filter { it.isNotBlank() }
                        if (fallbacks.isEmpty()) throw mergeError
                        onProgress(null, "Merging failed — retrying with standard quality (with sound)…")
                        var fallbackUri: Uri? = null
                        var fallbackError: Exception? = null
                        for (fbUrl in fallbacks) {
                            val fbDest = partialFileFor(fbUrl)
                            var fbDone = false
                            try {
                                downloadRaw(fbUrl, format.headers, fbDest) { p, _ ->
                                    onProgress(p, "Downloading video…")
                                }
                                fallbackUri = copyToMediaStore(fbDest, saveName(), mime, isAudio = false)
                                fbDone = true
                                break
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (fe: Exception) {
                                fallbackError = fe
                            } finally {
                                if (fbDone) fbDest.delete()
                            }
                        }
                        fallbackUri ?: throw IOException(
                            "Merge failed (${mergeError.message}); fallback also failed (${fallbackError?.message})"
                        )
                    }
                } finally {
                    // Partials stay on pause/cancel so a later resume continues; deleted only after success.
                    if (combinedDone) {
                        videoFile.delete()
                        audioFile.delete()
                    }
                    outFile.delete()
                }
            } else if (format.isCombined) {
                // Silent download of a split stream: video track only, no merge.
                val dest = partialFileFor(format.videoUrl!!)
                var silentDone = false
                try {
                    downloadRaw(format.videoUrl!!, format.videoHeaders, dest) { p, _ ->
                        onProgress(p, "Downloading video (no sound)…")
                    }
                    val copied = copyToMediaStore(dest, saveName(), mime, isAudio = false)
                    silentDone = true
                    copied
                } finally {
                    if (silentDone) dest.delete()
                }
            } else {
                val url = format.url ?: throw IOException("Missing download URL")
                val candidates = (listOf(url) + format.fallbackUrls).distinct()
                var lastError: Exception? = null
                var downloadedUri: Uri? = null
                for ((index, candidate) in candidates.withIndex()) {
                    val dest = partialFileFor(candidate)
                    var strippedFile: File? = null
                    try {
                        downloadRaw(candidate, format.headers, dest) { p, _ ->
                            onProgress(p, if (index == 0) "Downloading…" else "Downloading (mirror ${index + 1})…")
                        }
                        val sourceFile = if (includeSound) {
                            dest
                        } else {
                            val stripped = File(context.cacheDir, "dl").apply { mkdirs() }
                                .let { File(it, "silent_${UUID.randomUUID()}.mp4") }
                            strippedFile = stripped
                            onProgress(null, "Removing sound track…")
                            stripAudio(dest, stripped)
                            extension = "mp4"
                            mime = "video/mp4"
                            stripped
                        }
                        downloadedUri = copyToMediaStore(sourceFile, saveName(), mime, format.kind == "Audio")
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
                        strippedFile?.delete()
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
                formatLabel = "${format.label} • ${format.kind}" + if (!includeSound) " (no sound)" else "",
                fileName = saveName(),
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

    private fun probeRange(url: String, headers: Map<String, String>): Long? {
        return try {
            val req = Net.newRequest(url, headers).head().build()
            Net.execute(req).use { resp ->
                if (!resp.isSuccessful) return null
                val ranges = resp.header("Accept-Ranges") ?: return null
                if (!ranges.contains("bytes", ignoreCase = true)) return null
                resp.header("Content-Length")?.toLongOrNull()?.takeIf { it > 0 }
            }
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun downloadParallel(
        url: String,
        headers: Map<String, String>,
        dest: File,
        totalSize: Long,
        onProgress: (Float?, Long) -> Unit
    ) = coroutineScope {
        val chunkCount = 4
        val chunkSize = (totalSize + chunkCount - 1) / chunkCount
        val dir = File(context.cacheDir, "chunks_${partialFileFor(url).nameWithoutExtension}").apply { mkdirs() }
        try {
            val chunkFiles = (0 until chunkCount).map { idx ->
                val start = idx * chunkSize
                val end = minOf(start + chunkSize, totalSize) - 1
                val expected = end - start + 1
                val file = File(dir, "part$idx.part")
                val existing = if (file.exists()) file.length() else 0L
                if (existing > expected) file.delete()
                file
            }
            val downloaded = java.util.concurrent.atomic.AtomicLong(0)
            chunkFiles.forEachIndexed { idx, file ->
                val start = idx * chunkSize
                val end = minOf(start + chunkSize, totalSize) - 1
                val expected = end - start + 1
                val len = if (file.exists()) file.length() else 0L
                if (len in 0..expected) downloaded.addAndGet(len)
            }
            val jobs = chunkFiles.mapIndexed { idx, chunkFile ->
                async(Dispatchers.IO) {
                    val start = idx * chunkSize
                    val end = minOf(start + chunkSize, totalSize) - 1
                    val expected = end - start + 1
                    var attempt = 0
                    while (true) {
                        try {
                            val existing = if (chunkFile.exists()) chunkFile.length() else 0L
                            if (existing >= expected) break
                            val rangeStart = start + existing
                            val reqHeaders = headers + ("Range" to "bytes=$rangeStart-$end")
                            val request = Net.newRequest(url, reqHeaders).get().build()
                            Net.executeDownload(request).use { resp ->
                                // A 200 here means the server ignored our Range: the chunk
                                // would contain the whole file and the assembled result would
                                // be corrupt. Abort parallel mode so the caller retries serially.
                                if (resp.code == 200) throw IOException("Server ignored Range request")
                                if (!resp.isSuccessful) throw IOException(
                                    "Download failed: HTTP ${resp.code} from ${resp.request.url.host}"
                                )
                                val append = resp.code == 206 && existing > 0
                                val body = resp.body ?: throw IOException("Empty response body")
                                body.byteStream().use { input ->
                                    FileOutputStream(chunkFile, append).use { out ->
                                        val buf = ByteArray(64 * 1024)
                                        while (true) {
                                            coroutineContext.ensureActive()
                                            val read = input.read(buf)
                                            if (read < 0) break
                                            out.write(buf, 0, read)
                                            val done = downloaded.addAndGet(read.toLong())
                                            onProgress((done.toFloat() / totalSize).coerceAtMost(0.99f), done)
                                        }
                                    }
                                }
                            }
                            if (chunkFile.length() >= expected) break
                            throw IOException("Chunk incomplete")
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            val msg = e.message ?: ""
                            if (msg.contains("HTTP 403") || msg.contains("HTTP 404") ||
                                msg.contains("HTTP 410") || msg.contains("ignored Range")
                            ) throw e
                            attempt++
                            if (attempt >= 3) throw e
                            delay(1000L * attempt)
                        }
                    }
                }
            }
            jobs.awaitAll()
            dest.parentFile?.mkdirs()
            dest.outputStream().use { out ->
                for (chunkFile in chunkFiles) {
                    chunkFile.inputStream().use { it.copyTo(out) }
                }
            }
            val assembled = dest.length()
            if (assembled != totalSize) {
                dest.delete()
                throw IOException("Parallel download incomplete ($assembled of $totalSize bytes)")
            }
            chunkFiles.forEach { it.delete() }
            dir.delete()
            onProgress(1f, totalSize)
        } catch (e: CancellationException) {
            // Keep finished chunks: a later resume continues where this left off.
            throw e
        } catch (e: Exception) {
            dir.deleteRecursively()
            throw e
        }
    }

    /** Downloads with up to 3 attempts, resuming from the partial file when the server supports Range. */
    private suspend fun downloadRaw(
        url: String,
        headers: Map<String, String>,
        dest: File,
        onProgress: (Float?, Long) -> Unit
    ) {
        dest.parentFile?.mkdirs()
        if (!dest.exists() || dest.length() == 0L) {
            val total = probeRange(url, headers)
            if (total != null && total > 20L * 1024 * 1024) {
                try {
                    downloadParallel(url, headers, dest, total, onProgress)
                    return
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    dest.delete()
                }
            }
        }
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
                // Deterministic HTTP rejections won't succeed on retry with the same URL.
                val msg = e.message ?: ""
                if (msg.contains("HTTP 403") || msg.contains("HTTP 404") || msg.contains("HTTP 410")) {
                    throw e
                }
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
        Net.executeDownload(request).use { resp ->
            if (resp.code == 416 && existing > 0) {
                // Range not satisfiable: only complete if the partial file already
                // matches the total size the server reports; otherwise restart.
                val total = resp.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                if (total != null && existing == total) return
                dest.delete()
                throw IOException("Stale partial file (${existing} bytes); restarting download")
            }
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

    /** Rewrites a muxed file keeping only its video track (for silent downloads). */
    private fun stripAudio(input: File, output: File) {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(input.absolutePath)
            val videoTrack = findTrack(extractor, expectVideo = true)
            if (videoTrack < 0) throw IOException("No video track in downloaded file")
            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outTrack = muxer.addTrack(extractor.getTrackFormat(videoTrack))
            muxer.start()
            muxInterleaved(muxer, extractor, videoTrack, outTrack, null, -1, -1)
            muxer.stop()
        } finally {
            runCatching { extractor.release() }
            runCatching { muxer?.release() }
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

            muxInterleaved(
                muxer,
                videoExtractor, videoTrack, outVideoTrack,
                if (audioTrack >= 0) audioExtractor else null,
                if (audioTrack >= 0) audioTrack else -1,
                outAudioTrack
            )
            muxer.stop()

            // Never silently produce a silent file: verify the audio track survived muxing.
            if (audioTrack >= 0) {
                val check = MediaExtractor()
                try {
                    check.setDataSource(outFile.absolutePath)
                    var hasAudio = false
                    for (i in 0 until check.trackCount) {
                        val m = check.getTrackFormat(i).getString(android.media.MediaFormat.KEY_MIME) ?: continue
                        if (m.startsWith("audio/")) { hasAudio = true; break }
                    }
                    if (!hasAudio) throw IOException("Merged file has no audio track — try a lower quality")
                } finally {
                    check.release()
                }
            }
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

    /**
     * Writes video+audio samples interleaved by presentation timestamp.
     * Writing all of one track then the other makes some muxers reject the
     * second track's (restarting) timestamps, silently dropping the audio.
     */
    private fun muxInterleaved(
        muxer: MediaMuxer,
        videoExtractor: MediaExtractor,
        videoTrack: Int,
        outVideoTrack: Int,
        audioExtractor: MediaExtractor?,
        audioTrack: Int,
        outAudioTrack: Int
    ) {
        videoExtractor.selectTrack(videoTrack)
        val hasAudio = audioExtractor != null && audioTrack >= 0 && outAudioTrack >= 0
        if (hasAudio) audioExtractor.selectTrack(audioTrack)

        val videoReader = SampleReader(videoExtractor)
        val audioReader = if (hasAudio) SampleReader(audioExtractor!!) else null
        val info = android.media.MediaCodec.BufferInfo()

        var videoSize = videoReader.read()
        var audioSize = audioReader?.read() ?: -1

        while (videoSize >= 0 || audioSize >= 0) {
            val useVideo = when {
                !hasAudio || audioSize < 0 -> true
                videoSize < 0 -> false
                else -> videoExtractor.sampleTime <= audioExtractor!!.sampleTime
            }
            if (useVideo) {
                info.set(0, videoSize, videoExtractor.sampleTime.coerceAtLeast(0), syncFlags(videoExtractor))
                muxer.writeSampleData(outVideoTrack, videoReader.buffer, info)
                videoExtractor.advance()
                videoSize = videoReader.read()
            } else {
                val aEx = audioExtractor!!
                info.set(0, audioSize, aEx.sampleTime.coerceAtLeast(0), syncFlags(aEx))
                muxer.writeSampleData(outAudioTrack, audioReader!!.buffer, info)
                aEx.advance()
                audioSize = audioReader.read()
            }
        }
    }

    /** Reads samples, growing its buffer when a large keyframe does not fit the default 1 MB. */
    private class SampleReader(private val extractor: MediaExtractor) {
        var buffer: java.nio.ByteBuffer = java.nio.ByteBuffer.allocate(1024 * 1024)
            private set

        fun read(): Int = try {
            extractor.readSampleData(buffer, 0)
        } catch (e: IllegalArgumentException) {
            if (buffer.capacity() >= MAX_BUFFER) throw e
            buffer = java.nio.ByteBuffer.allocate(minOf(buffer.capacity() * 2, MAX_BUFFER))
            extractor.readSampleData(buffer, 0)
        }

        private companion object {
            const val MAX_BUFFER = 64 * 1024 * 1024
        }
    }

    private fun syncFlags(extractor: MediaExtractor): Int =
        if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
            android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME
        } else 0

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
