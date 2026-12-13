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
import com.vidgrab.app.download.Downloader
import com.vidgrab.app.data.DatabaseHelper
import com.vidgrab.app.data.Platform
import com.vidgrab.app.data.VideoInfo
import com.vidgrab.app.data.formatDuration
import com.vidgrab.app.data.formatSize
import com.vidgrab.app.extractors.UrlUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DownloadUiState {
    var active by mutableStateOf(false)
    var progress by mutableStateOf<Float?>(null)
    var message by mutableStateOf("")
    var title by mutableStateOf("")
    var error by mutableStateOf<String?>(null)
    var completedFileName by mutableStateOf<String?>(null)
    var completedUri by mutableStateOf<String?>(null)
    var job: Job? = null

    fun begin(title: String) {
        active = true
        progress = null
        message = "Starting download…"
        this.title = title
        error = null
        completedFileName = null
        completedUri = null
    }

    fun clearResult() {
        error = null
        completedFileName = null
        completedUri = null
    }
}

@Composable
fun DownloadScreen(
    db: DatabaseHelper,
    username: String,
    appScope: CoroutineScope,
    state: DownloadUiState,
    initialUrl: String?,
    onHistoryChanged: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    var urlText by remember { mutableStateOf("") }
    var info by remember { mutableStateOf<VideoInfo?>(null) }
    var selectedFormatId by remember { mutableStateOf<String?>(null) }
    var fetching by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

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
                val result = withContext(Dispatchers.IO) { UrlUtils.extract(u) }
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

    LaunchedEffect(initialUrl) {
        if (!initialUrl.isNullOrBlank()) {
            urlText = initialUrl
            fetchVideo()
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
            label = { Text("Video link") },
            placeholder = { Text("https://…") },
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
                onClick = { urlText = ""; info = null; error = null; selectedFormatId = null },
                enabled = urlText.isNotEmpty()
            ) { Text("Clear") }
            if (detected != Platform.UNKNOWN) {
                Text(
                    "Detected: ${detected.label}",
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.labelLarge
                )
            }
        }

        Button(
            onClick = { fetchVideo() },
            enabled = !fetching && urlText.isNotBlank(),
            modifier = Modifier.fillMaxWidth()
        ) {
            if (fetching) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp))
                Spacer(Modifier.size(8.dp))
                Text("Fetching video info…")
            } else {
                Text("Fetch video")
            }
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
        if (state.active || state.error != null || state.completedFileName != null) {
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
                        OutlinedButton(onClick = { state.job?.cancel() }) { Text("Cancel download") }
                    }
                    if (state.error != null) {
                        Text(state.error!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                        TextButton(onClick = { state.clearResult() }) { Text("Dismiss") }
                    }
                    if (state.completedFileName != null) {
                        Text(
                            "Saved to Movies/VidGrab\n${state.completedFileName}",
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
            current.formats.forEach { format ->
                val selected = selectedFormatId == format.id
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { selectedFormatId = format.id },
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
                        RadioButton(selected = selected, onClick = { selectedFormatId = format.id })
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

            val selectedFormat = current.formats.firstOrNull { it.id == selectedFormatId } ?: current.formats.firstOrNull()
            Button(
                onClick = {
                    val fmt = selectedFormat ?: return@Button
                    state.begin(current.title)
                    val downloader = Downloader(context)
                    state.job = appScope.launch {
                        try {
                            val item = downloader.download(current, fmt, username) { p, msg ->
                                state.progress = p
                                state.message = msg
                            }
                            withContext(Dispatchers.IO) { db.addHistory(item) }
                            state.completedFileName = item.fileName
                            state.completedUri = item.fileUri
                            state.message = "Done"
                            onHistoryChanged()
                            withContext(Dispatchers.Main) {
                                context.showToast("Download saved to Movies/VidGrab")
                            }
                        } catch (e: CancellationException) {
                            state.error = "Download cancelled"
                        } catch (e: Exception) {
                            state.error = friendlyError(e)
                        } finally {
                            state.active = false
                            state.progress = null
                        }
                    }
                },
                enabled = !state.active && selectedFormat != null,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (state.active) "Downloading…" else "Download selected quality")
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}
