package com.vidgrab.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.foundation.clickable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import com.vidgrab.app.R
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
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
import android.content.ContentUris
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.vidgrab.app.data.Backup
import com.vidgrab.app.data.CookieStore
import com.vidgrab.app.data.DatabaseHelper
import com.vidgrab.app.update.UserStats
import com.vidgrab.app.data.DownloadPrefs
import com.vidgrab.app.data.HistoryItem
import com.vidgrab.app.data.Platform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun readLatestDownloadsText(context: android.content.Context, displayNamePrefix: String): String? {
    return runCatching {
        val resolver = context.contentResolver
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val cursor = resolver.query(
            MediaStore.Files.getContentUri("external"), projection,
            "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
            arrayOf("$displayNamePrefix%"),
            "${MediaStore.MediaColumns.DATE_ADDED} DESC"
        ) ?: return null
        cursor.use { c ->
            if (!c.moveToFirst()) return null
            val uri = ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), c.getLong(0))
            resolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        }
    }.getOrNull()
}

@Composable
private fun StatRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun HistoryScreen(
    db: DatabaseHelper,
    refreshTick: Int,
    onPlayVideo: (uri: String, title: String, sourceUrl: String) -> Unit,
    onPlayAudio: (uri: String, title: String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    var items by remember { mutableStateOf<List<HistoryItem>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var confirmClear by remember { mutableStateOf(false) }

    fun reload() {
        loading = true
        scope.launch {
            try {
                val list = withContext(Dispatchers.IO) { db.getHistory() }
                items = list
            } catch (e: Exception) {
                context.showToast("Could not load history: ${e.message ?: "error"}")
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(refreshTick) { reload() }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear history?") },
            text = { Text("This removes the download list from the app. Files saved in your gallery are not deleted.") },
            confirmButton = {
                Button(onClick = {
                    confirmClear = false
                    scope.launch {
                        withContext(Dispatchers.IO) { db.clearHistory() }
                        items = emptyList()
                    }
                }) { Text("Clear") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("Cancel") }
            }
        )
    }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Download history", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            if (items.isNotEmpty()) {
                TextButton(onClick = { confirmClear = true }) { Text("Clear all") }
            }
        }
        Spacer(Modifier.height(12.dp))

        when {
            loading -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            items.isEmpty() -> {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(20.dp)) {
                        Text("No downloads yet", fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Videos you download will appear here.\nHead to the Download tab and paste a link to get started.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            else -> {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxSize()) {
                    items(items, key = { it.id }) { item ->
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Row(modifier = Modifier.padding(10.dp)) {
                                ThumbnailImage(
                                    url = item.thumbnailUrl,
                                    modifier = Modifier.size(92.dp).clip(RoundedCornerShape(10.dp)),
                                    heightDp = 92
                                )
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(item.title, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        "${item.platform.label} • ${item.formatLabel}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    Text(formatDate(item.downloadedAt), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text(item.fileName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Spacer(Modifier.height(6.dp))
                                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        item.fileUri?.let { uri ->
                                            // formatLabel is "<format> • <kind>", e.g. "Music / audio • Audio".
                                            val kind = item.formatLabel.substringAfterLast('•').trim()
                                            val isAudioOnly = kind.startsWith("Audio") ||
                                                item.formatLabel.contains("Audio only")
                                            TextButton(onClick = {
                                                if (isAudioOnly) onPlayAudio(uri, item.title)
                                                else onPlayVideo(uri, item.title, item.sourceUrl)
                                            }) { Text("Play") }
                                        }
                                        TextButton(onClick = {
                                            clipboard.setText(AnnotatedString(item.sourceUrl))
                                            context.showToast("Link copied")
                                        }) { Text("Copy link") }
                                        TextButton(onClick = {
                                            scope.launch {
                                                withContext(Dispatchers.IO) { db.deleteHistory(item.id) }
                                                items = items.filter { it.id != item.id }
                                            }
                                        }) { Text("Remove") }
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

@Composable
fun SettingsScreen(
    db: DatabaseHelper,
    updateMessage: String?,
    checkingUpdate: Boolean,
    onCheckUpdate: () -> Unit,
    appVersion: String,
    packageName: String,
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit
) {
    val context = LocalContext.current
    var wifiOnly by remember { mutableStateOf(DownloadPrefs.wifiOnly(context)) }
    var showCookieDialog by remember { mutableStateOf(false) }
    var cookiePlatform by remember { mutableStateOf(Platform.YOUTUBE) }
    var cookieText by remember { mutableStateOf("") }
    var cookieVersion by remember { mutableIntStateOf(0) }
    val hasCookies = remember(cookieVersion) { CookieStore.hasAny(context) }
    val statsScope = rememberCoroutineScope()
    var usersCount by remember { mutableStateOf<Long?>(null) }
    var githubDownloads by remember { mutableStateOf<Long?>(null) }
    var myDownloads by remember { mutableStateOf<Int?>(null) }
    val clipboard = LocalClipboardManager.current

    fun copyLatestLog(prefix: String, label: String) {
        statsScope.launch {
            val text = withContext(Dispatchers.IO) { readLatestDownloadsText(context, prefix) }
            if (text != null) {
                withContext(Dispatchers.Main) {
                    clipboard.setText(AnnotatedString(text))
                    context.showToast("$label copied — paste it anywhere")
                }
            } else {
                context.showToast("No $label found on this phone")
            }
        }
    }
    val backupImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            statsScope.launch {
                try {
                    val bytes = withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.readBytes()
                            ?: throw IllegalStateException("Could not read file")
                    }
                    val count = Backup.importBackupBytes(context, bytes)
                    context.showToast("Restored $count downloads from backup")
                } catch (e: Exception) {
                    context.showToast("Import failed: ${e.message ?: "error"}")
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        statsScope.launch {
            val myDeferred = async { runCatching { withContext(Dispatchers.IO) { db.getHistory().size } }.getOrNull() }
            val usersDeferred = async { runCatching { UserStats.userCount(context) }.getOrNull() }
            val downloadsDeferred = async { runCatching { UserStats.githubDownloads() }.getOrNull() }
            myDownloads = myDeferred.await()
            usersCount = usersDeferred.await()
            githubDownloads = downloadsDeferred.await()
        }
    }

    if (showCookieDialog) {
        AlertDialog(
            onDismissRequest = { showCookieDialog = false },
            title = { Text("Import cookies") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Optional: paste cookies from a browser where you're logged in. This can unlock age-restricted or login-walled videos. Stored only on this phone.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    listOf(Platform.YOUTUBE, Platform.TIKTOK, Platform.FACEBOOK).forEach { p ->
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable { cookiePlatform = p },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = cookiePlatform == p, onClick = { cookiePlatform = p })
                            Text(p.label)
                        }
                    }
                    OutlinedTextField(
                        value = cookieText,
                        onValueChange = { cookieText = it },
                        label = { Text("Cookie header or cookies.txt") },
                        minLines = 4,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val count = CookieStore.save(context, cookiePlatform, cookieText)
                    cookieVersion++
                    showCookieDialog = false
                    context.showToast(
                        if (count > 0) "$count cookies saved for ${cookiePlatform.label}"
                        else "No cookies found in that text"
                    )
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { showCookieDialog = false }) { Text("Cancel") }
            }
        )
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Settings", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier.size(56.dp).clip(RoundedCornerShape(16.dp))
                            .background(Color.Black),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_launcher_foreground),
                            contentDescription = "SnapVault icon",
                            tint = Color.Unspecified,
                            modifier = Modifier.size(56.dp)
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("SnapVault", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        Text("Version $appVersion", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            "Owner: SEEKER OF TRUTH",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                Text(
                    "SnapVault is a video downloader and voice-actor toolkit: download YouTube, TikTok and Facebook videos, practice lines with looping and speed/pitch controls, record voice-over, trim and export clips — all on-device, no account needed.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = {
                        runCatching {
                            context.startActivity(
                                android.content.Intent(
                                    android.content.Intent.ACTION_VIEW,
                                    android.net.Uri.parse("https://github.com/wegalad-netizen/snapvault")
                                )
                            )
                        }
                    }) { Text("GitHub") }
                    TextButton(onClick = {
                        runCatching {
                            context.startActivity(
                                android.content.Intent(
                                    android.content.Intent.ACTION_VIEW,
                                    android.net.Uri.parse("https://github.com/wegalad-netizen/snapvault/releases")
                                )
                            )
                        }
                    }) { Text("Releases") }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Appearance", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium)
                val options = listOf(
                    ThemeMode.SYSTEM to "System default",
                    ThemeMode.LIGHT to "Light",
                    ThemeMode.DARK to "Dark"
                )
                options.forEach { (mode, label) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onThemeModeChange(mode) }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = themeMode == mode, onClick = { onThemeModeChange(mode) })
                        Spacer(Modifier.width(8.dp))
                        Text(label, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Stats", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium)
                StatRow("Users", usersCount?.toString() ?: "—")
                StatRow("GitHub downloads", githubDownloads?.toString() ?: "—")
                StatRow("Your downloads", myDownloads?.toString() ?: "—")
                Text(
                    "Users counts unique installs (anonymous, first launch only — no account or personal data).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Downloads", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Wi-Fi only", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            "Pause downloads automatically until Wi-Fi is available.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = wifiOnly,
                        onCheckedChange = { enabled ->
                            wifiOnly = enabled
                            DownloadPrefs.setWifiOnly(context, enabled)
                        }
                    )
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Advanced: cookies", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium)
                Text(
                    "Optional browser cookies can help with age-restricted or login-walled videos. They stay only on this phone and can be cleared anytime.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Button(onClick = {
                    cookieText = ""
                    showCookieDialog = true
                }, modifier = Modifier.fillMaxWidth()) {
                    Text("Import cookies")
                }
                if (hasCookies) {
                    OutlinedButton(
                        onClick = {
                            CookieStore.clearAll(context)
                            cookieVersion++
                            context.showToast("Saved cookies cleared")
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Clear saved cookies", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Updates", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium)
                Text("App version $appVersion", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    "SnapVault checks GitHub Releases and can install new versions right from inside the app.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (!updateMessage.isNullOrBlank()) {
                    Text(updateMessage, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                }
                if (com.vidgrab.app.BuildConfig.UPDATER_ENABLED) {
                    Button(onClick = onCheckUpdate, enabled = !checkingUpdate, modifier = Modifier.fillMaxWidth()) {
                        if (checkingUpdate) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Checking for updates…")
                        } else {
                            Text("Check for updates")
                        }
                    }
                } else {
                    Text(
                        "Automatic updates are handled by F-Droid for this build.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Diagnostics", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium)
                Text(
                    "Copy the latest crash or download-error report and paste it anywhere (e.g. chat). Signed links are redacted in these logs.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { copyLatestLog("vidgrab-crash-", "Crash report") }) {
                        Text("Copy crash report")
                    }
                    OutlinedButton(onClick = { copyLatestLog("vidgrab-download-error-", "Download error") }) {
                        Text("Copy download error")
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Backup & restore", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium)
                Text(
                    "Export your history, projects, notes, bookmarks, presets and settings to a backup file in Downloads/SnapVault. Cookies are never exported.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        statsScope.launch {
                            val name = runCatching { Backup.exportToDownloads(context) }.getOrNull()
                            context.showToast(
                                if (name != null) "Backup saved to Downloads/SnapVault/$name"
                                else "Backup failed"
                            )
                        }
                    }) { Text("Export backup") }
                    OutlinedButton(onClick = {
                        backupImportLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                    }) { Text("Import backup") }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("About downloads", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium)
                Text(
                    "Owner: SEEKER OF TRUTH",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
                Text("• No account needed — just paste a link.", style = MaterialTheme.typography.bodyMedium)
                Text("• YouTube, TikTok and Facebook links are supported.", style = MaterialTheme.typography.bodyMedium)
                Text("• Videos are saved to Movies/SnapVault, audio to Music/SnapVault.", style = MaterialTheme.typography.bodyMedium)
                Text("• Only download content you have the right to save.", style = MaterialTheme.typography.bodyMedium)
            }
        }

        Text(
            "SnapVault $appVersion • $packageName",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.fillMaxWidth()
        )
    }
}
