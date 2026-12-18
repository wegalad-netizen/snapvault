package com.vidgrab.app.download

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.vidgrab.app.data.sanitizeFileName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.roundToInt

/**
 * Extracts audio (M4A copy or WAV decode) and trims clips from saved videos,
 * using MediaExtractor/MediaMuxer/MediaCodec only (no transcoding for M4A/video).
 */
data class FilterPreset(
    val name: String,
    val brightness: Float = 0f,
    val contrast: Float = 1f,
    val saturation: Float = 1f,
    val warmth: Float = 0f
) {
    companion object {
        val NONE = FilterPreset("None")
        val LIST = listOf(
            NONE,
            FilterPreset("Vivid", contrast = 1.2f, saturation = 1.45f),
            FilterPreset("Warm", brightness = 0.06f, contrast = 1.05f, saturation = 1.1f, warmth = 1f),
            FilterPreset("Cool", brightness = 0.02f, contrast = 1.05f, saturation = 1.05f, warmth = -1f),
            FilterPreset("Mono", saturation = 0f, contrast = 1.1f),
            FilterPreset("Dark", brightness = -0.16f, contrast = 1.25f, saturation = 0.9f)
        )
    }
}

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

    /**
     * CapCut-style export: trims the video, mixes optional voice-over and/or music
     * tracks (each at its own timeline offset and volume), and writes a new MP4.
     */
    suspend fun exportEditedVideo(
        context: Context,
        sourceUri: Uri,
        baseName: String,
        trimStartMs: Long,
        trimEndMs: Long,
        voiceFile: File? = null,
        voiceOffsetMs: Long = 0,
        musicFile: File? = null,
        musicOffsetMs: Long = 0,
        originalGain: Float = 1f,
        voiceGain: Float = 1f,
        musicGain: Float = 0.7f,
        rotationDegrees: Int = 0,
        speed: Float = 1f,
        subtitleFile: File? = null,
        burnIn: Boolean = false,
        filterPreset: FilterPreset = FilterPreset.NONE,
        overlayText: String? = null,
        overlayPosition: Float = 0.82f,
        overlayColor: Int = android.graphics.Color.WHITE,
        overlayScale: Float = 1f,
        targetAspect: Float = 0f,
        extraVoices: List<Pair<File, Long>> = emptyList(),
        onProgress: (String) -> Unit = {}
    ): Uri = withContext(Dispatchers.IO) {
        val input = copyToTemp(context, sourceUri)
        val videoOnly = File(context.cacheDir, "edited_video_${UUID.randomUUID()}.mp4")
        val mixedWav = File(context.cacheDir, "edited_audio_${UUID.randomUUID()}.wav")
        val aacFile = File(context.cacheDir, "edited_audio_${UUID.randomUUID()}.m4a")
        val finalOut = File(context.cacheDir, "edited_final_${UUID.randomUUID()}.mp4")
        var subbedFile: File? = null
        val startUs = trimStartMs * 1000
        val endUs = if (trimEndMs == Long.MAX_VALUE) Long.MAX_VALUE else trimEndMs * 1000
        try {
            onProgress("Trimming video…")
            var glSucceeded = false
            val useGl = burnIn || filterPreset.name != "None" || !overlayText.isNullOrBlank() || targetAspect > 0f
            if (useGl) {
                try {
                    onProgress("Rendering text/filters…")
                    glExportVideoOnly(
                        input, videoOnly,
                        if (burnIn) subtitleFile else null,
                        trimStartMs, trimEndMs, speed, rotationDegrees, filterPreset,
                        overlayText, overlayPosition, overlayColor, overlayScale, targetAspect
                    )
                    glSucceeded = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onProgress("GPU render failed — exporting without text/filters")
                    muxFiltered(
                        input, videoOnly, startUs, endUs,
                        includeVideo = true, includeAudio = false,
                        rotationDegrees = rotationDegrees, timeScale = speed
                    )
                }
            } else {
                muxFiltered(
                    input, videoOnly, startUs, endUs,
                    includeVideo = true, includeAudio = false,
                    rotationDegrees = rotationDegrees, timeScale = speed
                )
            }

            onProgress("Mixing audio…")
            val (vSamples, vRate, vCh) = decodeToShorts(input, trimStartMs, trimEndMs)
            val out = ShortArray(vSamples.size)
            for (i in vSamples.indices) {
                out[i] = (vSamples[i] * originalGain).toInt().coerceIn(-32768, 32767).toShort()
            }
            if (voiceFile != null) {
                val (tSamples, tRate, tCh) = decodeToShorts(voiceFile, 0, Long.MAX_VALUE)
                addMixedTrack(out, vRate, vCh, tSamples, tRate, tCh, voiceOffsetMs - trimStartMs, voiceGain)
            }
            if (musicFile != null) {
                val (mSamples, mRate, mCh) = decodeToShorts(musicFile, 0, Long.MAX_VALUE)
                addMixedTrack(out, vRate, vCh, mSamples, mRate, mCh, musicOffsetMs - trimStartMs, musicGain)
            }
            for ((extraFile, extraOffset) in extraVoices) {
                val (eSamples, eRate, eCh) = decodeToShorts(extraFile, 0, Long.MAX_VALUE)
                addMixedTrack(out, vRate, vCh, eSamples, eRate, eCh, extraOffset - trimStartMs, voiceGain)
            }

            onProgress("Encoding audio…")
            val encodeRate = if (speed != 1f && voiceFile == null && musicFile == null) {
                (vRate * speed).roundToInt().coerceAtLeast(8000)
            } else {
                vRate
            }
            encodePcmToM4a(out, encodeRate, vCh, aacFile)

            onProgress("Muxing final video…")
            remuxTwoFiles(videoOnly, aacFile, finalOut)
            val exportSource = if (subtitleFile != null && !glSucceeded) {
                val withSubs = File(context.cacheDir, "edited_subs_${UUID.randomUUID()}.mp4")
                subbedFile = withSubs
                try {
                    onProgress("Embedding subtitles…")
                    addSubtitleTrack(finalOut, subtitleFile, withSubs, trimStartMs)
                    withSubs
                } catch (e: Exception) {
                    withSubs.delete()
                    onProgress("Subtitle track skipped")
                    finalOut
                }
            } else {
                finalOut
            }
            saveToMediaStore(
                context, exportSource,
                sanitizeFileName(baseName) + " (edited).mp4",
                "video/mp4", isAudio = false
            )
        } finally {
            input.delete()
            videoOnly.delete()
            mixedWav.delete()
            aacFile.delete()
            finalOut.delete()
            subbedFile?.delete()
        }
    }

    data class SrtCue(val startMs: Long, val endMs: Long, val text: String)

    internal fun parseSrtInternal(content: String): List<SrtCue> {
        val result = mutableListOf<SrtCue>()
        val blocks = content.replace("\r\n", "\n").split(Regex("\n\\s*\n"))
        for (block in blocks) {
            val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val timeIndex = lines.indexOfFirst { it.contains("-->") }
            if (timeIndex < 0) continue
            val times = lines[timeIndex].split("-->").map { it.trim() }
            if (times.size < 2) continue
            fun parseTime(raw: String): Long? {
                val cleaned = raw.replace(".", ",")
                val parts = cleaned.split(":")
                if (parts.size < 3) return null
                val hours = parts[0].toLongOrNull() ?: return null
                val mins = parts[1].toLongOrNull() ?: return null
                val secParts = parts[2].split(",")
                val secs = secParts[0].toLongOrNull() ?: return null
                val millis = if (secParts.size > 1) secParts[1].padEnd(3, '0').take(3).toLongOrNull() ?: 0 else 0
                return ((hours * 60 + mins) * 60 + secs) * 1000 + millis
            }
            val start = parseTime(times[0]) ?: continue
            val end = parseTime(times[1]) ?: continue
            val text = lines.drop(timeIndex + 1).joinToString("\n")
            if (text.isNotBlank()) result.add(SrtCue(start, end, text))
        }
        return result.sortedBy { it.startMs }
    }

    private fun addSubtitleTrack(inputMp4: File, srtFile: File, output: File, trimOffsetMs: Long) {
        val cues = parseSrtInternal(srtFile.readText())
            .mapNotNull { cue ->
                val startUs = (cue.startMs - trimOffsetMs).coerceAtLeast(0) * 1000
                if (cue.endMs - trimOffsetMs <= 0) null else Triple(startUs, cue.text.replace("\n", " "), cue.endMs)
            }
            .sortedBy { it.first }
        if (cues.isEmpty()) throw IOException("No subtitle cues in range")

        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            videoExtractor.setDataSource(inputMp4.absolutePath)
            audioExtractor.setDataSource(inputMp4.absolutePath)
            val videoTrack = findTrack(videoExtractor, wantVideo = true)
            val audioTrack = findTrack(audioExtractor, wantVideo = false)
            if (videoTrack < 0) throw IOException("No video track for subtitle mux")
            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outVideo = muxer.addTrack(videoExtractor.getTrackFormat(videoTrack))
            val outAudio = if (audioTrack >= 0) muxer.addTrack(audioExtractor.getTrackFormat(audioTrack)) else -1
            val subFormat = MediaFormat.createSubtitleFormat("text/mp4", "en")
            val outSub = muxer.addTrack(subFormat)
            muxer.start()
            videoExtractor.selectTrack(videoTrack)
            if (audioTrack >= 0) audioExtractor.selectTrack(audioTrack)

            val vBuf = ByteBuffer.allocate(1024 * 1024)
            val aBuf = ByteBuffer.allocate(1024 * 1024)
            val info = MediaCodec.BufferInfo()
            var vSize = videoExtractor.readSampleData(vBuf, 0)
            var aSize = if (audioTrack >= 0) audioExtractor.readSampleData(aBuf, 0) else -1
            var subIndex = 0
            while (vSize >= 0 || aSize >= 0 || subIndex < cues.size) {
                val vTime = if (vSize >= 0) videoExtractor.sampleTime else Long.MAX_VALUE
                val aTime = if (aSize >= 0) audioExtractor.sampleTime else Long.MAX_VALUE
                val sTime = cues.getOrNull(subIndex)?.first ?: Long.MAX_VALUE
                when {
                    sTime <= vTime && sTime <= aTime -> {
                        val (timeUs, text, _) = cues[subIndex]
                        val textBytes = text.toByteArray(Charsets.UTF_8)
                        val sample = ByteArray(2 + textBytes.size)
                        sample[0] = (textBytes.size shr 8).toByte()
                        sample[1] = (textBytes.size and 0xFF).toByte()
                        System.arraycopy(textBytes, 0, sample, 2, textBytes.size)
                        info.set(0, sample.size, timeUs, 0)
                        muxer.writeSampleData(outSub, ByteBuffer.wrap(sample), info)
                        subIndex++
                    }
                    vTime <= aTime -> {
                        info.set(
                            0, vSize, vTime.coerceAtLeast(0),
                            if (videoExtractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                                MediaCodec.BUFFER_FLAG_KEY_FRAME
                            } else 0
                        )
                        muxer.writeSampleData(outVideo, vBuf, info)
                        videoExtractor.advance()
                        vSize = videoExtractor.readSampleData(vBuf, 0)
                    }
                    else -> {
                        info.set(0, aSize, aTime.coerceAtLeast(0), 0)
                        muxer.writeSampleData(outAudio, aBuf, info)
                        audioExtractor.advance()
                        aSize = audioExtractor.readSampleData(aBuf, 0)
                    }
                }
            }
            muxer.stop()
        } finally {
            runCatching { videoExtractor.release() }
            runCatching { audioExtractor.release() }
            runCatching { muxer?.release() }
        }
    }

    private fun addMixedTrack(
        out: ShortArray,
        baseRate: Int,
        baseChannels: Int,
        samples: ShortArray,
        rate: Int,
        channels: Int,
        offsetMs: Long,
        gain: Float
    ) {
        if (samples.isEmpty() || channels < 1 || baseChannels < 1 || rate < 1 || baseRate < 1) return
        val frames = samples.size / channels
        val offsetFrames = ((offsetMs.coerceAtLeast(0) / 1000.0) * baseRate).toLong()
        val dstFrames = ((frames.toDouble() * baseRate / rate).toLong())
        fun sampleAt(frame: Int, ch: Int): Int {
            val f = frame.coerceIn(0, (frames - 1).coerceAtLeast(0))
            val srcCh = if (channels == 1) 0 else minOf(ch, channels - 1)
            return samples[f * channels + srcCh].toInt()
        }
        for (dstFrame in 0 until dstFrames) {
            val srcPos = dstFrame.toDouble() * rate / baseRate
            val src0 = kotlin.math.floor(srcPos).toInt()
            val frac = (srcPos - src0).toFloat()
            val src1 = minOf(src0 + 1, maxOf(frames - 1, 0))
            val outFrame = offsetFrames + dstFrame
            for (ch in 0 until baseChannels) {
                val s0 = sampleAt(src0, ch)
                val s1 = sampleAt(src1, ch)
                val mixed = ((s0 + (s1 - s0) * frac) * gain).toInt()
                val idx = (outFrame * baseChannels + ch).toInt()
                if (idx in out.indices) {
                    out[idx] = (out[idx].toInt() + mixed).coerceIn(-32768, 32767).toShort()
                }
            }
        }
    }

    private fun encodePcmToM4a(shorts: ShortArray, sampleRate: Int, channels: Int, outFile: File) {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        var muxer: MediaMuxer? = null
        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val info = MediaCodec.BufferInfo()
            var muxerStarted = false
            var trackIndex = -1
            var inputDone = false
            var outputDone = false
            var framesFed = 0L
            val totalFrames = if (channels > 0) (shorts.size / channels).toLong() else 0L
            val chunkFrames = 1024L
            while (!outputDone) {
                if (!inputDone) {
                    val inIndex = encoder.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val inBuffer = encoder.getInputBuffer(inIndex)!!
                        val remainingFrames = totalFrames - framesFed
                        if (remainingFrames <= 0) {
                            val ts = (framesFed * 1_000_000L / sampleRate.coerceAtLeast(1))
                            encoder.queueInputBuffer(inIndex, 0, 0, ts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val framesNow = minOf(chunkFrames, remainingFrames)
                            inBuffer.clear()
                            val byteOrderBuf = inBuffer.order(ByteOrder.LITTLE_ENDIAN)
                            var f = 0L
                            while (f < framesNow && byteOrderBuf.remaining() >= channels * 2) {
                                val base = ((framesFed + f) * channels).toInt()
                                for (ch in 0 until channels) {
                                    byteOrderBuf.putShort(shorts[base + ch])
                                }
                                f++
                            }
                            val size = byteOrderBuf.position()
                            val ts = (framesFed * 1_000_000L / sampleRate.coerceAtLeast(1))
                            encoder.queueInputBuffer(inIndex, 0, size, ts, 0)
                            framesFed += f
                        }
                    }
                }
                val outIndex = encoder.dequeueOutputBuffer(info, 10_000)
                when (outIndex) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        trackIndex = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                    else -> if (outIndex >= 0) {
                        if (info.size > 0 && muxerStarted) {
                            val outBuffer = encoder.getOutputBuffer(outIndex)!!
                            outBuffer.position(info.offset)
                            outBuffer.limit(info.offset + info.size)
                            info.offset = 0
                            muxer.writeSampleData(trackIndex, outBuffer, info)
                        }
                        encoder.releaseOutputBuffer(outIndex, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
            encoder.stop()
            if (muxerStarted) muxer.stop()
        } finally {
            runCatching { encoder.release() }
            runCatching { muxer?.release() }
        }
    }

    private fun remuxTwoFiles(videoFile: File, audioFile: File, outFile: File) {
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            videoExtractor.setDataSource(videoFile.absolutePath)
            audioExtractor.setDataSource(audioFile.absolutePath)
            val videoTrack = findTrack(videoExtractor, wantVideo = true)
            val audioTrack = findTrack(audioExtractor, wantVideo = false)
            if (videoTrack < 0) throw IOException("No video track in edited video")
            if (audioTrack < 0) throw IOException("No audio track in mixed audio")
            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outVideo = muxer.addTrack(videoExtractor.getTrackFormat(videoTrack))
            val outAudio = muxer.addTrack(audioExtractor.getTrackFormat(audioTrack))
            muxer.start()
            videoExtractor.selectTrack(videoTrack)
            audioExtractor.selectTrack(audioTrack)
            val vBuf = ByteBuffer.allocate(1024 * 1024)
            val aBuf = ByteBuffer.allocate(1024 * 1024)
            val info = MediaCodec.BufferInfo()
            var vSize = videoExtractor.readSampleData(vBuf, 0)
            var aSize = audioExtractor.readSampleData(aBuf, 0)
            while (vSize >= 0 || aSize >= 0) {
                val useVideo = when {
                    aSize < 0 -> true
                    vSize < 0 -> false
                    else -> videoExtractor.sampleTime <= audioExtractor.sampleTime
                }
                if (useVideo) {
                    info.set(0, vSize, videoExtractor.sampleTime.coerceAtLeast(0),
                        if (videoExtractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                    muxer.writeSampleData(outVideo, vBuf, info)
                    videoExtractor.advance()
                    vSize = videoExtractor.readSampleData(vBuf, 0)
                } else {
                    info.set(0, aSize, audioExtractor.sampleTime.coerceAtLeast(0),
                        if (audioExtractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                    muxer.writeSampleData(outAudio, aBuf, info)
                    audioExtractor.advance()
                    aSize = audioExtractor.readSampleData(aBuf, 0)
                }
            }
            muxer.stop()
        } finally {
            runCatching { videoExtractor.release() }
            runCatching { audioExtractor.release() }
            runCatching { muxer?.release() }
        }
    }

    /** Exports multiple segments (trim-only path): cuts each segment then concatenates them into one MP4. */
    suspend fun exportSegments(
        context: Context,
        sourceUri: Uri,
        baseName: String,
        segments: List<Pair<Long, Long>>,
        speeds: List<Float> = emptyList(),
        rotationDegrees: Int = 0,
        fadeTransitions: Boolean = true,
        onProgress: (String) -> Unit = {}
    ): Uri = withContext(Dispatchers.IO) {
        val input = copyToTemp(context, sourceUri)
        val segFiles = mutableListOf<File>()
        val finalOut = File(context.cacheDir, "segments_final_${UUID.randomUUID()}.mp4")
        try {
            segments.forEachIndexed { index, (startMs, endMs) ->
                onProgress("Preparing clip ${index + 1} of ${segments.size}…")
                val segOut = File(context.cacheDir, "seg_${UUID.randomUUID()}.mp4")
                val endUs = if (endMs == Long.MAX_VALUE) Long.MAX_VALUE else endMs * 1000
                val rawSegVideo = File(context.cacheDir, "segv_${UUID.randomUUID()}.mp4")
                val segAudio = File(context.cacheDir, "sega_${UUID.randomUUID()}.m4a")
                if (!fadeTransitions) {
                    muxFiltered(
                        input, segOut, startMs * 1000, endUs,
                        includeVideo = true, includeAudio = true,
                        rotationDegrees = rotationDegrees,
                        timeScale = speeds.getOrElse(index) { 1f }
                    )
                    segFiles.add(segOut)
                    return@forEachIndexed
                }
                try {
                    glExportVideoOnly(
                        input, rawSegVideo, null, startMs, endMs,
                        speeds.getOrElse(index) { 1f }, rotationDegrees, FilterPreset.NONE,
                        fadeInMs = if (index == 0) 0 else 500,
                        fadeOutMs = if (index == segments.lastIndex) 0 else 500
                    )
                    muxFiltered(
                        input, segAudio, startMs * 1000, endUs,
                        includeVideo = false, includeAudio = true,
                        timeScale = speeds.getOrElse(index) { 1f }
                    )
                    remuxTwoFiles(rawSegVideo, segAudio, segOut)
                    onProgress("Preparing clip ${index + 1} of ${segments.size}…")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    muxFiltered(
                        input, segOut, startMs * 1000, endUs,
                        includeVideo = true, includeAudio = true,
                        rotationDegrees = rotationDegrees,
                        timeScale = speeds.getOrElse(index) { 1f }
                    )
                } finally {
                    rawSegVideo.delete()
                    segAudio.delete()
                }
                segFiles.add(segOut)
            }
            onProgress("Joining clips…")
            concatVideos(segFiles, finalOut)
            saveToMediaStore(
                context, finalOut,
                sanitizeFileName(baseName) + " (edited).mp4",
                "video/mp4", isAudio = false
            )
        } finally {
            input.delete()
            segFiles.forEach { it.delete() }
            finalOut.delete()
        }
    }

    private fun concatVideos(files: List<File>, output: File) {
        if (files.isEmpty()) throw IOException("No clips to join")
        var muxer: MediaMuxer? = null
        try {
            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var outVideoTrack = -1
            var outAudioTrack = -1
            var offsetUs = 0L
            val buffer = ByteBuffer.allocate(1024 * 1024)
            val info = MediaCodec.BufferInfo()

            for ((fileIndex, file) in files.withIndex()) {
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(file.absolutePath)
                    val trackMap = mutableMapOf<Int, Int>()
                    var fileDurationUs = 0L
                    for (i in 0 until extractor.trackCount) {
                        val fmt = extractor.getTrackFormat(i)
                        val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                        if (fileIndex == 0) {
                            if (mime.startsWith("video/")) outVideoTrack = muxer.addTrack(fmt)
                            else if (mime.startsWith("audio/")) outAudioTrack = muxer.addTrack(fmt)
                        }
                        val mapped = when {
                            mime.startsWith("video/") -> outVideoTrack
                            mime.startsWith("audio/") -> outAudioTrack
                            else -> -1
                        }
                        if (mapped >= 0) trackMap[i] = mapped
                        if (fileDurationUs == 0L && fmt.containsKey(MediaFormat.KEY_DURATION)) {
                            fileDurationUs = fmt.getLong(MediaFormat.KEY_DURATION)
                        }
                    }
                    if (outVideoTrack < 0) throw IOException("No video track in clip ${fileIndex + 1}")
                    if (fileIndex == 0) muxer.start()
                    for (idx in trackMap.keys) extractor.selectTrack(idx)
                    var lastTs = 0L
                    while (true) {
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) break
                        val outTrack = trackMap[extractor.sampleTrackIndex]
                        val ts = extractor.sampleTime
                        if (ts > lastTs) lastTs = ts
                        if (outTrack != null) {
                            val flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                                MediaCodec.BUFFER_FLAG_KEY_FRAME
                            } else 0
                            info.set(0, size, (ts + offsetUs).coerceAtLeast(0), flags)
                            muxer.writeSampleData(outTrack, buffer, info)
                        }
                        extractor.advance()
                    }
                    offsetUs += if (fileDurationUs > 0) fileDurationUs else lastTs
                } finally {
                    runCatching { extractor.release() }
                }
            }
            muxer.stop()
        } finally {
            runCatching { muxer?.release() }
        }
    }

    // ---------- GL burn-in (text + filters) via decoder -> SurfaceTexture -> EGL -> encoder surface ----------

    private fun glCompileShader(type: Int, code: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, code)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw IOException("GL shader compile failed: $log")
        }
        return shader
    }

    private fun glBuildProgram(): Int {
        val vertexCode = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uTexMatrix;
            varying vec2 vTex;
            void main() {
                gl_Position = aPosition;
                vTex = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
        """.trimIndent()
        val fragmentCode = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform sampler2D uScene;
            uniform sampler2D uText;
            uniform mat4 uTexMatrix;
            uniform float uBrightness;
            uniform float uContrast;
            uniform float uSaturation;
            uniform float uWarmth;
            uniform float uFade;
            uniform float uTextAlpha;
            uniform vec2 uCropScale;
            uniform vec2 uCropOffset;
            varying vec2 vTex;
            void main() {
                vec3 c = texture2D(uScene, vTex * uCropScale + uCropOffset).rgb;
                c = (c - 0.5) * uContrast + 0.5 + uBrightness;
                float luma = dot(c, vec3(0.299, 0.587, 0.114));
                c = mix(vec3(luma), c, uSaturation);
                c *= vec3(1.0 + 0.18 * uWarmth, 1.0, 1.0 - 0.18 * uWarmth);
                c = clamp(c, 0.0, 1.0);
                vec4 t = texture2D(uText, vTex);
                vec3 col = mix(c, t.rgb, t.a * uTextAlpha) * uFade;
                gl_FragColor = vec4(col, 1.0);
            }
        """.trimIndent()
        val program = GLES20.glCreateProgram()
        val vs = glCompileShader(GLES20.GL_VERTEX_SHADER, vertexCode)
        val fs = glCompileShader(GLES20.GL_FRAGMENT_SHADER, fragmentCode)
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (linkStatus[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(program)
            GLES20.glDeleteProgram(program)
            throw IOException("GL program link failed: $log")
        }
        return program
    }

    private fun glSetupTexture(target: Int) {
        GLES20.glBindTexture(target, 0)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
    }

    private fun glUpdateTextTexture(
        texId: Int,
        text: String?,
        width: Int,
        height: Int = width,
        anchorFraction: Float = 0.82f,
        color: Int = android.graphics.Color.WHITE,
        scale: Float = 1f
    ) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        val bmp: Bitmap
        if (text.isNullOrBlank()) {
            bmp = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        } else {
            val safeW = width.coerceAtLeast(2)
            val safeH = height.coerceAtLeast(2)
            bmp = Bitmap.createBitmap(safeW, safeH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = color
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textSize = (safeH * 0.055f * scale).coerceAtLeast(12f)
                textAlign = Paint.Align.CENTER
                setShadowLayer(6f, 0f, 3f, android.graphics.Color.BLACK)
            }
            val lines = text.split("\n").take(2)
            val centerY = safeH * anchorFraction
            lines.forEachIndexed { idx, line ->
                val y = centerY + (idx - (lines.size - 1) / 2f) * paint.textSize * 1.15f
                canvas.drawText(line, safeW / 2f, y, paint)
            }
        }
        try {
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
        } finally {
            bmp.recycle()
        }
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
    }

    /**
     * Re-encodes the video track through OpenGL, burning in [srtFile] captions (if any) and applying
     * [preset] color adjustments. Output is video-only MP4 (audio handled by the caller).
     */
    private fun glExportVideoOnly(
        input: File,
        output: File,
        srtFile: File?,
        trimStartMs: Long,
        trimEndMs: Long,
        speed: Float,
        rotationDegrees: Int,
        preset: FilterPreset,
        overlayText: String? = null,
        overlayPosition: Float = 0.82f,
        overlayColor: Int = android.graphics.Color.WHITE,
        overlayScale: Float = 1f,
        targetAspect: Float = 0f,
        fadeInMs: Long = 0,
        fadeOutMs: Long = 0
    ) {
        val startUs = trimStartMs * 1000
        val endUs = if (trimEndMs == Long.MAX_VALUE) Long.MAX_VALUE else trimEndMs * 1000

        val cues: List<Triple<Long, Long, String>> = if (srtFile != null) {
            parseSrtInternal(srtFile.readText())
                .mapNotNull { cue ->
                    val adjStart = cue.startMs - trimStartMs
                    val adjEnd = cue.endMs - trimStartMs
                    if (adjEnd <= 0) null else Triple(
                        adjStart.coerceAtLeast(0) * 1000,
                        adjEnd.coerceAtLeast(0) * 1000,
                        cue.text
                    )
                }
                .sortedBy { it.first }
        } else {
            emptyList()
        }

        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var surfaceTexture: SurfaceTexture? = null
        var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        var program = 0
        val texIds = IntArray(2)

        try {
            extractor.setDataSource(input.absolutePath)
            val videoIndex = findTrack(extractor, wantVideo = true)
            if (videoIndex < 0) throw IOException("No video track in that file")
            val format = extractor.getTrackFormat(videoIndex)
            val width = format.getInteger(MediaFormat.KEY_WIDTH)
            val height = format.getInteger(MediaFormat.KEY_HEIGHT)
            val frameRate = if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                format.getInteger(MediaFormat.KEY_FRAME_RATE).coerceIn(1, 60)
            } else 30
            val mime = format.getString(MediaFormat.KEY_MIME) ?: throw IOException("Unknown video format")
            extractor.selectTrack(videoIndex)

            // Encoder (+ its input surface as the EGL window surface)
            var encWidth = width
            var encHeight = height
            var cropScaleX = 1f
            var cropScaleY = 1f
            var cropOffX = 0f
            var cropOffY = 0f
            if (targetAspect > 0f) {
                val srcAspect = width.toFloat() / height
                if (targetAspect < srcAspect) {
                    encWidth = (height * targetAspect).toInt().let { if (it % 2 == 0) it else it - 1 }.coerceAtLeast(2)
                    cropScaleX = encWidth.toFloat() / width
                    cropOffX = (1f - cropScaleX) / 2f
                } else if (targetAspect > srcAspect) {
                    encHeight = (width / targetAspect).toInt().let { if (it % 2 == 0) it else it - 1 }.coerceAtLeast(2)
                    cropScaleY = encHeight.toFloat() / height
                    cropOffY = (1f - cropScaleY) / 2f
                }
            }
            val encoderFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encWidth, encHeight).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(
                    MediaFormat.KEY_BIT_RATE,
                    (width.toLong() * height * 4).coerceIn(2_000_000L, 24_000_000L).toInt()
                )
                setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                if (rotationDegrees != 0) setInteger(MediaFormat.KEY_ROTATION, rotationDegrees)
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder.configure(encoderFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val encoderSurface = encoder.createInputSurface()
            encoder.start()

            // EGL setup
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val version = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) throw IOException("EGL init failed")
            val configAttribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                0x3142, 1, // EGL_RECORDABLE_ANDROID
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) ||
                numConfigs[0] < 1
            ) throw IOException("No EGL config")
            val config = configs[0]!!
            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (eglContext == EGL14.EGL_NO_CONTEXT) throw IOException("EGL context failed")
            eglSurface = EGL14.eglCreateWindowSurface(
                eglDisplay, config, encoderSurface, intArrayOf(EGL14.EGL_NONE), 0
            )
            if (eglSurface == EGL14.EGL_NO_SURFACE) throw IOException("EGL window surface failed")
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                throw IOException("EGL make current failed")
            }

            GLES20.glGenTextures(2, texIds, 0)
            val sceneTex = texIds[0]
            val textTex = texIds[1]
            glSetupTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, sceneTex)
            surfaceTexture = SurfaceTexture(sceneTex)
            surfaceTexture.setDefaultBufferSize(width, height)
            if (!overlayText.isNullOrBlank()) {
                glUpdateTextTexture(textTex, overlayText, encWidth, encHeight, overlayPosition, overlayColor, overlayScale)
            } else {
                glUpdateTextTexture(textTex, null, encWidth, encHeight)
            }

            program = glBuildProgram()
            val posLoc = GLES20.glGetAttribLocation(program, "aPosition")
            val texLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
            val texMatrixLoc = GLES20.glGetUniformLocation(program, "uTexMatrix")
            val sceneLoc = GLES20.glGetUniformLocation(program, "uScene")
            val textLoc = GLES20.glGetUniformLocation(program, "uText")
            val brightLoc = GLES20.glGetUniformLocation(program, "uBrightness")
            val contrastLoc = GLES20.glGetUniformLocation(program, "uContrast")
            val satLoc = GLES20.glGetUniformLocation(program, "uSaturation")
            val warmLoc = GLES20.glGetUniformLocation(program, "uWarmth")
            val fadeLoc = GLES20.glGetUniformLocation(program, "uFade")
            val textAlphaLoc = GLES20.glGetUniformLocation(program, "uTextAlpha")
            val cropScaleLoc = GLES20.glGetUniformLocation(program, "uCropScale")
            val cropOffsetLoc = GLES20.glGetUniformLocation(program, "uCropOffset")

            val quad = floatArrayOf(
                -1f, -1f, 0f, 1f,
                1f, -1f, 1f, 1f,
                -1f, 1f, 0f, 0f,
                1f, 1f, 1f, 0f
            )
            val quadBuffer = ByteBuffer.allocateDirect(quad.size * 4)
                .order(ByteOrder.nativeOrder())
                .apply { asFloatBuffer().put(quad); position(0) }

            // Decoder feeding the SurfaceTexture
            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(format, Surface(surfaceTexture), null, 0)
            decoder.start()

            val presentationMethod = runCatching {
                EGL14::class.java.getMethod(
                    "eglPresentationTimeANDROID",
                    EGL14::class.java, EGL14::class.java, Long::class.javaPrimitiveType
                )
            }.getOrNull()

            val frameLock = Object()
            var frameAvailable = false
            surfaceTexture.setOnFrameAvailableListener({ _ ->
                synchronized(frameLock) {
                    frameAvailable = true
                    (frameLock as java.lang.Object).notify()
                }
            }, Handler(Looper.getMainLooper()))

            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val muxInfo = MediaCodec.BufferInfo()
            var trackIndex = -1
            var muxerStarted = false

            val transformMatrix = FloatArray(16)
            val decInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var decoderDone = false
            var encoderEosSignaled = false
            var encoderDone = false
            var currentCueIndex = -2
            var framesRendered = 0L
            val maxFrames = ((endUs - startUs) / 1_000_000.0 * frameRate * 2 + 1000).toLong().coerceAtLeast(2000)

            fun drainEncoder(): Boolean {
                var sawEos = false
                while (true) {
                    val outIdx = encoder.dequeueOutputBuffer(muxInfo, 0)
                    when (outIdx) {
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            trackIndex = muxer.addTrack(encoder.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                        else -> if (outIdx >= 0) {
                            if (muxInfo.size > 0 && muxerStarted) {
                                val ob = encoder.getOutputBuffer(outIdx)!!
                                ob.position(muxInfo.offset)
                                ob.limit(muxInfo.offset + muxInfo.size)
                                muxInfo.offset = 0
                                muxer.writeSampleData(trackIndex, ob, muxInfo)
                            }
                            encoder.releaseOutputBuffer(outIdx, false)
                            if (muxInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) sawEos = true
                        } else break
                    }
                    if (outIdx < 0) break
                }
                return sawEos
            }

            while (!encoderDone) {
                if (framesRendered > maxFrames) throw IOException("Video rendering timed out")

                if (!inputDone) {
                    val inIndex = decoder.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val inBuffer = decoder.getInputBuffer(inIndex)!!
                        val size = extractor.readSampleData(inBuffer, 0)
                        val t = extractor.sampleTime
                        when {
                            size < 0 -> {
                                decoder.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            }
                            t >= endUs -> {
                                decoder.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            }
                            t < startUs -> {
                                extractor.advance()
                                decoder.queueInputBuffer(inIndex, 0, 0, t, 0)
                            }
                            else -> {
                                decoder.queueInputBuffer(inIndex, 0, size, t, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIndex = decoder.dequeueOutputBuffer(decInfo, 10_000)
                when (outIndex) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                    else -> if (outIndex >= 0) {
                        val srcPtsUs = decInfo.presentationTimeUs
                        val render = srcPtsUs >= startUs && srcPtsUs < endUs
                        decoder.releaseOutputBuffer(outIndex, render)
                        if (render) {
                            synchronized(frameLock) {
                                if (!frameAvailable) {
                                    (frameLock as java.lang.Object).wait(2500)
                                }
                                frameAvailable = false
                            }
                            surfaceTexture.updateTexImage()
                            surfaceTexture.getTransformMatrix(transformMatrix)

                            val adjUs = srcPtsUs - startUs
                            val cueIdx = cues.indexOfFirst { adjUs >= it.first && adjUs < it.second }
                            if (overlayText.isNullOrBlank() && cueIdx != currentCueIndex) {
                                currentCueIndex = cueIdx
                                glUpdateTextTexture(textTex, cues.getOrNull(cueIdx)?.third, encWidth, encHeight)
                            }

                            EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
                            GLES20.glViewport(0, 0, encWidth, encHeight)
                            GLES20.glClearColor(0f, 0f, 0f, 1f)
                            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                            GLES20.glUseProgram(program)
                            GLES20.glUniformMatrix4fv(texMatrixLoc, 1, false, transformMatrix, 0)
                            GLES20.glUniform1f(brightLoc, preset.brightness)
                            GLES20.glUniform1f(contrastLoc, preset.contrast)
                            GLES20.glUniform1f(satLoc, preset.saturation)
                            GLES20.glUniform1f(warmLoc, preset.warmth)
                            var fadeFactor = 1f
                            if (fadeInMs > 0) {
                                val fIn = adjUs.toFloat() / (fadeInMs * 1000f)
                                if (fIn < fadeFactor) fadeFactor = fIn
                            }
                            if (fadeOutMs > 0) {
                                val remainingUs = (endUs - startUs) - adjUs
                                val fOut = remainingUs.toFloat() / (fadeOutMs * 1000f)
                                if (fOut < fadeFactor) fadeFactor = fOut
                            }
                            GLES20.glUniform1f(fadeLoc, fadeFactor.coerceIn(0f, 1f))
                            val textAlpha = if (!overlayText.isNullOrBlank()) {
                                (adjUs.toFloat() / 600_000f).coerceIn(0f, 1f)
                            } else {
                                val cue = cues.getOrNull(currentCueIndex)
                                if (cue == null) 0f else ((adjUs - cue.first).toFloat() / 300_000f).coerceIn(0f, 1f)
                            }
                            GLES20.glUniform1f(textAlphaLoc, textAlpha)
                            GLES20.glUniform2f(cropScaleLoc, cropScaleX, cropScaleY)
                            GLES20.glUniform2f(cropOffsetLoc, cropOffX, cropOffY)
                            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, sceneTex)
                            GLES20.glUniform1i(sceneLoc, 0)
                            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
                            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textTex)
                            GLES20.glUniform1i(textLoc, 1)
                            val posBuf = quadBuffer.duplicate()
                            GLES20.glEnableVertexAttribArray(posLoc)
                            GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 16, posBuf)
                            val texBuf = quadBuffer.duplicate()
                            texBuf.position(2)
                            GLES20.glEnableVertexAttribArray(texLoc)
                            GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 16, texBuf)
                            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                            GLES20.glDisableVertexAttribArray(posLoc)
                            GLES20.glDisableVertexAttribArray(texLoc)
                            val outPtsUs = if (speed == 1f) adjUs else (adjUs / speed).toLong()
                            // Exact presentation timestamps when the hidden EGL14 method is reachable via reflection.
                            runCatching {
                                presentationMethod?.invoke(null, eglDisplay, eglSurface, outPtsUs * 1000)
                            }
                            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
                            framesRendered++
                        }
                        if (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) decoderDone = true
                    }
                }

                if (decoderDone && !encoderEosSignaled) {
                    runCatching { encoder.signalEndOfInputStream() }
                    encoderEosSignaled = true
                }
                if (drainEncoder()) encoderDone = true
                if (decoderDone && encoderEosSignaled) {
                    // Final drain with blocking dequeue inside drain loop bounds
                    var guard = 0
                    while (!encoderDone && guard++ < 50) {
                        val outIdx = encoder.dequeueOutputBuffer(muxInfo, 10_000)
                        when (outIdx) {
                            MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                trackIndex = muxer.addTrack(encoder.outputFormat)
                                muxer.start()
                                muxerStarted = true
                            }
                            else -> if (outIdx >= 0) {
                                if (muxInfo.size > 0 && muxerStarted) {
                                    val ob = encoder.getOutputBuffer(outIdx)!!
                                    ob.position(muxInfo.offset)
                                    ob.limit(muxInfo.offset + muxInfo.size)
                                    muxInfo.offset = 0
                                    muxer.writeSampleData(trackIndex, ob, muxInfo)
                                }
                                encoder.releaseOutputBuffer(outIdx, false)
                                if (muxInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) encoderDone = true
                            } else break
                        }
                    }
                }
            }
            if (muxerStarted) muxer.stop()
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { surfaceTexture?.release() }
            if (program != 0) runCatching { GLES20.glDeleteProgram(program) }
            if (texIds[0] != 0 || texIds[1] != 0) {
                runCatching { GLES20.glDeleteTextures(2, texIds, 0) }
            }
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                runCatching { EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT) }
                runCatching { EGL14.eglDestroySurface(eglDisplay, eglSurface) }
                runCatching { EGL14.eglDestroyContext(eglDisplay, eglContext) }
                runCatching { EGL14.eglTerminate(eglDisplay) }
            }
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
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
        includeAudio: Boolean,
        rotationDegrees: Int = 0,
        timeScale: Float = 1f
    ) {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(input.absolutePath)
            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val trackMap = mutableMapOf<Int, Int>()
            if (includeVideo) {
                val idx = findTrack(extractor, wantVideo = true)
                if (idx >= 0) {
                    val srcFormat = extractor.getTrackFormat(idx)
                    val outFormat = if (rotationDegrees != 0) {
                        MediaFormat(srcFormat).apply {
                            setInteger(MediaFormat.KEY_ROTATION, rotationDegrees)
                        }
                    } else {
                        srcFormat
                    }
                    trackMap[idx] = muxer.addTrack(outFormat)
                }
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
                    val outTimeUs = if (timeScale == 1f) {
                        (timeUs - startUs).coerceAtLeast(0)
                    } else {
                        ((timeUs - startUs).toFloat() / timeScale).toLong().coerceAtLeast(0)
                    }
                    info.set(0, size, outTimeUs, flags)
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
