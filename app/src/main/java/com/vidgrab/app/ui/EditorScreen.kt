package com.vidgrab.app.ui

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.provider.MediaStore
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
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Redo
import androidx.compose.material.icons.filled.Undo
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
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
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.vidgrab.app.data.DatabaseHelper
import com.vidgrab.app.data.EditorPreset
import com.vidgrab.app.data.EditorPresets
import com.vidgrab.app.data.PeaksStore
import com.vidgrab.app.data.ScriptStore
import com.vidgrab.app.data.SubtitleStore
import com.vidgrab.app.data.TakeMeta
import com.vidgrab.app.data.TakeStore
import com.vidgrab.app.download.ClipExporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private data class EditorSegment(val startSec: Float, val endSec: Float, val speed: Float = 1f)

private enum class EditorTab { EDIT, AUDIO, VOICE, MUSIC, SPEED }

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
    var filmFrames by remember { mutableStateOf<List<Bitmap>>(emptyList()) }
    var trimStartSec by remember { mutableFloatStateOf(0f) }
    var trimEndSec by remember { mutableFloatStateOf(-1f) }
    var origGain by remember { mutableFloatStateOf(1f) }
    var voiceGain by remember { mutableFloatStateOf(1f) }
    var voiceTake by remember { mutableStateOf<TakeMeta?>(null) }
    var voiceDurationMs by remember { mutableLongStateOf(0L) }
    var musicFile by remember { mutableStateOf<File?>(null) }
    var musicName by remember { mutableStateOf<String?>(null) }
    var musicOffsetMs by remember { mutableLongStateOf(0L) }
    var musicDurationMs by remember { mutableLongStateOf(0L) }
    var subtitleFile by remember { mutableStateOf<File?>(null) }
    var embedSubtitles by remember { mutableStateOf(true) }
    var burnInText by remember { mutableStateOf(true) }
    var scriptText by remember { mutableStateOf(ScriptStore.load(context, fileUri)) }
    var scriptFontScale by remember { mutableFloatStateOf(ScriptStore.fontScale(context, fileUri)) }
    var followPlayback by remember { mutableStateOf(true) }
    var scriptDraft by remember { mutableStateOf("") }
    var showScriptDialog by remember { mutableStateOf(false) }
    val scriptScrollState = rememberScrollState()
    var filterPresetName by remember { mutableStateOf("None") }
    var adjBrightness by remember { mutableFloatStateOf(0f) }
    var adjContrast by remember { mutableFloatStateOf(1f) }
    var adjSaturation by remember { mutableFloatStateOf(1f) }
    var adjWarmth by remember { mutableFloatStateOf(0f) }
    var transitionsEnabled by remember { mutableStateOf(true) }
    var redoSegments by remember { mutableStateOf<List<EditorSegment>?>(null) }
    var allTakes by remember { mutableStateOf<List<TakeMeta>>(TakeStore.load(context, fileUri)) }
    var extraTakePaths by remember { mutableStateOf<Set<String>>(emptySet()) }
    var editorPresets by remember { mutableStateOf(EditorPresets.load(context)) }
    var showStyleDialog by remember { mutableStateOf(false) }
    var styleNameText by remember { mutableStateOf("") }
    var customText by remember { mutableStateOf("") }
    var showCustomText by remember { mutableStateOf(false) }
    var overlayPosName by remember { mutableStateOf("Bottom") }
    var overlayColorName by remember { mutableStateOf("White") }
    var overlayScale by remember { mutableFloatStateOf(1f) }
    var formatName by remember { mutableStateOf("Original") }
    var showMusicPicker by remember { mutableStateOf(false) }
    var recording by remember { mutableStateOf(false) }
    var exportingStatus by remember { mutableStateOf<String?>(null) }
    var rotationDegrees by remember { mutableIntStateOf(0) }
    var clipSpeed by remember { mutableFloatStateOf(1f) }
    var segments by remember { mutableStateOf(listOf(EditorSegment(0f, 0f, 1f))) }
    var selectedSegmentIndex by remember { mutableIntStateOf(0) }
    var undoSegments by remember { mutableStateOf<List<EditorSegment>?>(null) }
    var selectedTab by remember { mutableStateOf(EditorTab.EDIT) }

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

    fun applyUndo() {
        val prev = undoSegments ?: return
        redoSegments = segments
        segments = prev
        undoSegments = null
        selectedSegmentIndex = selectedSegmentIndex.coerceIn(0, prev.lastIndex)
        val seg = prev[selectedSegmentIndex]
        trimStartSec = seg.startSec
        trimEndSec = seg.endSec
        clipSpeed = seg.speed
    }

    fun applyRedo() {
        val next = redoSegments ?: return
        undoSegments = segments
        segments = next
        redoSegments = null
        selectedSegmentIndex = selectedSegmentIndex.coerceIn(0, next.lastIndex)
        val seg = next[selectedSegmentIndex]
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
        redoSegments = null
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
            allTakes = TakeStore.load(context, fileUri)
            context.showToast("Voice take added at ${formatClock(meta.startOffsetMs)}")
        }
    }

    val recordPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startRecording() else context.showToast("Microphone permission denied")
    }

    fun saveFreezeFrame() {
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(context, Uri.parse(fileUri))
                        val bmp = retriever.getFrameAtTime(
                            positionMs * 1000,
                            MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                        ) ?: throw IllegalStateException("Could not capture frame")
                        val values = ContentValues().apply {
                            put(
                                MediaStore.Images.Media.DISPLAY_NAME,
                                "${title.substringBeforeLast('.')} frame ${formatClock(positionMs).replace(":", "-")}.jpg"
                            )
                            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                            put(
                                MediaStore.Images.Media.RELATIVE_PATH,
                                "${android.os.Environment.DIRECTORY_PICTURES}/SnapVault"
                            )
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                put(MediaStore.Images.Media.IS_PENDING, 1)
                            }
                        }
                        val imageUri = context.contentResolver.insert(
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
                        ) ?: throw IllegalStateException("Could not create image file")
                        try {
                            context.contentResolver.openOutputStream(imageUri)?.use { out ->
                                bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, out)
                            } ?: throw IllegalStateException("Could not write image")
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                val done = ContentValues().apply {
                                    put(MediaStore.Images.Media.IS_PENDING, 0)
                                }
                                runCatching { context.contentResolver.update(imageUri, done, null, null) }
                            }
                        } catch (e: Exception) {
                            runCatching { context.contentResolver.delete(imageUri, null, null) }
                            throw e
                        }
                    } finally {
                        retriever.release()
                    }
                }
                context.showToast("Frame saved to Pictures/SnapVault")
            } catch (e: Exception) {
                context.showToast("Frame save failed: ${e.message ?: "error"}")
            }
        }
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
        if (useSegments && ((subtitleFile != null && burnInText) || filterPresetName != "None" || (showCustomText && customText.isNotBlank()) || formatName != "Original")) {
            context.showToast("Text/filters apply to single-clip exports — remove splits to use them")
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
                        rotationDegrees = rotationDegrees,
                        fadeTransitions = transitionsEnabled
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
                        extraVoices = allTakes
                            .filter { it.path in extraTakePaths }
                            .map { File(it.path) to it.startOffsetMs },
                        musicFile = musicFile,
                        musicOffsetMs = musicOffsetMs,
                        originalGain = origGain,
                        voiceGain = voiceGain,
                        rotationDegrees = rotationDegrees,
                        speed = if (voiceTake == null && musicFile == null) clipSpeed else 1f,
                        subtitleFile = if (embedSubtitles) subtitleFile else null,
                        burnIn = burnInText && subtitleFile != null,
                        filterPreset = if (filterPresetName == "Custom") {
                            com.vidgrab.app.download.FilterPreset("Custom", adjBrightness, adjContrast, adjSaturation, adjWarmth)
                        } else {
                            com.vidgrab.app.download.FilterPreset.LIST.first { it.name == filterPresetName }
                        },
                        overlayText = if (showCustomText) customText.trim().takeIf { it.isNotBlank() } else null,
                        overlayPosition = when (overlayPosName) {
                            "Top" -> 0.18f
                            "Center" -> 0.5f
                            else -> 0.82f
                        },
                        overlayColor = when (overlayColorName) {
                            "Yellow" -> android.graphics.Color.YELLOW
                            "Cyan" -> android.graphics.Color.CYAN
                            "Pink" -> android.graphics.Color.MAGENTA
                            else -> android.graphics.Color.WHITE
                        },
                        overlayScale = overlayScale,
                        targetAspect = when (formatName) {
                            "9:16" -> 9f / 16f
                            "1:1" -> 1f
                            "16:9" -> 16f / 9f
                            else -> 0f
                        }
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

    LaunchedEffect(durationMs) {
        if (durationMs > 0 && segments.size == 1 && segments[0].endSec == 0f) {
            val seg = segments[0].copy(endSec = durationMs / 1000f)
            segments = listOf(seg)
            trimEndSec = seg.endSec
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
        subtitleFile = withContext(Dispatchers.IO) {
            var path = SubtitleStore.pathForSource(context, null as String?)
            if (path == null) {
                val hist = runCatching { DatabaseHelper(context).getHistory() }.getOrNull()
                val foundSource = hist?.firstOrNull { it.fileUri == fileUri }?.sourceUrl
                path = SubtitleStore.pathForSource(context, foundSource)
            }
            path?.let { File(it).takeIf { f -> f.exists() } }
        }
    }

    LaunchedEffect(positionMs, isPlaying) {
        if (followPlayback && isPlaying && scriptText.isNotBlank() && durationMs > 0) {
            val max = scriptScrollState.maxValue
            if (max > 0) {
                scriptScrollState.scrollTo(((positionMs.toFloat() / durationMs.toFloat()) * max).toInt())
            }
        }
    }

    LaunchedEffect(fileUri) {
        voiceTake = TakeStore.load(context, fileUri).maxByOrNull { it.createdAt }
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

    LaunchedEffect(voiceTake?.path) {
        val take = voiceTake ?: return@LaunchedEffect
        voiceDurationMs = withContext(Dispatchers.IO) {
            runCatching {
                val r = MediaMetadataRetriever()
                try {
                    r.setDataSource(take.path)
                    r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                } finally {
                    r.release()
                }
            }.getOrDefault(0L)
        }
    }

    LaunchedEffect(musicFile?.absolutePath) {
        val f = musicFile ?: return@LaunchedEffect
        musicDurationMs = withContext(Dispatchers.IO) {
            runCatching {
                val r = MediaMetadataRetriever()
                try {
                    r.setDataSource(f.absolutePath)
                    r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                } finally {
                    r.release()
                }
            }.getOrDefault(0L)
        }
    }

    if (showScriptDialog) {
        AlertDialog(
            onDismissRequest = { showScriptDialog = false },
            title = { Text("Teleprompter script") },
            text = {
                OutlinedTextField(
                    value = scriptDraft,
                    onValueChange = { scriptDraft = it },
                    label = { Text("Paste your lines here") },
                    minLines = 6,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(onClick = {
                    scriptText = scriptDraft.trim()
                    ScriptStore.save(context, fileUri, scriptText)
                    showScriptDialog = false
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { showScriptDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showStyleDialog) {
        AlertDialog(
            onDismissRequest = { showStyleDialog = false },
            title = { Text("Save style") },
            text = {
                OutlinedTextField(
                    value = styleNameText,
                    onValueChange = { styleNameText = it },
                    label = { Text("Style name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val name = styleNameText.trim()
                        if (name.isNotBlank()) {
                            editorPresets = EditorPresets.add(
                                context,
                                EditorPreset(
                                    name = name,
                                    brightness = adjBrightness,
                                    contrast = adjContrast,
                                    saturation = adjSaturation,
                                    warmth = adjWarmth,
                                    origGain = origGain,
                                    voiceGain = voiceGain,
                                    rotation = rotationDegrees,
                                    speed = clipSpeed,
                                    transitions = transitionsEnabled
                                )
                            )
                        }
                        showStyleDialog = false
                    },
                    enabled = styleNameText.isNotBlank()
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { showStyleDialog = false }) { Text("Cancel") }
            }
        )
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
        // Top bar: back, title, Export (CapCut style)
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
            IconButton(
                onClick = { applyUndo() },
                enabled = undoSegments != null
            ) {
                Icon(Icons.Filled.Undo, contentDescription = "Undo")
            }
            IconButton(
                onClick = { applyRedo() },
                enabled = redoSegments != null
            ) {
                Icon(Icons.Filled.Redo, contentDescription = "Redo")
            }
            TextButton(onClick = { startExport() }) { Text("Export", fontWeight = FontWeight.Bold) }
        }

        // Preview (capped height so the timeline + tools always fit)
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
                                // Release any previous player (surface recreated on rotation).
                                runCatching { holder.player?.release() }
                                holder.player = null
                                val mp = MediaPlayer()
                                holder.player = mp
                                try {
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
                                } catch (e: Exception) {
                                    runCatching { mp.release() }
                                    holder.player = null
                                    Toast.makeText(ctx, "Cannot play this file", Toast.LENGTH_LONG).show()
                                }
                            }

                            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                runCatching { holder.player?.release() }
                                holder.player = null
                                return true
                            }
                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                        }
                    }
                },
                modifier = Modifier.width(previewWidth).height(previewHeight)
            )
            if (!isPlaying) {
                IconButton(
                    onClick = {
                        val mp = holder.player ?: return@IconButton
                        runCatching {
                            if (mp.isPlaying) mp.pause() else mp.start()
                            isPlaying = mp.isPlaying
                        }
                    },
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(64.dp)
                        .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(32.dp))
                ) {
                    Icon(Icons.Filled.PlayArrow, contentDescription = "Play", tint = Color.White, modifier = Modifier.size(36.dp))
                }
            }
        }

        // Timeline panel: filmstrip with trim handles, waveform, voice/music tracks
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(formatClock((trimStartSec * 1000).toLong()), style = MaterialTheme.typography.labelSmall)
                Text(formatClock(positionMs), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                Text(formatClock(durationMs), style = MaterialTheme.typography.labelSmall)
            }

            // Filmstrip track with draggable trim handles
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(
                    modifier = Modifier.width(52.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(Icons.Filled.Movie, contentDescription = "Video track", modifier = Modifier.size(18.dp))
                    Text("Video", style = MaterialTheme.typography.labelSmall, maxLines = 1)
                }
            BoxWithConstraints(modifier = Modifier.weight(1f).height(52.dp)) {
                if (filmFrames.isNotEmpty()) {
                    Row(modifier = Modifier.fillMaxSize()) {
                        filmFrames.forEachIndexed { index, bmp ->
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = "Frame ${index + 1}",
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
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
                } else {
                    Box(
                        modifier = Modifier.fillMaxSize().background(Color.Gray.copy(alpha = 0.3f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("Loading frames…", style = MaterialTheme.typography.labelSmall)
                    }
                }
                if (durationMs > 0) {
                    val startX = maxWidth * (trimStartSec / durationSec)
                    val endX = maxWidth * (effectiveEndSec / durationSec)
                    Box(
                        Modifier
                            .offset(x = startX)
                            .width((endX - startX).coerceAtLeast(0.dp))
                            .fillMaxHeight()
                            .border(2.dp, Color.White, RoundedCornerShape(6.dp))
                    )
                    val filmPlayheadX = maxWidth * (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                    Box(
                        Modifier
                            .offset(x = filmPlayheadX)
                            .width(2.dp)
                            .fillMaxHeight()
                            .background(Color.Red)
                    )
                    Box(
                        Modifier.width(startX.coerceAtLeast(0.dp)).fillMaxHeight()
                            .background(Color.Black.copy(alpha = 0.45f))
                    )
                    Box(
                        Modifier.offset(x = endX).width((maxWidth - endX).coerceAtLeast(0.dp)).fillMaxHeight()
                            .background(Color.Black.copy(alpha = 0.45f))
                    )
                    // Left trim handle
                    Box(
                        Modifier
                            .offset(x = (startX - 7.dp).coerceAtLeast(0.dp))
                            .width(14.dp)
                            .fillMaxHeight()
                            .background(Color.White, RoundedCornerShape(4.dp))
                            .pointerInput(durationSec) {
                                detectHorizontalDragGestures { change, dragAmount ->
                                    change.consume()
                                    if (durationSec > 0 && size.width > 0) {
                                        val deltaSec = dragAmount / size.width * durationSec
                                        // Read live state: effectiveEndSec is a composition-time
                                        // value and would be stale mid-gesture.
                                        val currentEnd = if (trimEndSec < 0f) durationSec else trimEndSec
                                        trimStartSec = (trimStartSec + deltaSec)
                                            .coerceIn(0f, (currentEnd - 0.5f).coerceAtLeast(0f))
                                        commitTrimToSegment()
                                    }
                                }
                            }
                    )
                    // Right trim handle
                    Box(
                        Modifier
                            .offset(x = (endX - 7.dp).coerceAtLeast(0.dp))
                            .width(14.dp)
                            .fillMaxHeight()
                            .background(Color.White, RoundedCornerShape(4.dp))
                            .pointerInput(durationSec) {
                                detectHorizontalDragGestures { change, dragAmount ->
                                    change.consume()
                                    if (durationSec > 0 && size.width > 0) {
                                        val deltaSec = dragAmount / size.width * durationSec
                                        // Accumulate from live state, not the stale composition value.
                                        val currentEnd = if (trimEndSec < 0f) durationSec else trimEndSec
                                        trimEndSec = (currentEnd + deltaSec)
                                            .coerceIn(trimStartSec + 0.5f, durationSec)
                                        commitTrimToSegment()
                                    }
                                }
                            }
                    )
                }
            }

            }

            // Waveform track with playhead + segment boundaries
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(
                    modifier = Modifier.width(52.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(Icons.Filled.VolumeUp, contentDescription = "Audio track", modifier = Modifier.size(18.dp))
                    Text("Audio", style = MaterialTheme.typography.labelSmall, maxLines = 1)
                }
                Box(Modifier.weight(1f)) {
            if (peaks.isNotEmpty()) {
                val activeColor = MaterialTheme.colorScheme.primary
                val idleColor = MaterialTheme.colorScheme.onSurfaceVariant
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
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
                    if (durationMs > 0) {
                        segments.forEach { seg ->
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
                        for (tick in 0..10) {
                            val tickX = size.width * tick / 10f
                            drawLine(
                                color = Color.White.copy(alpha = 0.35f),
                                start = Offset(tickX, 0f),
                                end = Offset(tickX, size.height * 0.25f),
                                strokeWidth = 1.5f
                            )
                        }
                        val playheadX = (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) * size.width
                        drawLine(
                            color = Color.Red,
                            start = Offset(playheadX, 0f),
                            end = Offset(playheadX, size.height),
                            strokeWidth = 4f
                        )
                    }
                }
            }
                }
            }

            // Voice track bar (drag to reposition)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(
                    modifier = Modifier.width(52.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(Icons.Filled.Mic, contentDescription = "Voice track", modifier = Modifier.size(18.dp))
                    Text("Voice", style = MaterialTheme.typography.labelSmall, maxLines = 1)
                }
                Box(Modifier.weight(1f)) {
            voiceTake?.let { take ->
                if (durationMs > 0 && voiceDurationMs > 0) {
                    BoxWithConstraints(
                        modifier = Modifier.fillMaxWidth().height(20.dp)
                            .pointerInput(durationMs, take.path) {
                                detectHorizontalDragGestures { change, dragAmount ->
                                    change.consume()
                                    if (durationMs > 0 && size.width > 0) {
                                        val deltaMs = (dragAmount / size.width * durationMs).toLong()
                                        voiceTake = voiceTake?.let { current ->
                                            current.copy(
                                                startOffsetMs = (current.startOffsetMs + deltaMs)
                                                    .coerceIn(0L, durationMs)
                                            )
                                        }
                                    }
                                }
                            }
                    ) {
                        val startFrac = (take.startOffsetMs.coerceAtLeast(0) / durationMs.toFloat()).coerceIn(0f, 1f)
                        val endFrac = (((take.startOffsetMs + voiceDurationMs).toFloat() / durationMs)).coerceIn(startFrac, 1f)
                        Box(
                            Modifier
                                .offset(x = maxWidth * startFrac)
                                .width(maxWidth * (endFrac - startFrac))
                                .height(20.dp)
                                .background(Color(0xFFE50914), RoundedCornerShape(4.dp))
                                .padding(start = 6.dp),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            Text(take.name, color = Color.White, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                        }
                    }
                }
            }
                }
            }

            // Music track bar (drag to reposition)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(
                    modifier = Modifier.width(52.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(Icons.Filled.MusicNote, contentDescription = "Music track", modifier = Modifier.size(18.dp))
                    Text("Music", style = MaterialTheme.typography.labelSmall, maxLines = 1)
                }
                Box(Modifier.weight(1f)) {
            musicFile?.let {
                if (durationMs > 0 && musicDurationMs > 0) {
                    BoxWithConstraints(
                        modifier = Modifier.fillMaxWidth().height(20.dp)
                            .pointerInput(durationMs, musicFile?.absolutePath) {
                                detectHorizontalDragGestures { change, dragAmount ->
                                    change.consume()
                                    if (durationMs > 0 && size.width > 0) {
                                        val deltaMs = (dragAmount / size.width * durationMs).toLong()
                                        musicOffsetMs = (musicOffsetMs + deltaMs).coerceIn(0L, durationMs)
                                    }
                                }
                            }
                    ) {
                        val startFrac = (musicOffsetMs.coerceAtLeast(0) / durationMs.toFloat()).coerceIn(0f, 1f)
                        val endFrac = (((musicOffsetMs + musicDurationMs).toFloat() / durationMs)).coerceIn(startFrac, 1f)
                        Box(
                            Modifier
                                .offset(x = maxWidth * startFrac)
                                .width(maxWidth * (endFrac - startFrac))
                                .height(20.dp)
                                .background(Color(0xFF2E7D32), RoundedCornerShape(4.dp))
                                .padding(start = 6.dp),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            Text(musicName ?: "Music", color = Color.White, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                        }
                    }
                }
            }
                }
            }
        }

        // Transport
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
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
            Slider(
                value = if (durationMs > 0) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f,
                onValueChange = { fraction ->
                    val target = (fraction * durationMs).toLong()
                    positionMs = target
                    runCatching { holder.player?.seekTo(target.toInt()) }
                },
                modifier = Modifier.weight(1f)
            )
        }

        // Tool panels (CapCut-style bottom tabs)
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            when (selectedTab) {
                EditorTab.EDIT -> {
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
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(onClick = { rotationDegrees = (rotationDegrees + 90) % 360 }) {
                            Text("Rotate: $rotationDegrees°")
                        }
                        Spacer(Modifier.size(8.dp))
                        TextButton(onClick = {
                            trimStartSec = 0f
                            trimEndSec = -1f
                            commitTrimToSegment()
                        }) { Text("Reset trim") }
                    }
                    OutlinedButton(onClick = { saveFreezeFrame() }) { Text("Save current frame as image") }
                    if (subtitleFile != null) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(checked = burnInText, onCheckedChange = { burnInText = it })
                            Spacer(Modifier.size(8.dp))
                            Text("Burn subtitles into video")
                        }
                    }
                    Text("Filter", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        (com.vidgrab.app.download.FilterPreset.LIST + com.vidgrab.app.download.FilterPreset("Custom")).forEach { preset ->
                            val selected = filterPresetName == preset.name
                            TextButton(onClick = {
                                filterPresetName = preset.name
                                adjBrightness = preset.brightness
                                adjContrast = preset.contrast
                                adjSaturation = preset.saturation
                                adjWarmth = preset.warmth
                            }) {
                                Text(
                                    preset.name,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    if (filterPresetName == "Custom") {
                        Text("Brightness: ${(adjBrightness * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
                        Slider(value = adjBrightness, onValueChange = { adjBrightness = it }, valueRange = -0.3f..0.3f)
                        Text("Contrast: ${(adjContrast * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
                        Slider(value = adjContrast, onValueChange = { adjContrast = it }, valueRange = 0.5f..1.8f)
                        Text("Saturation: ${(adjSaturation * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
                        Slider(value = adjSaturation, onValueChange = { adjSaturation = it }, valueRange = 0f..2f)
                        Text("Warmth: ${if (adjWarmth > 0) "+" else ""}${(adjWarmth * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
                        Slider(value = adjWarmth, onValueChange = { adjWarmth = it }, valueRange = -1f..1f)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(checked = transitionsEnabled, onCheckedChange = { transitionsEnabled = it })
                        Spacer(Modifier.size(8.dp))
                        Text("Fade transitions between clips")
                    }
                    if (subtitleFile != null) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(checked = embedSubtitles, onCheckedChange = { embedSubtitles = it })
                            Spacer(Modifier.size(8.dp))
                            Text("Embed subtitles (soft track)")
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = showCustomText, onCheckedChange = { showCustomText = it })
                Spacer(Modifier.size(8.dp))
                Text("Custom text overlay")
            }
            if (showCustomText) {
                OutlinedTextField(
                    value = customText,
                    onValueChange = { customText = it },
                    label = { Text("Text to burn into video") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf("Bottom", "Center", "Top").forEach { pos ->
                        val selected = overlayPosName == pos
                        TextButton(onClick = { overlayPosName = pos }) {
                            Text(
                                pos,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf("White", "Yellow", "Cyan", "Pink").forEach { colorName ->
                        val selected = overlayColorName == colorName
                        TextButton(onClick = { overlayColorName = colorName }) {
                            Text(
                                colorName,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
                Text("Text size: ${(overlayScale * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
                Slider(value = overlayScale, onValueChange = { overlayScale = it }, valueRange = 0.7f..1.6f)
            }
            Text("Format", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf("Original", "9:16", "1:1", "16:9").forEach { fmt ->
                    val selected = formatName == fmt
                    TextButton(
                        onClick = { formatName = fmt },
                        enabled = rotationDegrees == 0
                    ) {
                        Text(
                            fmt,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            if (rotationDegrees != 0) {
                Text(
                    "Format crop needs rotation 0°.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Text("My styles", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            if (editorPresets.isNotEmpty()) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    editorPresets.forEach { preset ->
                        Box {
                            TextButton(onClick = {
                                adjBrightness = preset.brightness
                                adjContrast = preset.contrast
                                adjSaturation = preset.saturation
                                adjWarmth = preset.warmth
                                filterPresetName = "Custom"
                                origGain = preset.origGain
                                voiceGain = preset.voiceGain
                                rotationDegrees = preset.rotation
                                clipSpeed = preset.speed
                                transitionsEnabled = preset.transitions
                                segments = segments.mapIndexed { idx, seg ->
                                    if (idx == selectedSegmentIndex) seg.copy(speed = preset.speed) else seg
                                }
                            }) { Text(preset.name) }
                            IconButton(
                                onClick = { editorPresets = EditorPresets.remove(context, preset.name) },
                                modifier = Modifier.align(Alignment.TopEnd).size(20.dp)
                            ) {
                                Icon(Icons.Filled.Close, contentDescription = "Delete style", modifier = Modifier.size(12.dp))
                            }
                        }
                    }
                }
            }
            OutlinedButton(onClick = {
                styleNameText = ""
                showStyleDialog = true
            }) { Text("Save current style") }

            Text("Clips (segments)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { splitAtPlayhead() }) { Text("Split at playhead") }
                        OutlinedButton(onClick = {
                            if (segments.size <= 1) {
                                context.showToast("Only one clip — nothing to delete")
                            } else {
                                undoSegments = segments
                                redoSegments = null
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
                            onClick = { applyUndo() },
                            enabled = undoSegments != null
                        ) { Text("Undo") }
                        TextButton(
                            onClick = { applyRedo() },
                            enabled = redoSegments != null
                        ) { Text("Redo") }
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
                }
                EditorTab.AUDIO -> {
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
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { origGain = 0f }) { Text("Mute original") }
                        OutlinedButton(onClick = {
                            origGain = 1f
                            voiceGain = 1f
                        }) { Text("Reset volumes") }
                    }
                    OutlinedButton(
                        onClick = {
                            exportingStatus = "Removing voice…"
                            scope.launch {
                                try {
                                    ClipExporter.removeVoice(
                                        context, Uri.parse(fileUri),
                                        title.substringBeforeLast('.'),
                                        (trimStartSec * 1000).toLong().coerceAtLeast(0),
                                        if (trimEndSec < 0f) Long.MAX_VALUE else (trimEndSec * 1000).toLong()
                                    )
                                    exportingStatus = null
                                    context.showToast("Voice-removed WAV saved to Music/SnapVault")
                                } catch (e: Exception) {
                                    exportingStatus = null
                                    context.showToast("Voice remover failed: ${e.message ?: "error"}")
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Remove voice (basic) from this clip") }
                    Text(
                        "Basic center-channel removal — works best on songs; dialogue-heavy tracks are reduced, not perfectly cleaned.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                EditorTab.VOICE -> {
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

                    val extraTakes = allTakes.filter { it.path != voiceTake?.path }
                    if (extraTakes.isNotEmpty()) {
                        Text("Also mix other takes:", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        extraTakes.forEach { take ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(
                                    checked = take.path in extraTakePaths,
                                    onCheckedChange = { checked ->
                                        extraTakePaths = if (checked) extraTakePaths + take.path else extraTakePaths - take.path
                                    }
                                )
                                Text(
                                    "${take.name} @ ${formatClock(take.startOffsetMs)}",
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }

                    Text("Teleprompter", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    if (scriptText.isBlank()) {
                        OutlinedButton(onClick = {
                            scriptDraft = ""
                            showScriptDialog = true
                        }) { Text("Add teleprompter script") }
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(180.dp)
                                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp))
                                .padding(12.dp)
                        ) {
                            Column(modifier = Modifier.verticalScroll(scriptScrollState)) {
                                Text(scriptText, fontSize = (20 * scriptFontScale).sp, lineHeight = (28 * scriptFontScale).sp)
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(checked = followPlayback, onCheckedChange = { followPlayback = it })
                            Spacer(Modifier.size(8.dp))
                            Text("Follow playback")
                        }
                        Text("Text size: ${(scriptFontScale * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
                        Slider(
                            value = scriptFontScale,
                            onValueChange = { value ->
                                scriptFontScale = value
                                ScriptStore.saveFontScale(context, fileUri, value)
                            },
                            valueRange = 0.8f..1.8f
                        )
                        Row {
                            TextButton(onClick = {
                                scriptDraft = scriptText
                                showScriptDialog = true
                            }) { Text("Edit script") }
                            TextButton(onClick = {
                                scriptText = ""
                                ScriptStore.clear(context, fileUri)
                            }) { Text("Clear script") }
                        }
                        Text(
                            "Scrolls along with playback. Paste your lines, press play, and read along.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                EditorTab.MUSIC -> {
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
                    Text(
                        "Music starts at the playhead position when you pick it and plays under your voice (70% by default in the export mix).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                EditorTab.SPEED -> {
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
                    Text(
                        if (voiceTake != null || musicFile != null) {
                            "Speed applies to exports without voice/music added (pitch shifts with speed)."
                        } else {
                            "Speed applies to the selected clip. Audio pitch shifts with speed."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
        }

        // Bottom tool bar (CapCut-style categories)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
                .padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            val tabs = listOf(
                EditorTab.EDIT to Icons.Filled.ContentCut,
                EditorTab.AUDIO to Icons.Filled.VolumeUp,
                EditorTab.VOICE to Icons.Filled.Mic,
                EditorTab.MUSIC to Icons.Filled.MusicNote,
                EditorTab.SPEED to Icons.Filled.Speed
            )
            tabs.forEach { (tab, icon) ->
                val selected = selectedTab == tab
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .clickable { selectedTab = tab }
                        .padding(horizontal = 10.dp, vertical = 2.dp)
                ) {
                    Icon(
                        icon,
                        contentDescription = tab.name,
                        tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(24.dp)
                    )
                    Text(
                        tab.name.lowercase().replaceFirstChar { it.uppercase() },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
                    )
                }
            }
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
