package com.vidgrab.app.ui

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.webkit.MimeTypeMap
import android.widget.VideoView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.activity.ComponentActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.vidgrab.app.data.StatusPrefs
import com.vidgrab.app.data.formatSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

data class StatusFile(
    val path: String,
    val name: String,
    val sizeBytes: Long,
    val modifiedMs: Long,
    val isVideo: Boolean,
    val mimeType: String,
    val durationMs: Long = 0
)

@Composable
fun StatusScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var hasAccess by remember { mutableStateOf(hasAllFilesAccess(context)) }
    var statuses by remember { mutableStateOf<List<StatusFile>>(emptyList()) }
    var savedKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
    var loading by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var savingPath by remember { mutableStateOf<String?>(null) }
    var autoSaveEnabled by remember { mutableStateOf(StatusPrefs.autoSave(context)) }
    var viewerIndex by remember { mutableStateOf<Int?>(null) }
    val storyVideoHolder = remember { StatusVideoHolder() }

    fun reload() {
        if (!hasAllFilesAccess(context)) {
            hasAccess = false
            return
        }
        hasAccess = true
        loading = true
        scope.launch {
            val loaded = withContext(Dispatchers.IO) { scanStatuses(context) }
            val saved = withContext(Dispatchers.IO) { loadSavedKeys(context) }
            statuses = loaded
            savedKeys = saved
            loading = false
        }
    }

    DisposableEffect(context) {
        val activity = context as? ComponentActivity
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (hasAllFilesAccess(context)) reload()
            }
        }
        activity?.lifecycle?.addObserver(observer)
        onDispose { activity?.lifecycle?.removeObserver(observer) }
    }

    LaunchedEffect(Unit) {
        if (hasAllFilesAccess(context)) reload()
    }

    fun saveOne(file: StatusFile) {
        if (savingPath != null) return
        savingPath = file.path
        statusText = "Saving ${file.name}…"
        scope.launch {
            try {
                withContext(Dispatchers.IO) { saveStatusFile(context, file) }
                savedKeys = savedKeys + "${file.name}|${file.sizeBytes}"
                statusText = "Saved to ${if (file.isVideo) "Movies" else "Pictures"}/SnapVault"
                context.showToast("Saved to SnapVault folder")
            } catch (e: Exception) {
                statusText = null
                context.showToast("Save failed: ${e.message ?: "error"}")
            } finally {
                savingPath = null
            }
        }
    }

    fun saveAllNew() {
        if (savingPath != null) return
        val unsaved = statuses.filter { "${it.name}|${it.sizeBytes}" !in savedKeys }
        if (unsaved.isEmpty()) {
            context.showToast("Everything is already saved")
            return
        }
        scope.launch {
            var done = 0
            var failed = 0
            for (file in unsaved) {
                savingPath = file.path
                statusText = "Saving ${done + failed + 1} of ${unsaved.size}…"
                try {
                    withContext(Dispatchers.IO) { saveStatusFile(context, file) }
                    savedKeys = savedKeys + "${file.name}|${file.sizeBytes}"
                    done++
                } catch (e: Exception) {
                    failed++
                }
            }
            savingPath = null
            statusText = "Saved $done new status${if (done == 1) "" else "es"}${if (failed > 0) ", $failed failed" else ""}"
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("WhatsApp Status", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            if (hasAccess) {
                TextButton(onClick = { reload() }) { Text("Refresh") }
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            "Statuses from WhatsApp on this phone. Save them into SnapVault's gallery folders — they disappear from WhatsApp after 24 hours.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(
                checked = autoSaveEnabled,
                onCheckedChange = { enabled ->
                    autoSaveEnabled = enabled
                    StatusPrefs.setAutoSave(context, enabled)
                    if (enabled) {
                        StatusAutoSave.schedule(context)
                        context.showToast("Auto-save on — new statuses are saved hourly")
                    } else {
                        StatusAutoSave.cancel(context)
                        context.showToast("Auto-save off")
                    }
                }
            )
            Spacer(Modifier.width(8.dp))
            Column {
                Text("Auto-save new statuses", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "Hourly in the background (needs all-files access).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Spacer(Modifier.height(12.dp))

        if (!hasAccess) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Permission needed", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Android requires “All files access” to read WhatsApp's Status folder (WhatsApp keeps statuses outside the normal gallery). SnapVault only uses it to list and copy statuses you open here.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(
                        onClick = { openAllFilesSettings(context) },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Grant all-files access") }
                    Text(
                        "Android Settings → SnapVault → turn on “Allow access to manage all files”, then come back here.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            return@Column
        }

        if (statuses.isNotEmpty()) {
            val unsavedCount = statuses.count { "${it.name}|${it.sizeBytes}" !in savedKeys }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "${statuses.size} statuses • $unsavedCount new",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold
                )
                if (unsavedCount > 0) {
                    Button(onClick = { saveAllNew() }, enabled = savingPath == null) {
                        Text("Save all new")
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }

        if (statusText != null) {
            Text(statusText!!, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(8.dp))
        }

        when {
            loading -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            statuses.isEmpty() -> {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(20.dp)) {
                        Text("No statuses found", fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Open WhatsApp and view some statuses first, then pull this list again with Refresh. Statuses expire after 24 hours.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            else -> {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxSize()) {
                    itemsIndexed(statuses, key = { _, f -> f.path }) { index, file ->
                        val isSaved = "${file.name}|${file.sizeBytes}" in savedKeys
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { viewerIndex = index }
                        ) {
                            Row(modifier = Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    modifier = Modifier
                                        .size(92.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant),
                                    contentAlignment = Alignment.Center
                                ) {
                                    AsyncImage(
                                        model = ImageRequest.Builder(context)
                                            .data(Uri.fromFile(File(file.path)))
                                            .crossfade(true)
                                            .build(),
                                        contentDescription = file.name,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                    if (file.isVideo) {
                                        Icon(
                                            Icons.Filled.PlayArrow,
                                            contentDescription = "Video status",
                                            tint = androidx.compose.ui.graphics.Color.White,
                                            modifier = Modifier.size(36.dp)
                                        )
                                    }
                                }
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(file.name, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    Spacer(Modifier.height(2.dp))
                                    val metaParts = mutableListOf<String>()
                                    if (file.isVideo) {
                                        metaParts.add("Video")
                                        if (file.durationMs > 0) metaParts.add(formatClock(file.durationMs))
                                    } else {
                                        metaParts.add("Photo")
                                    }
                                    metaParts.add(formatSize(file.sizeBytes))
                                    metaParts.add(formatDate(file.modifiedMs))
                                    Text(
                                        metaParts.joinToString(" • "),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    if (isSaved) {
                                        Text(
                                            "Saved ✓",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.primary,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = { saveOne(file) },
                                    enabled = savingPath == null && !isSaved
                                ) {
                                    if (savingPath == file.path) {
                                        CircularProgressIndicator(modifier = Modifier.size(24.dp))
                                    } else {
                                        Icon(
                                            Icons.Filled.Download,
                                            contentDescription = if (isSaved) "Saved" else "Save status",
                                            tint = if (isSaved) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

        // WhatsApp-style story viewer overlay
        viewerIndex?.let { startIndex ->
            var storyIndex by remember(startIndex) { mutableIntStateOf(startIndex.coerceIn(0, (statuses.lastIndex).coerceAtLeast(0))) }
            val currentFile = statuses.getOrNull(storyIndex)
            var storyProgress by remember(storyIndex) { mutableFloatStateOf(0f) }

            BackHandler { viewerIndex = null }

            LaunchedEffect(storyIndex) {
                val file = statuses.getOrNull(storyIndex) ?: return@LaunchedEffect
                if (!file.isVideo) {
                    storyProgress = 0f
                    while (storyProgress < 1f) {
                        delay(100)
                        storyProgress += 0.02f
                    }
                    if (storyIndex < statuses.lastIndex) storyIndex++ else viewerIndex = null
                }
            }

            LaunchedEffect(storyIndex) {
                val file = statuses.getOrNull(storyIndex) ?: return@LaunchedEffect
                if (file.isVideo) {
                    while (true) {
                        val view = storyVideoHolder.view
                        if (view != null) {
                            runCatching {
                                val dur = view.duration.toLong()
                                if (dur > 0) {
                                    storyProgress = (view.currentPosition.toFloat() / dur).coerceIn(0f, 1f)
                                }
                            }
                        }
                        delay(200)
                    }
                }
            }

            if (currentFile != null) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black)
                        .pointerInput(storyIndex) {
                            var totalDrag = 0f
                            detectVerticalDragGestures(
                                onDragStart = { totalDrag = 0f }
                            ) { change, dragAmount ->
                                totalDrag += dragAmount
                                if (totalDrag > 60f) {
                                    change.consume()
                                    viewerIndex = null
                                }
                            }
                        }
                ) {
                    key(currentFile.path) {
                        if (currentFile.isVideo) {
                            AndroidView(
                                factory = { ctx ->
                                    VideoView(ctx).apply {
                                        storyVideoHolder.view = this
                                        setVideoURI(Uri.fromFile(File(currentFile.path)))
                                        setOnPreparedListener { start() }
                                        setOnCompletionListener {
                                            if (storyIndex < statuses.lastIndex) storyIndex++ else viewerIndex = null
                                        }
                                        setOnErrorListener { _, _, _ ->
                                            if (storyIndex < statuses.lastIndex) storyIndex++
                                            true
                                        }
                                    }
                                },
                                onRelease = { runCatching { it.stopPlayback() } },
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            AsyncImage(
                                model = ImageRequest.Builder(context)
                                    .data(Uri.fromFile(File(currentFile.path)))
                                    .crossfade(true)
                                    .build(),
                                contentDescription = currentFile.name,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }

                    // Tap zones: left = previous, right = next (like WhatsApp stories)
                    Row(modifier = Modifier.fillMaxSize()) {
                        Box(
                            Modifier.weight(1f).fillMaxHeight()
                                .clickable { if (storyIndex > 0) storyIndex-- }
                        )
                        Box(
                            Modifier.weight(1f).fillMaxHeight()
                                .clickable {
                                    if (storyIndex < statuses.lastIndex) storyIndex++ else viewerIndex = null
                                }
                        )
                    }

                    Column(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            statuses.forEachIndexed { idx, _ ->
                                Box(
                                    Modifier
                                        .weight(1f)
                                        .height(4.dp)
                                        .background(Color.White.copy(alpha = 0.35f), RoundedCornerShape(2.dp))
                                ) {
                                    if (idx < storyIndex) {
                                        Box(Modifier.fillMaxSize().background(Color.White, RoundedCornerShape(2.dp)))
                                    } else if (idx == storyIndex) {
                                        Box(
                                            Modifier
                                                .fillMaxWidth(storyProgress.coerceIn(0f, 1f))
                                                .fillMaxHeight()
                                                .background(Color.White, RoundedCornerShape(2.dp))
                                        )
                                    }
                                }
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .background(Color(0xFF25D366), CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                Text("W", color = Color.White, fontWeight = FontWeight.Bold)
                            }
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    "WhatsApp Status",
                                    color = Color.White,
                                    fontWeight = FontWeight.SemiBold,
                                    style = MaterialTheme.typography.bodyMedium
                                )
                                Text(
                                    "${currentFile.name} • ${formatDate(currentFile.modifiedMs)}",
                                    color = Color.White.copy(alpha = 0.8f),
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            IconButton(onClick = { viewerIndex = null }) {
                                Icon(Icons.Filled.Close, contentDescription = "Close viewer", tint = Color.White)
                            }
                        }
                    }

                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            if ("${currentFile.name}|${currentFile.sizeBytes}" in savedKeys) "Saved ✓" else "",
                            color = Color.White,
                            style = MaterialTheme.typography.labelLarge
                        )
                        Row {
                            IconButton(
                                onClick = { saveOne(currentFile) },
                                enabled = savingPath == null
                            ) {
                                if (savingPath == currentFile.path) {
                                    CircularProgressIndicator(modifier = Modifier.size(24.dp), color = Color.White)
                                } else {
                                    Icon(Icons.Filled.Download, contentDescription = "Save status", tint = Color.White)
                                }
                            }
                            IconButton(onClick = { shareStatusFile(context, currentFile) }) {
                                Icon(Icons.Filled.Share, contentDescription = "Share status", tint = Color.White)
                            }
                        }
                    }
                }
            }
        }
    }
}

private class StatusVideoHolder {
    var view: VideoView? = null
}

private fun statusContentUri(context: Context, file: StatusFile): Uri? = runCatching {
    FileProvider.getUriForFile(
        context,
        "${context.packageName}.fileprovider",
        File(file.path)
    )
}.getOrNull()

private fun shareStatusFile(context: Context, file: StatusFile) {
    // file:// URIs throw FileUriExposedException across apps on Android 7+; use the FileProvider.
    val uri = statusContentUri(context, file)
    if (uri == null) {
        context.showToast("Cannot share this status")
        return
    }
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = file.mimeType.ifBlank { if (file.isVideo) "video/*" else "image/*" }
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newUri(context.contentResolver, file.name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    try {
        context.startActivity(Intent.createChooser(intent, "Share status"))
    } catch (e: Exception) {
        context.showToast("No app available to share this file")
    }
}

private fun hasAllFilesAccess(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager()
    } else {
        ContextCompatCheckLegacy(context)
    }
}

private fun ContextCompatCheckLegacy(context: Context): Boolean =
    context.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
        android.content.pm.PackageManager.PERMISSION_GRANTED

private fun openAllFilesSettings(context: Context) {
    val attempts = listOf(
        Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}")),
        Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
    )
    for (intent in attempts) {
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            return
        } catch (_: Exception) {
        }
    }
    context.showToast("Open Android Settings → Apps → SnapVault → All files access")
}

private fun openStatusImage(context: Context, file: StatusFile) {
    val uri = statusContentUri(context, file)
    if (uri == null) {
        context.showToast("Cannot open this status")
        return
    }
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, file.mimeType.ifBlank { "image/*" })
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    try {
        context.startActivity(intent)
    } catch (e: Exception) {
        context.showToast("No app found to open this image")
    }
}
