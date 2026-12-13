package com.vidgrab.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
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
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.vidgrab.app.data.Bookmark
import com.vidgrab.app.data.BookmarkStore
import com.vidgrab.app.data.DatabaseHelper
import com.vidgrab.app.data.PeaksStore
import com.vidgrab.app.data.SubtitleStore
import com.vidgrab.app.data.TakeMeta
import com.vidgrab.app.data.TakeStore
import com.vidgrab.app.data.VoicePreset
import com.vidgrab.app.data.VoicePresets
import com.vidgrab.app.download.ClipExporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.ln
import kotlin.math.roundToInt

data class SubtitleCue(val startMs: Long, val endMs: Long, val text: String)

private class PlayerHolder {
    var player: MediaPlayer? = null
    var takePlayer: MediaPlayer? = null
    var recorder: MediaRecorder? = null
    var recordingFile: File? = null
    var surfaceTexture: SurfaceTexture? = null
    var recordingStartOffsetMs: Long = 0L
}

fun formatClock(ms: Long): String {
    val totalSec = (ms / 1000).toInt()
    val m = totalSec / 60
    val s = totalSec % 60
    return if (m >= 60) "%d:%02d:%02d".format(m / 60, m % 60, s) else "%d:%02d".format(m, s)
}

fun parseSrt(content: String): List<SubtitleCue> {
    val result = mutableListOf<SubtitleCue>()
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
        if (text.isNotBlank()) result.add(SubtitleCue(start, end, text))
    }
    return result.sortedBy { it.startMs }
}

@Composable
fun PlayerScreen(uriString: String, title: String, sourceUrl: String? = null, onBack: () -> Unit) {
    val context = LocalContext.current
    val holder = remember { PlayerHolder() }

    var prepared by remember { mutableStateOf(false) }
    var isPlaying by remember { mutableStateOf(false) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var loopA by remember { mutableStateOf<Long?>(null) }
    var loopB by remember { mutableStateOf<Long?>(null) }
    var loopEnabled by remember { mutableStateOf(false) }
    var speed by remember { mutableFloatStateOf(1f) }
    var pitch by remember { mutableFloatStateOf(1f) }
    var bookmarks by remember { mutableStateOf(BookmarkStore.load(context, uriString)) }
    var cues by remember { mutableStateOf<List<SubtitleCue>>(emptyList()) }
    var takes by remember { mutableStateOf(TakeStore.load(context, uriString)) }
    var recording by remember { mutableStateOf(false) }
    var recordElapsedMs by remember { mutableLongStateOf(0L) }
    var playingTakePath by remember { mutableStateOf<String?>(null) }
    var peaks by remember { mutableStateOf<List<Float>>(emptyList()) }
    var audioOnly by remember { mutableStateOf(false) }
    var presets by remember { mutableStateOf(VoicePresets.load(context)) }
    var showPresetDialog by remember { mutableStateOf(false) }
    var presetNameText by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    BackHandler { onBack() }

    DisposableEffect(uriString) {
        onDispose {
            runCatching { holder.recorder?.stop() }
            runCatching { holder.recorder?.release() }
            holder.recorder = null
            runCatching { holder.takePlayer?.release() }
            holder.takePlayer = null
            runCatching { holder.player?.release() }
            holder.player = null
        }
    }

    fun applySpeedPitch() {
        runCatching {
            holder.player?.playbackParams = android.media.PlaybackParams().setSpeed(speed).setPitch(pitch)
        }
    }

    fun startRecording() {
        runCatching {
            val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION") MediaRecorder()
            }
            holder.recordingStartOffsetMs =
                runCatching { holder.player?.currentPosition?.toLong() ?: 0L }.getOrDefault(0L)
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
            recordElapsedMs = 0L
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
                file.absolutePath, "Take ${takes.size + 1}", System.currentTimeMillis(),
                startOffsetMs = holder.recordingStartOffsetMs
            )
            takes = TakeStore.add(context, uriString, meta)
            context.showToast("Take saved")
        }
    }

    val recordPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startRecording() else context.showToast("Microphone permission denied")
    }

    fun toggleTake(meta: TakeMeta) {
        if (playingTakePath == meta.path) {
            runCatching { holder.takePlayer?.pause() }
            playingTakePath = null
            return
        }
        runCatching { holder.player?.pause() }
        isPlaying = false
        runCatching {
            holder.takePlayer?.release()
            val mp = MediaPlayer()
            mp.setDataSource(meta.path)
            mp.setOnCompletionListener { playingTakePath = null }
            mp.prepare()
            mp.start()
            holder.takePlayer = mp
            playingTakePath = meta.path
        }.onFailure {
            context.showToast("Could not play that take")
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
                    val a = loopA
                    val b = loopB
                    if (loopEnabled && a != null && b != null && b > a && positionMs >= b) {
                        mp.seekTo(a.toInt())
                    }
                }
            }
            delay(250)
        }
    }

    LaunchedEffect(recording) {
        while (recording) {
            delay(250)
            recordElapsedMs += 250
        }
    }

    LaunchedEffect(uriString) {
        cues = withContext(Dispatchers.IO) {
            var path = SubtitleStore.pathForSource(context, sourceUrl)
            if (path == null) {
                val hist = runCatching { DatabaseHelper(context).getHistory() }.getOrNull()
                val foundSource = hist?.firstOrNull { it.fileUri == uriString }?.sourceUrl
                path = SubtitleStore.pathForSource(context, foundSource)
            }
            val file = path?.let { File(it) }
            if (file != null && file.exists()) {
                runCatching { parseSrt(file.readText()) }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
        }
    }

    LaunchedEffect(uriString) {
        val cached = PeaksStore.load(context, uriString)
        if (cached != null) {
            peaks = cached
        } else {
            val computed = withContext(Dispatchers.IO) {
                runCatching { ClipExporter.computePeaks(context, Uri.parse(uriString)) }
                    .getOrDefault(emptyList())
            }
            if (computed.isNotEmpty()) {
                PeaksStore.save(context, uriString, computed)
                peaks = computed
            }
        }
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
                title,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
        }

        Box(modifier = Modifier.fillMaxWidth().background(Color.Black)) {
            AndroidView(
                factory = { ctx ->
                    TextureView(ctx).apply {
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                holder.surfaceTexture = st
                                val mp = MediaPlayer()
                                holder.player = mp
                                mp.setSurface(Surface(st))
                                mp.setDataSource(ctx, Uri.parse(uriString))
                                mp.setOnPreparedListener { player ->
                                    prepared = true
                                    durationMs = player.duration.toLong().coerceAtLeast(0L)
                                    applySpeedPitch()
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
                modifier = if (audioOnly) Modifier.height(0.dp)
                else Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black)
            )
            if (!prepared) {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("Loading…", color = Color.White)
                }
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Transport row
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = {
                        val mp = holder.player ?: return@IconButton
                        runCatching {
                            if (mp.isPlaying) mp.pause() else mp.start()
                            isPlaying = mp.isPlaying
                        }
                    },
                    modifier = Modifier.size(56.dp)
                ) {
                    Icon(
                        if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = if (isPlaying) "Pause" else "Play",
                        modifier = Modifier.size(36.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
                Text(formatClock(positionMs), style = MaterialTheme.typography.bodyMedium)
                Text(" / ", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(formatClock(durationMs), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.weight(1f))
                if (loopEnabled && loopA != null && loopB != null) {
                    Text(
                        "Loop ${formatClock(loopA!!)}–${formatClock(loopB!!)}",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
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
                        .height(64.dp)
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
                    val a = loopA
                    val b = loopB
                    if (loopEnabled && a != null && b != null && durationMs > 0) {
                        val x1 = (a.toFloat() / durationMs.toFloat()) * size.width
                        val x2 = (b.toFloat() / durationMs.toFloat()) * size.width
                        drawRect(
                            color = Color.Red.copy(alpha = 0.18f),
                            topLeft = Offset(x1, 0f),
                            size = Size((x2 - x1).coerceAtLeast(0f), size.height)
                        )
                    }
                    peaks.forEachIndexed { index, peak ->
                        val barHeight = (peak * size.height).coerceAtLeast(2f)
                        val x = index * barWidth
                        val frac = (index + 0.5f) / peaks.size
                        val inLoop = loopEnabled && a != null && b != null && durationMs > 0 &&
                            frac >= a.toFloat() / durationMs.toFloat() &&
                            frac <= b.toFloat() / durationMs.toFloat()
                        drawRect(
                            color = if (inLoop) activeColor else idleColor,
                            topLeft = Offset(x, (size.height - barHeight) / 2),
                            size = Size(barWidth * 0.7f, barHeight)
                        )
                    }
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(
                    checked = audioOnly,
                    onCheckedChange = { on ->
                        audioOnly = on
                        runCatching {
                            if (on) {
                                holder.player?.setSurface(null)
                            } else {
                                holder.surfaceTexture?.let { holder.player?.setSurface(Surface(it)) }
                            }
                        }
                    }
                )
                Spacer(Modifier.size(8.dp))
                Text("Audio only (screen off, saves battery)")
            }

            // A-B loop controls
            Text("Practice loop (A-B)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = { loopA = positionMs }) {
                    Text(if (loopA != null) "A: ${formatClock(loopA!!)}" else "Set A")
                }
                OutlinedButton(onClick = { loopB = positionMs }) {
                    Text(if (loopB != null) "B: ${formatClock(loopB!!)}" else "Set B")
                }
                TextButton(onClick = { loopA = null; loopB = null; loopEnabled = false }) { Text("Clear") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(
                    checked = loopEnabled,
                    onCheckedChange = { loopEnabled = it },
                    enabled = loopA != null && loopB != null && loopB!! > loopA!!
                )
                Spacer(Modifier.size(8.dp))
                Text("Repeat A-B loop")
            }

            // Speed + pitch
            Text("Speed", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f).forEach { s ->
                    val selected = kotlin.math.abs(speed - s) < 0.001f
                    TextButton(onClick = {
                        speed = s
                        applySpeedPitch()
                    }) {
                        Text(
                            if (s == 1f) "1x" else "${s}x",
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            val semitones = (12 * ln(pitch.toDouble()) / ln(2.0)).roundToInt()
            Text(
                "Pitch: ${if (semitones > 0) "+" else ""}$semitones st",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Slider(
                value = pitch,
                onValueChange = { pitch = it; applySpeedPitch() },
                valueRange = 0.5f..2f,
                steps = 23
            )

            Text("Voice presets", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            if (presets.isNotEmpty()) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    presets.forEach { preset ->
                        Box {
                            TextButton(onClick = {
                                speed = preset.speed
                                pitch = preset.pitch
                                applySpeedPitch()
                            }) { Text(preset.name) }
                            IconButton(
                                onClick = { presets = VoicePresets.remove(context, preset.name) },
                                modifier = Modifier.align(Alignment.TopEnd).size(20.dp)
                            ) {
                                Icon(Icons.Filled.Close, contentDescription = "Delete preset", modifier = Modifier.size(12.dp))
                            }
                        }
                    }
                }
            }
            OutlinedButton(onClick = {
                presetNameText = ""
                showPresetDialog = true
            }) { Text("Save current speed/pitch as preset") }

            if (showPresetDialog) {
                AlertDialog(
                    onDismissRequest = { showPresetDialog = false },
                    title = { Text("Save voice preset") },
                    text = {
                        OutlinedTextField(
                            value = presetNameText,
                            onValueChange = { presetNameText = it },
                            label = { Text("Preset name") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    },
                    confirmButton = {
                        Button(
                            onClick = {
                                val name = presetNameText.trim()
                                if (name.isNotBlank()) {
                                    presets = VoicePresets.add(context, VoicePreset(name, speed, pitch))
                                }
                                showPresetDialog = false
                            },
                            enabled = presetNameText.isNotBlank()
                        ) { Text("Save") }
                    },
                    dismissButton = {
                        TextButton(onClick = { showPresetDialog = false }) { Text("Cancel") }
                    }
                )
            }

            // Bookmarks
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Bookmarks", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                IconButton(onClick = {
                    val label = formatClock(positionMs)
                    bookmarks = BookmarkStore.load(context, uriString).let { existing ->
                        val updated = (existing + Bookmark(positionMs, label)).sortedBy { it.positionMs }
                        BookmarkStore.save(context, uriString, updated)
                        updated
                    }
                }) {
                    Icon(Icons.Filled.BookmarkAdd, contentDescription = "Add bookmark at current position")
                }
            }
            if (bookmarks.isEmpty()) {
                Text("Tap the bookmark icon during a line to save it here.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                bookmarks.forEachIndexed { index, bookmark ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = {
                            positionMs = bookmark.positionMs
                            runCatching { holder.player?.seekTo(bookmark.positionMs.toInt()) }
                        }, modifier = Modifier.weight(1f)) {
                            Text("${formatClock(bookmark.positionMs)}  ${bookmark.label}", maxLines = 1)
                        }
                        IconButton(onClick = {
                            bookmarks = bookmarks.filterIndexed { i, _ -> i != index }
                            BookmarkStore.save(context, uriString, bookmarks)
                        }) {
                            Icon(Icons.Filled.Delete, contentDescription = "Delete bookmark", tint = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }

            // Subtitles
            if (cues.isNotEmpty()) {
                Text("Subtitles (tap a line to jump)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                LazyColumn(modifier = Modifier.fillMaxWidth().height(170.dp)) {
                    items(cues) { cue ->
                        val active = positionMs >= cue.startMs && positionMs < cue.endMs
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    if (active) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                                    RoundedCornerShape(8.dp)
                                )
                                .clickable {
                                    positionMs = cue.startMs
                                    runCatching { holder.player?.seekTo(cue.startMs.toInt()) }
                                }
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "${formatClock(cue.startMs)}  ${cue.text.replace("\n", " ")}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 2,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(onClick = {
                                    loopA = cue.startMs
                                    loopB = cue.endMs
                                    loopEnabled = true
                                    positionMs = cue.startMs
                                    runCatching { holder.player?.seekTo(cue.startMs.toInt()) }
                                }) { Text("Loop line") }
                            }
                        }
                    }
                }
            }

            // Record your take
            Text("Record your take", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text(
                "Play the video (looping helps), then record yourself. Takes are saved on this phone for A/B comparison.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (recording) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("● REC ${formatClock(recordElapsedMs)}", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.size(8.dp))
                    Button(onClick = { stopRecording() }) { Text("Stop & save take") }
                }
            } else {
                Button(onClick = {
                    val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                    if (granted) startRecording() else recordPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }) { Text("Start recording") }
            }
            takes.sortedByDescending { it.favorite }.forEach { take ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { toggleTake(take) }) {
                        Icon(
                            if (playingTakePath == take.path) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            contentDescription = "Play take"
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(take.name, fontWeight = FontWeight.SemiBold)
                        Text(
                            java.text.SimpleDateFormat("MMM d, HH:mm", java.util.Locale.US).format(java.util.Date(take.createdAt)),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text("vs original ↓", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    IconButton(onClick = {
                        val updated = takes.map {
                            if (it.path == take.path) it.copy(favorite = !it.favorite) else it
                        }
                        TakeStore.save(context, uriString, updated)
                        takes = updated
                    }) {
                        Icon(
                            if (take.favorite) Icons.Filled.Star else Icons.Filled.StarBorder,
                            contentDescription = "Favorite take",
                            tint = if (take.favorite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(onClick = {
                        scope.launch {
                            try {
                                ClipExporter.mixVoiceOver(
                                    context, Uri.parse(uriString), File(take.path),
                                    take.startOffsetMs, take.name
                                )
                                context.showToast("Voice-over WAV saved to Music/SnapVault")
                            } catch (e: Exception) {
                                context.showToast("Voice-over mix failed: ${e.message ?: "error"}")
                            }
                        }
                    }) { Text("Mix VO") }
                    TextButton(onClick = {
                        scope.launch {
                            try {
                                ClipExporter.extractAudio(context, Uri.fromFile(File(take.path)), take.name, wav = true)
                                context.showToast("WAV saved to Music/SnapVault")
                            } catch (e: Exception) {
                                context.showToast("WAV export failed: ${e.message ?: "error"}")
                            }
                        }
                    }) { Text("WAV") }
                    IconButton(onClick = {
                        takes = TakeStore.remove(context, uriString, take.path)
                        if (playingTakePath == take.path) {
                            runCatching { holder.takePlayer?.stop() }
                            playingTakePath = null
                        }
                    }) {
                        Icon(Icons.Filled.Delete, contentDescription = "Delete take", tint = MaterialTheme.colorScheme.error)
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}
