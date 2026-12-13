package com.vidgrab.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.view.Surface
import android.view.TextureView
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.vidgrab.app.data.PeaksStore
import com.vidgrab.app.data.TakeMeta
import com.vidgrab.app.data.TakeStore
import com.vidgrab.app.download.ClipExporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private data class EditorSegment(val startSec: Float, val endSec: Float, val speed: Float = 1f)

@Composable
fun EditorScreen(fileUri: String, title: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val holder = remember { PlayerHolder() }

    var prepared by remember { mutableStateOf(false) }
    var isPlaying by remember { mutableStateOf(false) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var aspect by remember { mutableFloatStateOf(16f / 9f) }
    var peaks by remember { mutableStateOf<List<Float>>(emptyList()) }
    var trimStartSec by remember { mutableFloatStateOf(0f) }
    var trimEndSec by remember { mutableFloatStateOf(-1f) } // -1 = to the end
    var origGain by remember { mutableFloatStateOf(1f) }
    var voiceGain by remember { mutableFloatStateOf(1f) }
    var voiceTake by remember { mutableStateOf<TakeMeta?>(null) }
    var musicFile by remember { mutableStateOf<File?>(null) }
    var musicName by remember { mutableStateOf<String?>(null) }
    var musicOffsetMs by remember { mutableLongStateOf(0L) }
    var showMusicPicker by remember { mutableStateOf(false) }
    var recording by remember { mutableStateOf(false) }
    var exportingStatus by remember { mutableStateOf<String?>(null) }
    var filmFrames by remember { mutableStateOf<List<Bitmap>>(emptyList()) }
    var rotationDegrees by remember { mutableIntStateOf(0) }
    var clipSpeed by remember { mutableFloatStateOf(1f) }
    var segments by remember { mutableStateOf(listOf(EditorSegment(0f, 0f, 1f))) }
    var selectedSegmentIndex by remember { mutableIntStateOf(0) }
    var undoSegments by remember { mutableStateOf<List<EditorSegment>?>(null) }

    BackHandler { onBack() }

    DisposableEffect(fileUri) {
        onDispose {
            runCatching { holder.recorder?.stop() }
            runCatching { holder.recorder?.release() }
            holder.recorder = null
            runCatching { holder.player?.release() }
            holder.player = null
        }
    }

    val durationSec = (durationMs / 1000f).coerceAtLeast(1f)
    val effectiveEndSec = if (trimEndSec < 0f) durationSec else trimEndSec.coerceIn(0f, durationSec)

    fun commitTrimToSegment() {
        val end = if (trimEndSec < 0f) durationSec else trimEndSec
        segments = segments.mapIndexed { idx, seg ->
            if (idx == selectedSegmentIndex) seg.copy(startSec = trimStartSec, endSec = end, speed = clipSpeed) else seg
        }
    }

    fun selectSegment(index: Int) {
        commitTrimToSegment()
        val target = index.coerceIn(0, segments.lastIndex)
        selectedSegmentIndex = target
        val seg = segments[target]
        trimStartSec = seg.startSec
        trimEndSec = seg.endSec
        clipSpeed = seg.speed
    }

    fun splitAtPlayhead() {
        commitTrimToSegment()
        val current = segments.getOrNull(selectedSegmentIndex) ?: return
        val t = positionMs / 1000f
        if (t <= current.startSec + 0.3f || t >= current.endSec - 0.3f) {
            context.showToast("Move the playhead inside the clip to split it")
            return
        }
        undoSegments = segments
        val updated = segments.toMutableList()
        updated[selectedSegmentIndex] = current.copy(endSec = t)
        updated.add(selectedSegmentIndex + 1, EditorSegment(t, current.endSec, current.speed))
        segments = updated
        selectedSegmentIndex += 1
        val right = updated[selectedSegmentIndex]
        trimStartSec = right.startSec
        trimEndSec = right.endSec
        clipSpeed = right.speed
    }

    LaunchedEffect(durationMs) {
        if (durationMs > 0 && segments.size == 1 && segments[0].endSec == 0f) {
            val seg = segments[0].copy(endSec = durationMs / 1000f)
            segments = listOf(seg)
            trimEndSec = seg.endSec
        }
    }

    fun startRecording() {
        runCatching {
            holder.recordingStartOffsetMs =
                runCatching { holder.player?.currentPosition?.toLong() ?: 0L }.getOrDefault(0L)
            val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION") MediaRecorder()
            }
            val dir = File(context.cacheDir, "takes").apply { mkdirs() }
            val out = File(dir, "take_${System.currentTimeMillis()}.m4a")
            recorder.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioSamplingRate(44100)
                setAudioEncodingBitRate(128000)
                setOutputFile(out.absolutePath)
                prepare()
                start()
            }
            holder.recorder = recorder
            holder.recordingFile = out
            recording = true
        }.onFailure {
            context.showToast("Could not start recording (microphone permission?)")
            recording = false
        }
    }

    fun stopRecording() {
        runCatching { holder.recorder?.stop() }
        runCatching { holder.recorder?.release() }
        holder.recorder = null
        recording = false
        val file = holder.recordingFile
        holder.recordingFile = null
        if (file != null && file.exists() && file.length() > 0) {
            val meta = TakeMeta(
                file.absolutePath, "Take ${TakeStore.load(context, fileUri).size + 1}",
                System.currentTimeMillis(), startOffsetMs = holder.recordingStartOffsetMs
            )
            TakeStore.add(context, fileUri, meta)
            voiceTake = meta
            context.showToast("Voice take added at ${formatClock(meta.startOffsetMs)}")
        }
    }

    val recordPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startRecording() else context.showToast("Microphone permission denied")
    }

    fun startExport() {
        if (exportingStatus != null) return
        commitTrimToSegment()
        val exportSegments = segments
        val useSegments = exportSegments.size > 1
        if (useSegments && (voiceTake != null || musicFile != null)) {
            context.showToast("Voice/music exports use one clip range — remove splits or clear voice/music")
            return
        }
        val startMs = (trimStartSec * 1000).toLong().coerceAtLeast(0)
        val endMs = if (trimEndSec < 0f) Long.MAX_VALUE else (trimEndSec * 1000).toLong()
        exportingStatus = "Preparing…"
        scope.launch {
            try {
                if (useSegments) {
                    ClipExporter.exportSegments(
                        context = context,
                        sourceUri = Uri.parse(fileUri),
                        baseName = title.substringBeforeLast('.'),
                        segments = exportSegments.map {
                            Pair((it.startSec * 1000).toLong(), (it.endSec * 1000).toLong())
                        },
                        speeds = exportSegments.map { it.speed },
                        rotationDegrees = rotationDegrees
                    ) { msg -> exportingStatus = msg }
                } else {
                    ClipExporter.exportEditedVideo(
                        context = context,
                        sourceUri = Uri.parse(fileUri),
                        baseName = title.substringBeforeLast('.'),
                        trimStartMs = startMs,
                        trimEndMs = endMs,
                        voiceFile = voiceTake?.let { File(it.path) },
                        voiceOffsetMs = voiceTake?.startOffsetMs ?: 0L,
                        musicFile = musicFile,
                        musicOffsetMs = musicOffsetMs,
                        originalGain = origGain,
                        voiceGain = voiceGain,
                        rotationDegrees = rotationDegrees,
                        speed = if (voiceTake == null && musicFile == null) clipSpeed else 1f
                    ) { msg -> exportingStatus = msg }
                }
                exportingStatus = null
                context.showToast("Edited video saved to Movies/SnapVault")
            } catch (e: Exception) {
                exportingStatus = null
                context.showToast("Export failed: ${e.message ?: "error"}")
            }
        }
    }

    LaunchedEffect(prepared) {
        while (prepared) {
            val mp = holder.player
            if (mp != null) {
                runCatching {
                    positionMs = mp.currentPosition.toLong()
                    if (durationMs == 0L) durationMs = mp.duration.toLong().coerceAtLeast(0L)
                    isPlaying = mp.isPlaying
                }
            }
            delay(250)
        }
    }

    LaunchedEffect(fileUri) {
        voiceTake = TakeStore.load(context, fileUri).maxByOrNull { it.createdAt }
        // Metadata: duration + aspect ratio
        withContext(Dispatchers.IO) {
            runCatching {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(context, Uri.parse(fileUri))
                    val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                    val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                    val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                    val dur = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                    if (w > 0 && h > 0) {
                        val effW = if (rot == 90 || rot == 270) h else w
                        val effH = if (rot == 90 || rot == 270) w else h
                        val ratio = effW.toFloat() / effH.toFloat()
                        withContext(Dispatchers.Main) { aspect = ratio }
                    }
                    if (dur > 0) {
                        withContext(Dispatchers.Main) { if (durationMs == 0L) durationMs = dur }
                        val frames = mutableListOf<Bitmap>()
                        val frameCount = 12
                        for (i in 0 until frameCount) {
                            val tUs = (dur.toDouble() * 1000.0 * (i + 0.5) / frameCount).toLong()
                            val bmp = retriever.getFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                            if (bmp != null) {
                                frames.add(Bitmap.createScaledBitmap(bmp, 120, 120, true))
                            }
                        }
                        if (frames.isNotEmpty()) {
                            withContext(Dispatchers.Main) { filmFrames = frames }
                        }
                    }
                } finally {
                    retriever.release()
                }
            }
        }
        // Waveform peaks (cached)
        val cached = PeaksStore.load(context, fileUri)
        if (cached != null) {
            peaks = cached
        } else {
            val computed = withContext(Dispatchers.IO) {
                runCatching { ClipExporter.computePeaks(context, Uri.parse(fileUri)) }
                    .getOrDefault(emptyList())
            }
            if (computed.isNotEmpty()) {
                PeaksStore.save(context, fileUri, computed)
                peaks = computed
            }
        }
    }

    if (showMusicPicker) {
        val choices = remember {
            runCatching { loadAudioChoices(context) }.getOrDefault(emptyList())
        }
        AlertDialog(
            onDismissRequest = { showMusicPicker = false },
            title = { Text("Add music from Library") },
            text = {
                if (choices.isEmpty()) {
                    Text("No audio files in your Library yet. Download an audio/music file first.")
                } else {
                    LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
                        items(choices) { choice ->
                            TextButton(
                                onClick = {
                                    showMusicPicker = false
                                    scope.launch {
                                        runCatching {
                                            val copied = withContext(Dispatchers.IO) {
                                                val tmp = File(context.cacheDir, "editor_music_${System.currentTimeMillis()}.tmp")
                                                context.contentResolver.openInputStream(Uri.parse(choice.uri))?.use { input ->
                                                    tmp.outputStream().use { input.copyTo(it) }
                                                } ?: throw IllegalStateException("Could not open audio file")
                                                tmp
                                            }
                                            musicFile = copied
                                            musicName = choice.name
                                            musicOffsetMs = positionMs
                                            context.showToast("Music added at ${formatClock(positionMs)}")
                                        }.onFailure {
                                            context.showToast("Could not add that audio file")
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(choice.name, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showMusicPicker = false }) { Text("Cancel") }
            }
        )
    }

    if (exportingStatus != null) {
        AlertDialog(
            onDismissRequest = { },
            title = { Text("Exporting edited video…") },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator()
                    Spacer(Modifier.size(12.dp))
                    Text(exportingStatus!!)
                }
            },
            confirmButton = { }
        )
    }

    Column(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
            }
            Text(
                "Edit video",
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            TextButton(onClick = { startExport() }) { Text("Export") }
        }

        BoxWithConstraints(
            modifier = Modifier.fillMaxWidth().background(Color.Black),
            contentAlignment = Alignment.Center
        ) {
            val maxPreviewHeight = maxHeight * 0.38f
            val previewWidth = minOf(maxWidth, maxPreviewHeight * aspect)
            val previewHeight = previewWidth / aspect
            AndroidView(
                factory = { ctx ->
                    TextureView(ctx).apply {
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                holder.surfaceTexture = st
                                val mp = MediaPlayer()
                                holder.player = mp
                                mp.setSurface(Surface(st))
                                mp.setDataSource(ctx, Uri.parse(fileUri))
                                mp.setOnPreparedListener { player ->
                                    prepared = true
                                    durationMs = player.duration.toLong().coerceAtLeast(0L)
                                    player.start()
                                    isPlaying = true
                                }
                                mp.setOnCompletionListener {
                                    isPlaying = false
                                    positionMs = durationMs
                                }
                                mp.setOnErrorListener { _, _, _ ->
                                    Toast.makeText(ctx, "Cannot play this file", Toast.LENGTH_LONG).show()
                                    true
                                }
                                mp.prepareAsync()
                            }

                            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                        }
                    }
                },
                modifier = Modifier.width(previewWidth).height(previewHeight)
            )
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = {
                        val mp = holder.player ?: return@IconButton
                        runCatching {
                            if (mp.isPlaying) mp.pause() else mp.start()
                            isPlaying = mp.isPlaying
                        }
                    },
                    modifier = Modifier.size(52.dp)
                ) {
                    Icon(
                        if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = if (isPlaying) "Pause" else "Play",
                        modifier = Modifier.size(34.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
                Text(formatClock(positionMs))
                Text(" / ", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(formatClock(durationMs), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            Slider(
                value = if (durationMs > 0) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f,
                onValueChange = { fraction ->
                    val target = (fraction * durationMs).toLong()
                    positionMs = target
                    runCatching { holder.player?.seekTo(target.toInt()) }
                }
            )

            if (peaks.isNotEmpty()) {
                val activeColor = MaterialTheme.colorScheme.primary
                val idleColor = MaterialTheme.colorScheme.onSurfaceVariant
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp)
                        .pointerInput(durationMs) {
                            detectTapGestures { offset ->
                                if (durationMs > 0 && size.width > 0) {
                                    val target = ((offset.x / size.width).coerceIn(0f, 1f) * durationMs).toLong()
                                    positionMs = target
                                    runCatching { holder.player?.seekTo(target.toInt()) }
                                }
                            }
                        }
                ) {
                    val barWidth = size.width / peaks.size
                    peaks.forEachIndexed { index, peak ->
                        val frac = (index + 0.5f) / peaks.size
                        val inTrim = durationMs > 0 &&
                            frac * durationMs >= trimStartSec * 1000 &&
                            frac * durationMs <= effectiveEndSec * 1000
                        val barHeight = (peak * size.height).coerceAtLeast(2f)
                        drawRect(
                            color = if (inTrim) activeColor else idleColor.copy(alpha = 0.45f),
                            topLeft = Offset(index * barWidth, (size.height - barHeight) / 2),
                            size = Size(barWidth * 0.7f, barHeight)
                        )
                    }
                    segments.forEach { seg ->
                        if (durationMs > 0) {
                            listOf(seg.startSec, seg.endSec).forEach { sec ->
                                val x = (sec * 1000f / durationMs) * size.width
                                drawLine(
                                    color = activeColor,
                                    start = Offset(x, 0f),
                                    end = Offset(x, size.height),
                                    strokeWidth = 3f
                                )
                            }
                        }
                    }
                }
            }

            if (filmFrames.isNotEmpty()) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    filmFrames.forEachIndexed { index, bmp ->
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = "Frame ${index + 1}",
                            modifier = Modifier
                                .size(width = 84.dp, height = 56.dp)
                                .clickable {
                                    if (durationMs > 0) {
                                        val target = (durationMs * (index + 0.5) / filmFrames.size).toLong()
                                        positionMs = target
                                        runCatching { holder.player?.seekTo(target.toInt()) }
                                    }
                                }
                        )
                    }
                }
            }

            Text("Trim", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text("Start: ${formatClock((trimStartSec * 1000).toLong())}", style = MaterialTheme.typography.bodySmall)
            Slider(
                value = trimStartSec.coerceIn(0f, durationSec),
                onValueChange = { value ->
                    trimStartSec = minOf(value, (effectiveEndSec - 0.5f).coerceAtLeast(0f))
                    commitTrimToSegment()
                },
                valueRange = 0f..durationSec
            )
            Text("End: ${formatClock((effectiveEndSec * 1000).toLong())}", style = MaterialTheme.typography.bodySmall)
            Slider(
                value = effectiveEndSec,
                onValueChange = { value ->
                    trimEndSec = maxOf(value, trimStartSec + 0.5f)
                    commitTrimToSegment()
                },
                valueRange = 0f..durationSec
            )

            Text("Volume balance on export", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text("Original audio: ${(origGain * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
            Slider(value = origGain, onValueChange = { origGain = it }, valueRange = 0f..1f)
            Text("Your voice: ${(voiceGain * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
            Slider(
                value = voiceGain,
                onValueChange = { voiceGain = it },
                valueRange = 0f..1f,
                enabled = voiceTake != null
            )

            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = { rotationDegrees = (rotationDegrees + 90) % 360 }) {
                    Text("Rotate: $rotationDegrees°")
                }
                Spacer(Modifier.size(8.dp))
                TextButton(onClick = {
                    trimStartSec = 0f
                    trimEndSec = -1f
                }) { Text("Reset trim") }
            }

            Text("Clip speed", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf(0.5f, 1f, 1.5f, 2f).forEach { s ->
                    val selected = kotlin.math.abs(clipSpeed - s) < 0.001f
                    TextButton(
                        onClick = {
                            clipSpeed = s
                            segments = segments.mapIndexed { idx, seg ->
                                if (idx == selectedSegmentIndex) seg.copy(speed = s) else seg
                            }
                        },
                        enabled = voiceTake == null && musicFile == null
                    ) {
                        Text(
                            if (s == 1f) "1x" else "${s}x",
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            if (voiceTake != null || musicFile != null) {
                Text(
                    "Speed applies to exports without voice/music added.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Text("Clips (segments)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { splitAtPlayhead() }) { Text("Split at playhead") }
                OutlinedButton(onClick = {
                    if (segments.size <= 1) {
                        context.showToast("Only one clip — nothing to delete")
                    } else {
                        undoSegments = segments
                        val kept = segments.filterIndexed { idx, _ -> idx != selectedSegmentIndex }
                        val newIndex = minOf(selectedSegmentIndex, kept.lastIndex)
                        segments = kept
                        selectedSegmentIndex = newIndex
                        val seg = kept[newIndex]
                        trimStartSec = seg.startSec
                        trimEndSec = seg.endSec
                        clipSpeed = seg.speed
                    }
                }) { Text("Delete clip") }
                TextButton(
                    onClick = {
                        val prev = undoSegments ?: return@TextButton
                        segments = prev
                        undoSegments = null
                        selectedSegmentIndex = selectedSegmentIndex.coerceIn(0, prev.lastIndex)
                        val seg = prev[selectedSegmentIndex]
                        trimStartSec = seg.startSec
                        trimEndSec = seg.endSec
                        clipSpeed = seg.speed
                    },
                    enabled = undoSegments != null
                ) { Text("Undo") }
            }
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                segments.forEachIndexed { index, seg ->
                    val selected = index == selectedSegmentIndex
                    TextButton(onClick = { selectSegment(index) }) {
                        Text(
                            "#${index + 1} ${formatClock((seg.startSec * 1000).toLong())}–${formatClock((seg.endSec * 1000).toLong())} ${if (seg.speed == 1f) "" else "${seg.speed}x"}",
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            if (segments.size > 1 && (voiceTake != null || musicFile != null)) {
                Text(
                    "Voice/music exports use the selected clip range only — remove splits for a full-timeline voice-over.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Text("Voice-over (CapCut-style)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text(
                "Seek to where your line starts, press record, and speak along with the video. The take is placed at that exact spot on export.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (voiceTake != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${voiceTake!!.name} @ ${formatClock(voiceTake!!.startOffsetMs)}",
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    TextButton(onClick = { voiceTake = null }) { Text("Remove") }
                }
            }
            if (recording) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("● Recording your voice…", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.size(8.dp))
                    Button(onClick = { stopRecording() }) { Text("Stop") }
                }
            } else {
                Button(onClick = {
                    val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                    if (granted) startRecording() else recordPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }) { Text("Record voice-over") }
            }

            Text("Background music", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            if (musicFile != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${musicName ?: "Music"} @ ${formatClock(musicOffsetMs)}",
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    TextButton(onClick = {
                        musicFile = null
                        musicName = null
                    }) { Text("Remove") }
                }
            }
            OutlinedButton(onClick = { showMusicPicker = true }) { Text("Add music from Library") }

            Button(
                onClick = { startExport() },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Export edited video") }
            Spacer(Modifier.height(8.dp))
        }

        Button(
            onClick = { startExport() },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)
        ) { Text("Export edited video") }
    }
}

private fun loadAudioChoices(context: android.content.Context): List<LibraryFile> {
    val resolver = context.contentResolver
    val result = mutableListOf<LibraryFile>()
    val projection = arrayOf(
        android.provider.MediaStore.MediaColumns._ID,
        android.provider.MediaStore.MediaColumns.DISPLAY_NAME,
        android.provider.MediaStore.MediaColumns.SIZE,
        android.provider.MediaStore.MediaColumns.MIME_TYPE
    )
    for (folder in listOf("Music/SnapVault/", "Music/VidGrab/")) {
        runCatching {
            resolver.query(
                android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                "${android.provider.MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                arrayOf("$folder%"),
                null
            )
        }.getOrNull()?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.MediaColumns._ID)
            val nameCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.MediaColumns.DISPLAY_NAME)
            val sizeCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.MediaColumns.SIZE)
            val mimeCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.MediaColumns.MIME_TYPE)
            while (cursor.moveToNext()) {
                val uri = android.content.ContentUris.withAppendedId(
                    android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    cursor.getLong(idCol)
                )
                result.add(
                    LibraryFile(
                        uri = uri.toString(),
                        name = cursor.getString(nameCol) ?: "audio",
                        sizeBytes = cursor.getLong(sizeCol),
                        dateAddedMs = 0,
                        durationMs = 0,
                        mimeType = cursor.getString(mimeCol) ?: "audio/*",
                        isAudio = true,
                        relativePath = folder
                    )
                )
            }
        }
    }
    return result
}
