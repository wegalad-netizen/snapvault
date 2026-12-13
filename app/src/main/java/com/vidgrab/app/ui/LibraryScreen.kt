package com.vidgrab.app.ui

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import com.vidgrab.app.data.formatDuration
import com.vidgrab.app.data.formatSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
fun LibraryScreen(onPlay: (LibraryFile) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var files by remember { mutableStateOf<List<LibraryFile>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var deleteTarget by remember { mutableStateOf<LibraryFile?>(null) }

    fun reload() {
        loading = true
        scope.launch {
            val loaded = withContext(Dispatchers.IO) { loadLibraryFiles(context) }
            files = loaded
            loading = false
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
                    items(files, key = { it.uri }) { file ->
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
                                        IconButton(onClick = { deleteTarget = file }) {
                                            Icon(
                                                Icons.Filled.Delete,
                                                contentDescription = "Delete",
                                                tint = MaterialTheme.colorScheme.error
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
