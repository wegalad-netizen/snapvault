package com.vidgrab.app.ui

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.vidgrab.app.data.LibraryMeta
import com.vidgrab.app.data.LibraryMetaStore
import com.vidgrab.app.data.formatDuration
import com.vidgrab.app.data.formatSize
import com.vidgrab.app.download.ClipExporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class LibrarySort(val label: String) {
    NEWEST("Newest"), OLDEST("Oldest"), NAME("Name"), LARGEST("Largest"), SMALLEST("Smallest")
}

data class LibraryFile(
    val uri: String,
    val name: String,
    val sizeBytes: Long,
    val dateAddedMs: Long,
    val durationMs: Long,
    val mimeType: String,
    val isAudio: Boolean,
    val relativePath: String
)

@Composable
fun LibraryScreen(onPlay: (LibraryFile) -> Unit, onEdit: (LibraryFile) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var files by remember { mutableStateOf<List<LibraryFile>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var deleteTarget by remember { mutableStateOf<LibraryFile?>(null) }
    var renameTarget by remember { mutableStateOf<LibraryFile?>(null) }
    var renameText by remember { mutableStateOf("") }
    var searchText by remember { mutableStateOf("") }
    var sortMode by remember { mutableStateOf(LibrarySort.NEWEST) }
    var metas by remember { mutableStateOf<Map<String, LibraryMeta>>(emptyMap()) }
    var selectedProject by remember { mutableStateOf("All") }
    var metaTarget by remember { mutableStateOf<LibraryFile?>(null) }
    var projectText by remember { mutableStateOf("") }
    var notesText by remember { mutableStateOf("") }
    var trimTarget by remember { mutableStateOf<LibraryFile?>(null) }
    var trimStart by remember { mutableStateOf("0") }
    var trimEnd by remember { mutableStateOf("") }
    var trimMode by remember { mutableStateOf("Video clip") }
    var exportingStatus by remember { mutableStateOf<String?>(null) }

    val projects = remember(metas) {
        metas.values.map { it.project }.filter { it.isNotBlank() }.distinct().sorted()
    }

    val duplicateKeys = remember(files) {
        files.groupingBy { "${it.name.lowercase()}|${it.sizeBytes}" }.eachCount()
            .filter { it.value > 1 }.keys.toSet()
    }
    val visibleFiles = files
        .filter { searchText.isBlank() || it.name.contains(searchText, ignoreCase = true) }
        .filter { file ->
            val meta = metas[file.uri]
            when (selectedProject) {
                "All" -> true
                "Favorites" -> meta?.favorite == true
                else -> meta?.project == selectedProject
            }
        }
        .sortedWith(when (sortMode) {
            LibrarySort.NEWEST -> compareByDescending { it.dateAddedMs }
            LibrarySort.OLDEST -> compareBy { it.dateAddedMs }
            LibrarySort.NAME -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }
            LibrarySort.LARGEST -> compareByDescending { it.sizeBytes }
            LibrarySort.SMALLEST -> compareBy { it.sizeBytes }
        })

    fun reload() {
        loading = true
        scope.launch {
            val loaded = withContext(Dispatchers.IO) { loadLibraryFiles(context) }
            files = loaded
            metas = withContext(Dispatchers.IO) {
                LibraryMetaStore.loadAll(context, loaded.map { it.uri })
            }
            loading = false
        }
    }

    fun startExport(file: LibraryFile, mode: String, startMs: Long, endMs: Long) {
        exportingStatus = "Preparing…"
        scope.launch {
            try {
                val base = file.name.substringBeforeLast('.')
                val sourceUri = Uri.parse(file.uri)
                when (mode) {
                    "Voice remover" -> ClipExporter.removeVoice(context, sourceUri, base, startMs, endMs) { msg -> exportingStatus = msg }
                    "Audio (WAV)" -> ClipExporter.extractAudio(context, sourceUri, base, wav = true, startMs = startMs, endMs = endMs) { msg -> exportingStatus = msg }
                    "Audio (M4A)" -> ClipExporter.extractAudio(context, sourceUri, base, wav = false, startMs = startMs, endMs = endMs) { msg -> exportingStatus = msg }
                    else -> ClipExporter.trimVideo(context, sourceUri, base, startMs, endMs) { msg -> exportingStatus = msg }
                }
                exportingStatus = null
                context.showToast("Saved to SnapVault folder")
                reload()
            } catch (e: Exception) {
                exportingStatus = null
                context.showToast("Export failed: ${e.message ?: "error"}")
            }
        }
    }

    LaunchedEffect(Unit) { reload() }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Delete file?") },
            text = { Text("“${target.name}” will be permanently deleted from your phone.") },
            confirmButton = {
                Button(onClick = {
                    deleteTarget = null
                    scope.launch {
                        val deleted = withContext(Dispatchers.IO) {
                            runCatching {
                                context.contentResolver.delete(Uri.parse(target.uri), null, null)
                            }.getOrDefault(0)
                        }
                        if (deleted > 0) {
                            files = files.filter { it.uri != target.uri }
                            context.showToast("File deleted")
                        } else {
                            context.showToast("Could not delete that file")
                        }
                    }
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text("Cancel") }
            }
        )
    }

    renameTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("Rename file") },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    label = { Text("File name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val newName = renameText.trim()
                        renameTarget = null
                        if (newName.isNotBlank()) {
                            scope.launch {
                                val updated = withContext(Dispatchers.IO) {
                                    val values = ContentValues().apply {
                                        put(MediaStore.MediaColumns.DISPLAY_NAME, newName)
                                    }
                                    runCatching {
                                        context.contentResolver.update(Uri.parse(target.uri), values, null, null)
                                    }.getOrDefault(0)
                                }
                                if (updated > 0) {
                                    files = files.map {
                                        if (it.uri == target.uri) it.copy(name = newName) else it
                                    }
                                    context.showToast("Renamed")
                                } else {
                                    context.showToast("Could not rename that file")
                                }
                            }
                        }
                    },
                    enabled = renameText.isNotBlank()
                ) { Text("Rename") }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text("Cancel") }
            }
        )
    }

    metaTarget?.let { target ->
        val current = metas[target.uri] ?: LibraryMeta()
        AlertDialog(
            onDismissRequest = { metaTarget = null },
            title = { Text("Project & notes") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(target.name, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                    OutlinedTextField(
                        value = projectText,
                        onValueChange = { projectText = it },
                        label = { Text("Project / character / show") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = notesText,
                        onValueChange = { notesText = it },
                        label = { Text("Notes") },
                        minLines = 2,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val updated = LibraryMeta(projectText.trim(), notesText.trim(), current.favorite)
                    LibraryMetaStore.save(context, target.uri, updated)
                    metas = metas + (target.uri to updated)
                    metaTarget = null
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { metaTarget = null }) { Text("Cancel") }
            }
        )
    }

    trimTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { trimTarget = null },
            title = { Text("Trim / export clip") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(target.name, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                    OutlinedTextField(
                        value = trimStart,
                        onValueChange = { trimStart = it },
                        label = { Text("Start (seconds)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = trimEnd,
                        onValueChange = { trimEnd = it },
                        label = { Text("End (seconds, blank = to the end)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text("Export as:", style = MaterialTheme.typography.labelLarge)
                    listOf("Video clip", "Audio (M4A)", "Audio (WAV)").forEach { mode ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = trimMode == mode, onClick = { trimMode = mode })
                            Text(mode)
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    val startMs = ((trimStart.toDoubleOrNull() ?: 0.0) * 1000).toLong().coerceAtLeast(0)
                    val endMs = trimEnd.toDoubleOrNull()?.let { (it * 1000).toLong() } ?: Long.MAX_VALUE
                    val mode = trimMode
                    trimTarget = null
                    startExport(target, mode, startMs, endMs)
                }) { Text("Export") }
            },
            dismissButton = {
                TextButton(onClick = { trimTarget = null }) { Text("Cancel") }
            }
        )
    }

    if (exportingStatus != null) {
        AlertDialog(
            onDismissRequest = { },
            title = { Text("Exporting…") },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator()
                    Spacer(Modifier.width(12.dp))
                    Text(exportingStatus!!)
                }
            },
            confirmButton = { }
        )
    }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Library", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            TextButton(onClick = { reload() }) { Text("Refresh") }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            "Everything saved by SnapVault in Movies/SnapVault and Music/SnapVault.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (files.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text(
                "${files.size} files • ${formatSize(files.sumOf { it.sizeBytes })} total",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = searchText,
                onValueChange = { searchText = it },
                label = { Text("Search files") },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = "Search") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                LibrarySort.entries.forEach { option ->
                    TextButton(onClick = { sortMode = option }) {
                        Text(
                            option.label,
                            color = if (sortMode == option) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = if (sortMode == option) FontWeight.Bold else FontWeight.Normal,
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                }
            }
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                val chipOptions = listOf("All", "Favorites") + projects
                chipOptions.forEach { option ->
                    TextButton(onClick = { selectedProject = option }) {
                        Text(
                            option,
                            color = if (selectedProject == option) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = if (selectedProject == option) FontWeight.Bold else FontWeight.Normal,
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))

        when {
            loading -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            files.isEmpty() -> {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(20.dp)) {
                        Text("Nothing saved yet", fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Download a video from the Download tab and it will show up here.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            else -> {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxSize()) {
                    items(visibleFiles, key = { it.uri }) { file ->
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Row(modifier = Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                if (file.isAudio) {
                                    Box(
                                        modifier = Modifier
                                            .size(92.dp)
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(MaterialTheme.colorScheme.surfaceVariant),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            Icons.Filled.MusicNote,
                                            contentDescription = "Audio file",
                                            modifier = Modifier.size(36.dp),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                } else {
                                    AsyncImage(
                                        model = ImageRequest.Builder(context)
                                            .data(Uri.parse(file.uri))
                                            .crossfade(true)
                                            .build(),
                                        contentDescription = file.name,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier
                                            .size(92.dp)
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(MaterialTheme.colorScheme.surfaceVariant)
                                    )
                                }
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(file.name, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    Spacer(Modifier.height(2.dp))
                                    val meta = listOfNotNull(
                                        formatDuration(file.durationMs / 1000).takeIf { it.isNotBlank() },
                                        formatSize(file.sizeBytes),
                                        formatDate(file.dateAddedMs)
                                    ).joinToString(" • ")
                                    Text(meta, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    if (duplicateKeys.contains("${file.name.lowercase()}|${file.sizeBytes}")) {
                                        Text("Duplicate", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.tertiary, fontWeight = FontWeight.SemiBold)
                                    }
                                    val fileMeta = metas[file.uri]
                                    if (!fileMeta?.project.isNullOrBlank()) {
                                        Text(fileMeta!!.project, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                    }
                                    if (!fileMeta?.notes.isNullOrBlank()) {
                                        Text(fileMeta!!.notes, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                                    }
                                    Text(file.relativePath, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Spacer(Modifier.height(4.dp))
                                    Row {
                                        IconButton(onClick = {
                                            if (file.isAudio) openDownloadedFile(context, file.uri) else onPlay(file)
                                        }) {
                                            Icon(Icons.Filled.PlayArrow, contentDescription = "Play")
                                        }
                                        IconButton(onClick = { shareLibraryFile(context, file) }) {
                                            Icon(Icons.Filled.Share, contentDescription = "Share")
                                        }
                                        val isFav = metas[file.uri]?.favorite == true
                                        IconButton(onClick = {
                                            val cur = metas[file.uri] ?: LibraryMeta()
                                            val updated = cur.copy(favorite = !cur.favorite)
                                            LibraryMetaStore.save(context, file.uri, updated)
                                            metas = metas + (file.uri to updated)
                                        }) {
                                            Icon(
                                                if (isFav) Icons.Filled.Star else Icons.Filled.StarBorder,
                                                contentDescription = "Favorite",
                                                tint = if (isFav) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        var menuOpen by remember { mutableStateOf(false) }
                                        Box {
                                            IconButton(onClick = { menuOpen = true }) {
                                                Icon(Icons.Filled.MoreVert, contentDescription = "More options")
                                            }
                                            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                                if (!file.isAudio) {
                                                    DropdownMenuItem(
                                                        text = { Text("Edit video") },
                                                        onClick = {
                                                            menuOpen = false
                                                            onEdit(file)
                                                        }
                                                    )
                                                }
                                                DropdownMenuItem(
                                                    text = { Text("Extract audio (M4A)") },
                                                    onClick = {
                                                        menuOpen = false
                                                        startExport(file, "Audio (M4A)", 0, Long.MAX_VALUE)
                                                    }
                                                )
                                                DropdownMenuItem(
                                                    text = { Text("Extract audio (WAV)") },
                                                    onClick = {
                                                        menuOpen = false
                                                        startExport(file, "Audio (WAV)", 0, Long.MAX_VALUE)
                                                    }
                                                )
                                                DropdownMenuItem(
                                                    text = { Text("Remove voice (basic)…") },
                                                    onClick = {
                                                        menuOpen = false
                                                        startExport(file, "Voice remover", 0, Long.MAX_VALUE)
                                                    }
                                                )
                                                DropdownMenuItem(
                                                    text = { Text("Trim / export clip…") },
                                                    onClick = {
                                                        menuOpen = false
                                                        trimTarget = file
                                                        trimStart = "0"
                                                        trimEnd = ""
                                                        trimMode = "Video clip"
                                                    }
                                                )
                                                DropdownMenuItem(
                                                    text = { Text("Project & notes…") },
                                                    onClick = {
                                                        menuOpen = false
                                                        metaTarget = file
                                                        val m = metas[file.uri]
                                                        projectText = m?.project ?: ""
                                                        notesText = m?.notes ?: ""
                                                    }
                                                )
                                                DropdownMenuItem(
                                                    text = { Text("Rename") },
                                                    onClick = {
                                                        menuOpen = false
                                                        renameTarget = file
                                                        renameText = file.name
                                                    }
                                                )
                                                DropdownMenuItem(
                                                    text = { Text("Delete", color = MaterialTheme.colorScheme.error) },
                                                    onClick = {
                                                        menuOpen = false
                                                        deleteTarget = file
                                                    }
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
        }
    }
}

private fun shareLibraryFile(context: Context, file: LibraryFile) {
    val uri = Uri.parse(file.uri)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = file.mimeType.ifBlank { if (file.isAudio) "audio/*" else "video/*" }
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    try {
        context.startActivity(Intent.createChooser(intent, "Share file"))
    } catch (e: Exception) {
        context.showToast("No app available to share this file")
    }
}

private fun loadLibraryFiles(context: Context): List<LibraryFile> {
    val resolver = context.contentResolver
    val result = mutableListOf<LibraryFile>()

    fun query(collection: Uri, folder: String, isAudio: Boolean) {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DURATION,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.RELATIVE_PATH
        )
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
        val args = arrayOf("$folder%")
        runCatching {
            resolver.query(collection, projection, selection, args, "${MediaStore.MediaColumns.DATE_ADDED} DESC")
        }.getOrNull()?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val dateCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
            val durationCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DURATION)
            val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            val pathCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                result.add(
                    LibraryFile(
                        uri = ContentUris.withAppendedId(collection, id).toString(),
                        name = cursor.getString(nameCol) ?: "file",
                        sizeBytes = cursor.getLong(sizeCol),
                        dateAddedMs = cursor.getLong(dateCol) * 1000L,
                        durationMs = cursor.getLong(durationCol),
                        mimeType = cursor.getString(mimeCol) ?: "",
                        isAudio = isAudio,
                        relativePath = cursor.getString(pathCol) ?: folder
                    )
                )
            }
        }
    }

    query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "Movies/SnapVault/", isAudio = false)
    query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, "Music/SnapVault/", isAudio = true)
    // Legacy folder from earlier VidGrab builds.
    query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "Movies/VidGrab/", isAudio = false)
    query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, "Music/VidGrab/", isAudio = true)
    return result.sortedByDescending { it.dateAddedMs }
}
