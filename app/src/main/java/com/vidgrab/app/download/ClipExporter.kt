package com.vidgrab.app.download

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.vidgrab.app.data.sanitizeFileName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/**
 * Extracts audio (M4A copy or WAV decode) and trims clips from saved videos,
 * using MediaExtractor/MediaMuxer/MediaCodec only (no transcoding for M4A/video).
 */
object ClipExporter {

    suspend fun extractAudio(
        context: Context,
        sourceUri: Uri,
        baseName: String,
        wav: Boolean,
        startMs: Long = 0,
        endMs: Long = Long.MAX_VALUE,
        onProgress: (String) -> Unit = {}
    ): Uri = withContext(Dispatchers.IO) {
        val input = copyToTemp(context, sourceUri)
        val tmpOut = File(context.cacheDir, "export_${UUID.randomUUID()}.tmp")
        try {
            onProgress("Extracting audio…")
            val endUs = if (endMs == Long.MAX_VALUE) Long.MAX_VALUE else endMs * 1000
            if (wav) {
                decodeToWav(input, tmpOut, startMs, endMs)
            } else {
                muxFiltered(input, tmpOut, startMs * 1000, endUs, includeVideo = false, includeAudio = true)
            }
            val outName = sanitizeFileName(baseName) + " (audio)." + if (wav) "wav" else "m4a"
            saveToMediaStore(context, tmpOut, outName, if (wav) "audio/wav" else "audio/mp4", isAudio = true)
        } finally {
            input.delete()
            tmpOut.delete()
        }
    }

    suspend fun trimVideo(
        context: Context,
        sourceUri: Uri,
        baseName: String,
        startMs: Long,
        endMs: Long,
        onProgress: (String) -> Unit = {}
    ): Uri = withContext(Dispatchers.IO) {
        val input = copyToTemp(context, sourceUri)
        val tmpOut = File(context.cacheDir, "export_${UUID.randomUUID()}.tmp")
        try {
            onProgress("Trimming clip…")
            val endUs = if (endMs == Long.MAX_VALUE) Long.MAX_VALUE else endMs * 1000
            muxFiltered(input, tmpOut, startMs * 1000, endUs, includeVideo = true, includeAudio = true)
            val outName = sanitizeFileName(baseName) + " (clip).mp4"
            saveToMediaStore(context, tmpOut, outName, "video/mp4", isAudio = false)
        } finally {
            input.delete()
            tmpOut.delete()
        }
    }

    /** Decodes the audio track and returns [buckets] peak amplitudes (0..1) for a waveform view. */
    suspend fun computePeaks(context: Context, sourceUri: Uri, buckets: Int = 90): List<Float> =
        withContext(Dispatchers.IO) {
            val input = copyToTemp(context, sourceUri)
            val extractor = MediaExtractor()
            var decoder: MediaCodec? = null
            try {
                extractor.setDataSource(input.absolutePath)
                val audioIndex = findTrack(extractor, wantVideo = false)
                if (audioIndex < 0) return@withContext List(buckets) { 0f }
                val format = extractor.getTrackFormat(audioIndex)
                val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    format.getLong(MediaFormat.KEY_DURATION)
                } else 0L
                val mime = format.getString(MediaFormat.KEY_MIME) ?: return@withContext List(buckets) { 0f }
                var pcmEncoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                    format.getInteger(MediaFormat.KEY_PCM_ENCODING)
                } else 2
                extractor.selectTrack(audioIndex)
                decoder = MediaCodec.createDecoderByType(mime)
                decoder.configure(format, null, null, 0)
                decoder.start()
                val peaks = FloatArray(buckets)
                val info = MediaCodec.BufferInfo()
                var inputDone = false
                var outputDone = false
                while (!outputDone) {
                    if (!inputDone) {
                        val inIndex = decoder.dequeueInputBuffer(10_000)
                        if (inIndex >= 0) {
                            val inBuffer = decoder.getInputBuffer(inIndex)!!
                            val size = extractor.readSampleData(inBuffer, 0)
                            if (size < 0) {
                                decoder.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                decoder.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val outIndex = decoder.dequeueOutputBuffer(info, 10_000)
                    when (outIndex) {
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val outFormat = decoder.outputFormat
                            if (outFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                                pcmEncoding = outFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            }
                        }
                        else -> if (outIndex >= 0) {
                            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                val outBuffer = decoder.getOutputBuffer(outIndex)!!
                                outBuffer.position(info.offset)
                                val bytes = ByteArray(info.size)
                                outBuffer.get(bytes)
                                val pcm = convertToPcm16(bytes, pcmEncoding)
                                val bucket = if (durationUs > 0) {
                                    ((info.presentationTimeUs.toFloat() / durationUs.toFloat()) * buckets).toInt()
                                } else 0
                                val safeBucket = bucket.coerceIn(0, buckets - 1)
                                var peak = 0f
                                var i = 0
                                while (i + 1 < pcm.size) {
                                    val sample = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt()
                                    val amp = kotlin.math.abs(sample) / 32768f
                                    if (amp > peak) peak = amp
                                    i += 2
                                }
                                if (peak > peaks[safeBucket]) peaks[safeBucket] = peak
                            }
                            decoder.releaseOutputBuffer(outIndex, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                        }
                    }
                }
                decoder.stop()
                peaks.map { it.coerceIn(0f, 1f) }
            } catch (e: Exception) {
                List(buckets) { 0f }
            } finally {
                runCatching { decoder?.release() }
                runCatching { extractor.release() }
                input.delete()
            }
        }

    /** Mixes a recorded voice-over take onto the source video's audio (aligned by [startOffsetMs]) and saves WAV. */
    suspend fun mixVoiceOver(
        context: Context,
        sourceUri: Uri,
        takeFile: File,
        startOffsetMs: Long,
        baseName: String,
        onProgress: (String) -> Unit = {}
    ): Uri = withContext(Dispatchers.IO) {
        val input = copyToTemp(context, sourceUri)
        val tmpOut = File(context.cacheDir, "voiceover_${UUID.randomUUID()}.wav")
        try {
            onProgress("Decoding audio tracks…")
            val (vSamples, vRate, vCh) = decodeToShorts(input, 0, Long.MAX_VALUE)
            val (tSamples, tRate, tCh) = decodeToShorts(takeFile, 0, Long.MAX_VALUE)
            if (vCh < 1 || tCh < 1) throw IOException("Could not decode audio tracks")
            val vFrames = vSamples.size / vCh
            val tFrames = tSamples.size / tCh
            val offsetFrames = ((startOffsetMs.coerceAtLeast(0) / 1000.0) * vRate).toLong()
            val takeFramesDst = if (tRate > 0) ((tFrames.toDouble() * vRate / tRate).toLong()) else 0L
            val totalFrames = maxOf(vFrames.toLong(), offsetFrames + takeFramesDst)
            if (totalFrames * vCh > 80_000_000L) throw IOException("File too long for voice-over mix")
            val out = ShortArray((totalFrames * vCh).toInt())
            System.arraycopy(vSamples, 0, out, 0, minOf(vSamples.size, out.size))

            fun sampleAt(samples: ShortArray, channels: Int, frame: Int, ch: Int): Int {
                if (samples.isEmpty() || channels < 1) return 0
                val maxFrame = (samples.size / channels - 1).coerceAtLeast(0)
                val f = frame.coerceIn(0, maxFrame)
                val srcCh = if (channels == 1) 0 else minOf(ch, channels - 1)
                return samples[f * channels + srcCh].toInt()
            }

            onProgress("Mixing voice-over…")
            for (dstFrame in 0 until takeFramesDst) {
                val srcPos = dstFrame.toDouble() * tRate / vRate
                val src0 = kotlin.math.floor(srcPos).toInt()
                val frac = (srcPos - src0).toFloat()
                val src1 = minOf(src0 + 1, maxOf(tFrames - 1, 0))
                val outFrame = offsetFrames + dstFrame
                for (ch in 0 until vCh) {
                    val s0 = sampleAt(tSamples, tCh, src0, ch)
                    val s1 = sampleAt(tSamples, tCh, src1, ch)
                    val mixed = s0 + ((s1 - s0) * frac).toInt()
                    val idx = (outFrame * vCh + ch).toInt()
                    if (idx in out.indices) {
                        val sum = out[idx].toInt() + mixed
                        out[idx] = sum.coerceIn(-32768, 32767).toShort()
                    }
                }
            }
            writeWavFromShorts(tmpOut, out, vRate, vCh)
            saveToMediaStore(
                context, tmpOut,
                sanitizeFileName(baseName) + " (voiceover).wav",
                "audio/wav", isAudio = true
            )
        } finally {
            input.delete()
            tmpOut.delete()
        }
    }

    /** Basic voice remover: cancels the center (voice) channel of stereo audio. Works best on music/songs. */
    suspend fun removeVoice(
        context: Context,
        sourceUri: Uri,
        baseName: String,
        startMs: Long = 0,
        endMs: Long = Long.MAX_VALUE,
        onProgress: (String) -> Unit = {}
    ): Uri = withContext(Dispatchers.IO) {
        val input = copyToTemp(context, sourceUri)
        val tmpOut = File(context.cacheDir, "novoice_${UUID.randomUUID()}.wav")
        try {
            onProgress("Removing voice (basic)…")
            val (samples, rate, channels) = decodeToShorts(input, startMs, endMs)
            if (channels < 2) {
                throw IOException("Voice remover needs a stereo track — this file is mono")
            }
            val out = ShortArray(samples.size)
            var i = 0
            while (i + 1 < samples.size) {
                val diff = (((samples[i].toInt() - samples[i + 1].toInt()) / 2) * 0.9).toInt()
                    .coerceIn(-32768, 32767).toShort()
                out[i] = diff
                out[i + 1] = diff
                i += 2
            }
            writeWavFromShorts(tmpOut, out, rate, channels)
            saveToMediaStore(
                context, tmpOut,
                sanitizeFileName(baseName) + " (voice removed).wav",
                "audio/wav", isAudio = true
            )
        } finally {
            input.delete()
            tmpOut.delete()
        }
    }

    private fun decodeToShorts(input: File, startMs: Long, endMs: Long): Triple<ShortArray, Int, Int> {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
            extractor.setDataSource(input.absolutePath)
            val audioIndex = findTrack(extractor, wantVideo = false)
            if (audioIndex < 0) throw IOException("No audio track in that file")
            val format = extractor.getTrackFormat(audioIndex)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: throw IOException("Unknown audio format")
            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var pcmEncoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                format.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else 2
            extractor.selectTrack(audioIndex)
            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(format, null, null, 0)
            decoder.start()
            val startUs = startMs * 1000
            val endUs = if (endMs == Long.MAX_VALUE) Long.MAX_VALUE else endMs * 1000
            val baos = ByteArrayOutputStream()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                if (!inputDone) {
                    val inIndex = decoder.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val inBuffer = decoder.getInputBuffer(inIndex)!!
                        val size = extractor.readSampleData(inBuffer, 0)
                        val timeUs = extractor.sampleTime
                        when {
                            size < 0 -> {
                                decoder.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            }
                            timeUs >= endUs -> {
                                decoder.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            }
                            timeUs < startUs -> {
                                extractor.advance()
                                decoder.queueInputBuffer(inIndex, 0, 0, timeUs, 0)
                            }
                            else -> {
                                decoder.queueInputBuffer(inIndex, 0, size, timeUs - startUs, 0)
                                extractor.advance()
                            }
                        }
                    }
                }
                val outIndex = decoder.dequeueOutputBuffer(info, 10_000)
                when (outIndex) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFormat = decoder.outputFormat
                        if (outFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (outFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channels = outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                        if (outFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            pcmEncoding = outFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                    }
                    else -> if (outIndex >= 0) {
                        val outBuffer = decoder.getOutputBuffer(outIndex)!!
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            outBuffer.position(info.offset)
                            val bytes = ByteArray(info.size)
                            outBuffer.get(bytes)
                            baos.write(convertToPcm16(bytes, pcmEncoding))
                        }
                        decoder.releaseOutputBuffer(outIndex, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
            decoder.stop()
            val bytes = baos.toByteArray()
            val shorts = ShortArray(bytes.size / 2)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
            return Triple(shorts, sampleRate, channels)
        } finally {
            runCatching { decoder?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun writeWavFromShorts(file: File, shorts: ShortArray, sampleRate: Int, channels: Int) {
        FileOutputStream(file).use { out ->
            writeWavHeader(out, sampleRate, channels, shorts.size * 2L)
            val buffer = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN)
            for (s in shorts) {
                buffer.putShort(s)
                if (!buffer.hasRemaining()) {
                    buffer.flip()
                    out.write(buffer.array(), 0, buffer.limit())
                    buffer.clear()
                }
            }
            buffer.flip()
            if (buffer.hasRemaining()) {
                out.write(buffer.array(), 0, buffer.limit())
            }
        }
    }

    private fun copyToTemp(context: Context, uri: Uri): File {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IOException("Could not open source file")
        val dest = File(context.cacheDir, "export_src_${UUID.randomUUID()}")
        input.use { stream ->
            dest.outputStream().use { out -> stream.copyTo(out) }
        }
        return dest
    }

    private fun saveToMediaStore(context: Context, file: File, displayName: String, mime: String, isAudio: Boolean): Uri {
        val resolver = context.contentResolver
        val collection = if (isAudio) {
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                if (isAudio) "${Environment.DIRECTORY_MUSIC}/SnapVault" else "${Environment.DIRECTORY_MOVIES}/SnapVault"
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(collection, values)
            ?: throw IOException("Could not create output file")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { it.copyTo(out) }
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

    private fun findTrack(extractor: MediaExtractor, wantVideo: Boolean): Int {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (wantVideo && mime.startsWith("video/")) return i
            if (!wantVideo && mime.startsWith("audio/")) return i
        }
        return -1
    }

    /**
     * Copies selected tracks from [input] to [output] (MP4), keeping only samples
     * whose timestamps fall in [startUs, endUs) and rebasing timestamps to zero.
     * Uses the extractor's interleaved sample stream (single input file).
     */
    private fun muxFiltered(
        input: File,
        output: File,
        startUs: Long,
        endUs: Long,
        includeVideo: Boolean,
        includeAudio: Boolean
    ) {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(input.absolutePath)
            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val trackMap = mutableMapOf<Int, Int>()
            if (includeVideo) {
                val idx = findTrack(extractor, wantVideo = true)
                if (idx >= 0) trackMap[idx] = muxer.addTrack(extractor.getTrackFormat(idx))
            }
            if (includeAudio) {
                val idx = findTrack(extractor, wantVideo = false)
                if (idx >= 0) {
                    if (trackMap.containsKey(idx)) throw IOException("Track selection conflict")
                    trackMap[idx] = muxer.addTrack(extractor.getTrackFormat(idx))
                }
            }
            if (trackMap.isEmpty()) throw IOException("No suitable track found in that file")
            for (idx in trackMap.keys) extractor.selectTrack(idx)
            muxer.start()

            val buffer = ByteBuffer.allocate(1024 * 1024)
            val info = MediaCodec.BufferInfo()
            while (true) {
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                val trackIndex = extractor.sampleTrackIndex
                val outTrack = trackMap[trackIndex]
                val timeUs = extractor.sampleTime
                if (outTrack != null && timeUs >= startUs && timeUs < endUs) {
                    val flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else 0
                    info.set(0, size, (timeUs - startUs).coerceAtLeast(0), flags)
                    muxer.writeSampleData(outTrack, buffer, info)
                }
                extractor.advance()
            }
            muxer.stop()
        } finally {
            runCatching { extractor.release() }
            runCatching { muxer?.release() }
        }
    }

    private fun decodeToWav(input: File, outputWav: File, startMs: Long, endMs: Long) {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        val rawTmp = File(outputWav.parentFile, outputWav.name + ".raw")
        try {
            extractor.setDataSource(input.absolutePath)
            val audioIndex = findTrack(extractor, wantVideo = false)
            if (audioIndex < 0) throw IOException("No audio track in that file")
            val format = extractor.getTrackFormat(audioIndex)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: throw IOException("Unknown audio format")
            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var pcmEncoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                format.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                2 // ENCODING_PCM_16BIT
            }
            extractor.selectTrack(audioIndex)

            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(format, null, null, 0)
            decoder.start()

            val startUs = startMs * 1000
            val endUs = if (endMs == Long.MAX_VALUE) Long.MAX_VALUE else endMs * 1000
            FileOutputStream(rawTmp).use { rawOut ->
                val info = MediaCodec.BufferInfo()
                var inputDone = false
                var outputDone = false
                while (!outputDone) {
                    if (!inputDone) {
                        val inIndex = decoder.dequeueInputBuffer(10_000)
                        if (inIndex >= 0) {
                            val inBuffer = decoder.getInputBuffer(inIndex)!!
                            val size = extractor.readSampleData(inBuffer, 0)
                            val timeUs = extractor.sampleTime
                            when {
                                size < 0 -> {
                                    decoder.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputDone = true
                                }
                                timeUs >= endUs -> {
                                    decoder.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputDone = true
                                }
                                timeUs < startUs -> {
                                    // Skip out-of-range samples without feeding the decoder.
                                    extractor.advance()
                                    decoder.queueInputBuffer(inIndex, 0, 0, timeUs, 0)
                                }
                                else -> {
                                    decoder.queueInputBuffer(inIndex, 0, size, timeUs - startUs, 0)
                                    extractor.advance()
                                }
                            }
                        }
                    }
                    val outIndex = decoder.dequeueOutputBuffer(info, 10_000)
                    when (outIndex) {
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val outFormat = decoder.outputFormat
                            if (outFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                                sampleRate = outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            }
                            if (outFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                                channels = outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            }
                            if (outFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                                pcmEncoding = outFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            }
                        }
                        else -> if (outIndex >= 0) {
                            val outBuffer = decoder.getOutputBuffer(outIndex)!!
                            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                outBuffer.position(info.offset)
                                val bytes = ByteArray(info.size)
                                outBuffer.get(bytes)
                                rawOut.write(convertToPcm16(bytes, pcmEncoding))
                            }
                            decoder.releaseOutputBuffer(outIndex, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                outputDone = true
                            }
                        }
                    }
                }
            }
            decoder.stop()

            val dataSize = rawTmp.length()
            FileOutputStream(outputWav).use { wavOut ->
                writeWavHeader(wavOut, sampleRate.coerceAtLeast(8000), channels.coerceAtLeast(1), dataSize)
                rawTmp.inputStream().use { it.copyTo(wavOut) }
            }
        } finally {
            runCatching { decoder?.release() }
            runCatching { extractor.release() }
            rawTmp.delete()
        }
    }

    private fun convertToPcm16(bytes: ByteArray, pcmEncoding: Int): ByteArray {
        // 2 = ENCODING_PCM_16BIT, 3 = ENCODING_PCM_8BIT, 7 = ENCODING_PCM_FLOAT (API 29+ values from AudioFormat)
        return when (pcmEncoding) {
            7 -> {
                val floats = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                val out = ByteBuffer.allocate(floats.remaining() * 2).order(ByteOrder.LITTLE_ENDIAN)
                while (floats.hasRemaining()) {
                    val v = (floats.get() * 32767f).toInt().coerceIn(-32768, 32767)
                    out.putShort(v.toShort())
                }
                out.array()
            }
            3 -> {
                val out = ByteArray(bytes.size * 2)
                for (i in bytes.indices) {
                    val v = ((bytes[i].toInt() and 0xFF) - 128) * 256
                    out[i * 2] = (v and 0xFF).toByte()
                    out[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
                }
                out
            }
            else -> bytes
        }
    }

    private fun writeWavHeader(out: FileOutputStream, sampleRate: Int, channels: Int, dataSize: Long) {
        val byteRate = sampleRate * channels * 2
        val header = ByteArray(44)
        fun putAscii(at: Int, s: String) { for (i in s.indices) header[at + i] = s[i].code.toByte() }
        fun putInt(at: Int, v: Int) {
            header[at] = (v and 0xFF).toByte()
            header[at + 1] = ((v shr 8) and 0xFF).toByte()
            header[at + 2] = ((v shr 16) and 0xFF).toByte()
            header[at + 3] = ((v shr 24) and 0xFF).toByte()
        }
        fun putShort(at: Int, v: Int) {
            header[at] = (v and 0xFF).toByte()
            header[at + 1] = ((v shr 8) and 0xFF).toByte()
        }
        putAscii(0, "RIFF")
        putInt(4, 36 + dataSize.toInt())
        putAscii(8, "WAVE")
        putAscii(12, "fmt ")
        putInt(16, 16)
        putShort(20, 1) // PCM
        putShort(22, channels)
        putInt(24, sampleRate)
        putInt(28, byteRate)
        putShort(32, channels * 2)
        putShort(34, 16)
        putAscii(36, "data")
        putInt(40, dataSize.toInt())
        out.write(header)
    }
}
