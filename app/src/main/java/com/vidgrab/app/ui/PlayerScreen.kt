package com.vidgrab.app.ui

import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.widget.MediaController
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
import java.io.File

/** Shared holder used by the editor screen for its player/recorder instances. */
class PlayerHolder {
    var player: MediaPlayer? = null
    var takePlayer: MediaPlayer? = null
    var recorder: MediaRecorder? = null
    var recordingFile: File? = null
    var surfaceTexture: SurfaceTexture? = null
    var recordingStartOffsetMs: Long = 0L
}

private class VideoViewHolder {
    var view: VideoView? = null
}

fun formatClock(ms: Long): String {
    val totalSec = (ms / 1000).toInt()
    val m = totalSec / 60
    val s = totalSec % 60
    return if (m >= 60) "%d:%02d:%02d".format(m / 60, m % 60, s) else "%d:%02d".format(m, s)
}

/**
 * Simple first-version video player: tap a video in Library/History and it
 * plays here with the standard Android media controls. (Practice features
 * live in the editor instead — Library ⋮ menu → Edit video.)
 */
@Composable
fun PlayerScreen(uriString: String, title: String, sourceUrl: String? = null, onBack: () -> Unit) {
    val videoHolder = remember { VideoViewHolder() }

    BackHandler { onBack() }

    DisposableEffect(uriString) {
        onDispose {
            runCatching { videoHolder.view?.stopPlayback() }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        AndroidView(
            factory = { ctx ->
                VideoView(ctx).apply {
                    videoHolder.view = this
                    setVideoURI(Uri.parse(uriString))
                    val controller = MediaController(ctx)
                    controller.setAnchorView(this)
                    setMediaController(controller)
                    setOnPreparedListener { start() }
                    setOnErrorListener { _, _, _ ->
                        Toast.makeText(ctx, "Cannot play this file", Toast.LENGTH_LONG).show()
                        true
                    }
                    requestFocus()
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .background(Color.Black.copy(alpha = 0.45f))
                .padding(horizontal = 4.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.Start,
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = Color.White
                )
            }
            Text(
                title,
                color = Color.White,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

/** Simple in-app audio player (first-version style): artwork placeholder, seek bar, ±10s skips. */
@Composable
fun AudioPlayerScreen(uriString: String, title: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val holder = remember { PlayerHolder() }

    var prepared by remember { mutableStateOf(false) }
    var isPlaying by remember { mutableStateOf(false) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }

    BackHandler { onBack() }

    DisposableEffect(uriString) {
        onDispose {
            runCatching { holder.player?.release() }
            holder.player = null
        }
    }

    LaunchedEffect(uriString) {
        val mp = MediaPlayer()
        holder.player = mp
        try {
            mp.setDataSource(context, Uri.parse(uriString))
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
                Toast.makeText(context, "Cannot play this audio file", Toast.LENGTH_LONG).show()
                true
            }
            mp.prepareAsync()
        } catch (e: Exception) {
            runCatching { mp.release() }
            holder.player = null
            Toast.makeText(context, "Cannot play this audio file", Toast.LENGTH_LONG).show()
        }
    }

    LaunchedEffect(isPlaying) {
        while (isPlaying) {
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

    fun seekBy(deltaMs: Long) {
        val mp = holder.player ?: return
        runCatching {
            val dur = if (durationMs > 0) durationMs else mp.duration.toLong().coerceAtLeast(0L)
            val target = (mp.currentPosition.toLong() + deltaMs).coerceIn(0L, dur)
            mp.seekTo(target.toInt())
            positionMs = target
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(
                        MaterialTheme.colorScheme.primaryContainer,
                        MaterialTheme.colorScheme.surface
                    )
                )
            )
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
                Text(
                    title,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            }

            Column(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(180.dp)
                        .background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Filled.MusicNote,
                        contentDescription = "Audio",
                        modifier = Modifier.size(84.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
                Spacer(Modifier.height(20.dp))
                Text(
                    title,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 24.dp)
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "SnapVault Audio Player",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp)) {
                Slider(
                    value = if (durationMs > 0) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f,
                    onValueChange = { fraction ->
                        val target = (fraction * durationMs).toLong()
                        positionMs = target
                        runCatching { holder.player?.seekTo(target.toInt()) }
                    }
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(formatClock(positionMs), style = MaterialTheme.typography.bodySmall)
                    Text(formatClock(durationMs), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = { seekBy(-10_000L) }) {
                        Icon(Icons.Filled.Replay10, contentDescription = "Back 10 seconds", modifier = Modifier.size(36.dp))
                    }
                    Spacer(Modifier.size(20.dp))
                    Box(
                        modifier = Modifier
                            .size(72.dp)
                            .background(MaterialTheme.colorScheme.primary, CircleShape)
                            .clickable {
                                val mp = holder.player ?: return@clickable
                                runCatching {
                                    if (mp.isPlaying) mp.pause() else mp.start()
                                    isPlaying = mp.isPlaying
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            contentDescription = if (isPlaying) "Pause" else "Play",
                            modifier = Modifier.size(40.dp),
                            tint = MaterialTheme.colorScheme.onPrimary
                        )
                    }
                    Spacer(Modifier.size(20.dp))
                    IconButton(onClick = { seekBy(10_000L) }) {
                        Icon(Icons.Filled.Forward10, contentDescription = "Forward 10 seconds", modifier = Modifier.size(36.dp))
                    }
                }
            }
        }
    }
}
