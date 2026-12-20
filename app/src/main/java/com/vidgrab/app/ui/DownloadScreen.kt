package com.vidgrab.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vidgrab.app.download.DownloadHub
import com.vidgrab.app.download.DownloadUiState
import com.vidgrab.app.data.CookieStore
import com.vidgrab.app.data.DatabaseHelper
import com.vidgrab.app.data.Platform
import com.vidgrab.app.data.VideoInfo
import com.vidgrab.app.data.formatDuration
import com.vidgrab.app.data.formatSize
import com.vidgrab.app.extractors.UrlUtils
import com.vidgrab.app.extractors.YouTubeExtractor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun DownloadScreen(
    db: DatabaseHelper,
    state: DownloadUiState,
    initialUrl: String?,
    onHistoryChanged: () -> Unit,
    onInitialUrlConsumed: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    var urlText by remember { mutableStateOf("") }
    var info by remember { mutableStateOf<VideoInfo?>(null) }
    var selectedFormatId by remember { mutableStateOf<String?>(null) }
    var fetching by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var batchMode by remember { mutableStateOf(false) }
    var batchStatus by remember { mutableStateOf<String?>(null) }
    var includeSound by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(true) }

    fun fetchVideo() {
        val u = urlText.trim()
        if (u.isBlank()) {
            error = "Paste a video link first"
            return
        }
        fetching = true
        error = null
        info = null
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { UrlUtils.extract(u, context) }
                info = result
                selectedFormatId = result.formats.firstOrNull()?.id
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = friendlyError(e)
            } finally {
                fetching = false
            }
        }
    }

    fun downloadSubtitle(info: VideoInfo, track: com.vidgrab.app.data.SubtitleTrack) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    com.vidgrab.app.download.SubtitleDownloader.download(context, info, track)
                }
                context.showToast("Subtitle saved — it will appear in Practice Mode")
            } catch (e: Exception) {
                context.showToast("Subtitle failed: ${friendlyError(e)}")
            }
        }
    }

    LaunchedEffect(initialUrl) {
        if (!initialUrl.isNullOrBlank()) {
            urlText = initialUrl
            fetchVideo()
            // Consume it: re-entering this tab must not refetch and overwrite user input.
            onInitialUrlConsumed()
        }
    }

    // One-time per launch: offer a supported link already on the clipboard.
    LaunchedEffect(Unit) {
        if (!DownloadHub.clipboardChecked && urlText.isEmpty() && initialUrl.isNullOrBlank()) {
            DownloadHub.clipboardChecked = true
            val clip = clipboard.getText()?.text
            if (!clip.isNullOrBlank() && UrlUtils.detect(clip) != Platform.UNKNOWN) {
                urlText = clip.trim().lines().firstOrNull { it.contains("://") }?.trim() ?: clip.trim()
                context.showToast("Link on clipboard — tap Fetch video")
            }
        }
    }

    fun queueBatch() {
        val text = urlText.trim()
        if (text.isEmpty()) {
            error = "Paste links first"
            return
        }
        fetching = true
        error = null
        batchStatus = "Working…"
        scope.launch {
            var queued = 0
            var failed = 0
            try {
                val urls = withContext(Dispatchers.IO) {
                    val tokens = Regex("https?://\\S+").findAll(text)
                        .map { it.value.trimEnd(',', '"', '\'') }
                        .distinct()
                        .toList()
                    val playlistToken = tokens.firstOrNull {
                        it.contains("/playlist") && YouTubeExtractor.playlistId(it) != null
                    }
                    if (playlistToken != null && (tokens.size == 1 || tokens.first() == playlistToken)) {
                        YouTubeExtractor.fetchPlaylistVideoUrls(
                            playlistToken,
                            CookieStore.get(context, Platform.YOUTUBE)
                        )
                    } else {
                        tokens.take(50)
                    }
                }
                for (u in urls) {
                    try {
                        val inf = withContext(Dispatchers.IO) { UrlUtils.extract(u, context) }
                        val fmt = inf.formats.firstOrNull()
                        if (fmt != null) {
                            DownloadHub.enqueue(context, inf, fmt, includeSound)
                            queued++
                        } else {
                            failed++
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failed++
                    }
                    batchStatus = "Queued $queued • failed $failed"
                }
                batchStatus = "Batch done: $queued queued, $failed failed. Downloads run in the background."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                batchStatus = "Batch failed: ${friendlyError(e)}"
            } finally {
                fetching = false
            }
        }
    }

    val detected = UrlUtils.detect(urlText)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Download video", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text(
            "Paste a YouTube, TikTok or Facebook link, pick a quality, and save it to your gallery.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        OutlinedTextField(
            value = urlText,
            onValueChange = { urlText = it; error = null },
            label = { Text(if (batchMode) "Video links (one per line, or a playlist link)" else "Video link") },
            placeholder = { Text(if (batchMode) "Paste several links…" else "https://…") },
            minLines = if (batchMode) 3 else 1,
            modifier = Modifier.fillMaxWidth()
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = {
                val text = clipboard.getText()?.text
                if (!text.isNullOrBlank()) {
                    urlText = text.trim()
                    error = null
                } else {
                    context.showToast("Clipboard is empty")
                }
            }) { Text("Paste") }
            TextButton(
                onClick = { urlText = ""; info = null; error = null; selectedFormatId = null; batchStatus = null },
                enabled = urlText.isNotEmpty()
            ) { Text("Clear") }
            OutlinedButton(onClick = {
                batchMode = !batchMode
                info = null
                batchStatus = null
            }) { Text(if (batchMode) "Batch: ON" else "Batch links") }
            if (detected != Platform.UNKNOWN) {
                Text(
                    "Detected: ${detected.label}",
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.labelLarge
                )
            }
        }

        Button(
            onClick = { if (batchMode) queueBatch() else fetchVideo() },
            enabled = !fetching && urlText.isNotBlank(),
            modifier = Modifier.fillMaxWidth()
        ) {
            if (fetching) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp))
                Spacer(Modifier.size(8.dp))
                Text(if (batchMode) "Queueing downloads…" else "Fetching video info…")
            } else {
                Text(if (batchMode) "Queue all downloads" else "Fetch video")
            }
        }

        if (batchMode && batchStatus != null) {
            Text(
                batchStatus!!,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        if (error != null) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    error!!,
                    modifier = Modifier.padding(12.dp),
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }

        // Download progress / result (survives tab switches via appScope + shared state)
        if (state.active || state.paused || state.error != null || state.completedFileName != null) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(state.title.ifBlank { "Download" }, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (state.active) {
                        val p = state.progress
                        if (p != null) {
                            LinearProgressIndicator(progress = { p.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                            Text("${(p * 100).toInt()}% • ${state.message}", style = MaterialTheme.typography.bodySmall)
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Text(state.message, style = MaterialTheme.typography.bodySmall)
                        }
                        if (state.queuedCount > 0) {
                            Text(
                                "${state.queuedCount} more waiting in queue",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { DownloadHub.pauseCurrent(context) }) { Text("Pause") }
                            OutlinedButton(onClick = { DownloadHub.cancelCurrent(context) }) { Text("Cancel") }
                        }
                    }
                    if (state.paused && !state.active) {
                        Text(state.message, style = MaterialTheme.typography.bodyMedium)
                        Button(onClick = { DownloadHub.resumePaused(context) }) { Text("Resume paused download") }
                    }
                    if (state.error != null) {
                        Text(state.error!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                        TextButton(onClick = { state.clearResult() }) { Text("Dismiss") }
                    }
                    if (state.completedFileName != null) {
                        Text(
                            "Saved to Movies/SnapVault\n${state.completedFileName}",
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            state.completedUri?.let { uri ->
                                Button(onClick = { openDownloadedFile(context, uri) }) { Text("Open file") }
                            }
                            TextButton(onClick = { state.clearResult() }) { Text("Dismiss") }
                        }
                    }
                }
            }
        }

        val current = info
        if (current != null) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column {
                    ThumbnailImage(url = current.thumbnailUrl, modifier = Modifier.fillMaxWidth(), heightDp = 200)
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(current.title, fontWeight = FontWeight.SemiBold, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        val meta = listOfNotNull(
                            current.platform.label,
                            current.author,
                            formatDuration(current.durationSeconds).takeIf { it.isNotBlank() }
                        ).joinToString(" • ")
                        if (meta.isNotBlank()) Text(meta, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(current.sourceUrl, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }

            Text("Choose quality", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

            Row(verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.material3.Switch(
                    checked = includeSound,
                    onCheckedChange = { on ->
                        includeSound = on
                        if (!on && selectedFormatId != null) {
                            val selected = current.formats.firstOrNull { it.id == selectedFormatId }
                            if (selected?.kind == "Audio") {
                                selectedFormatId = current.formats.firstOrNull { it.kind != "Audio" }?.id
                            }
                        }
                    }
                )
                Spacer(Modifier.size(8.dp))
                Column {
                    Text("Include sound", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        if (includeSound) "Videos keep their audio track" else "Download silent video only",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            current.formats.forEach { format ->
                val selected = selectedFormatId == format.id
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(enabled = includeSound || format.kind != "Audio") { selectedFormatId = format.id },
                    colors = if (selected) {
                        CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
                    } else {
                        CardDefaults.cardColors()
                    }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = selected,
                            onClick = { selectedFormatId = format.id },
                            enabled = includeSound || format.kind != "Audio"
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(format.label, fontWeight = FontWeight.SemiBold)
                            Text(
                                "${format.kind} • ${format.container.uppercase()} • ${formatSize(format.sizeBytes)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            format.kind,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(8.dp))
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            if (current.captionTracks.isNotEmpty()) {
                Text("Subtitles", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                val sortedTracks = current.captionTracks.sortedWith(
                    compareBy<com.vidgrab.app.data.SubtitleTrack> { it.isAutoGenerated }
                        .thenBy { !it.languageCode.startsWith("en", ignoreCase = true) }
                )
                sortedTracks.take(8).forEach { track ->
                    OutlinedButton(
                        onClick = { downloadSubtitle(current, track) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Download subtitles • ${track.label}")
                    }
                }
            }

            val selectedFormat = current.formats.firstOrNull { it.id == selectedFormatId } ?: current.formats.firstOrNull()
            Button(
                onClick = {
                    val fmt = selectedFormat ?: return@Button
                    DownloadHub.enqueue(context, current, fmt, includeSound)
                    context.showToast("Downloading in background — you can close the app")
                },
                enabled = selectedFormat != null,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (state.active) "Add to download queue" else "Download selected quality")
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}
