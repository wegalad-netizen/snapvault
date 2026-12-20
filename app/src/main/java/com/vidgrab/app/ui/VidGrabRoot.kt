package com.vidgrab.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.vidgrab.app.CrashReporter
import com.vidgrab.app.VidGrabApp
import com.vidgrab.app.download.DownloadHub
import com.vidgrab.app.data.DatabaseHelper
import com.vidgrab.app.update.Updater
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class UpdateUiState {
    var checking by mutableStateOf(false)
    var available by mutableStateOf<Updater.Release?>(null)
    var showUpdateDialog by mutableStateOf(false)
    var downloading by mutableStateOf(false)
    var progress by mutableStateOf<Float?>(null)
    var downloadedFile by mutableStateOf<File?>(null)
    var showInstallDialog by mutableStateOf(false)
    var message by mutableStateOf<String?>(null)
    var job: Job? = null
}

@Composable
fun VidGrabRoot(
    incomingUrl: String?,
    onIncomingUrlConsumed: () -> Unit,
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit
) {
    val context = LocalContext.current
    val db = remember { DatabaseHelper(context) }
    var tab by remember { mutableStateOf(0) }
    var playingUri by remember { mutableStateOf<String?>(null) }
    var playingTitle by remember { mutableStateOf("") }
    var playingSourceUrl by remember { mutableStateOf<String?>(null) }
    var playingAudioUri by remember { mutableStateOf<String?>(null) }
    var playingAudioTitle by remember { mutableStateOf("") }
    var editingFile by remember { mutableStateOf<LibraryFile?>(null) }
    var historyRefresh by remember { mutableIntStateOf(0) }
    val downloadState = DownloadHub.state
    val updateState = remember { UpdateUiState() }
    var crashReport by remember { mutableStateOf<String?>(null) }
    val clipboard = LocalClipboardManager.current
    val app = context.applicationContext as VidGrabApp
    val appVersion = remember { Updater.localVersion(context) }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    fun checkForUpdates(manual: Boolean) {
        if (updateState.checking) return
        updateState.checking = true
        if (manual) updateState.message = null
        val launchingScope = app.appScope
        launchingScope.launch {
            try {
                val release = Updater.checkLatest(context)
                when {
                    release == null -> {
                        if (manual) updateState.message = "No releases found yet on GitHub."
                    }
                    Updater.isNewer(release.tagName, appVersion) -> {
                        updateState.available = release
                        updateState.showUpdateDialog = true
                        updateState.message = "Version ${release.tagName} is available."
                    }
                    manual -> {
                        updateState.message = "You're up to date (version $appVersion)."
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (manual) {
                    updateState.message = "Couldn't check for updates: ${friendlyError(e)}"
                }
            } finally {
                updateState.checking = false
            }
        }
    }

    fun startUpdateDownload() {
        val release = updateState.available ?: return
        updateState.showUpdateDialog = false
        updateState.downloading = true
        updateState.progress = null
        val launchingScope = app.appScope
        updateState.job = launchingScope.launch {
            try {
                val file = Updater.downloadApk(context, release) { p ->
                    updateState.progress = p
                }
                updateState.downloadedFile = file
                updateState.downloading = false
                updateState.showInstallDialog = true
                updateState.message = "Update ${release.tagName} downloaded."
            } catch (e: CancellationException) {
                updateState.downloading = false
                updateState.message = "Update download cancelled."
            } catch (e: Exception) {
                updateState.downloading = false
                updateState.message = "Update download failed: ${friendlyError(e)}"
            }
        }
    }

    fun installDownloadedUpdate() {
        val file = updateState.downloadedFile ?: return
        if (!Updater.canInstall(context)) {
            context.showToast("Allow installs for SnapVault, then tap Install again")
            Updater.install(context, file) // opens the permission screen
            return
        }
        updateState.showInstallDialog = false
        Updater.install(context, file)
    }

    // Silent update check once per launch.
    LaunchedEffect(Unit) {
        DownloadHub.restore(context)
        checkForUpdates(manual = false)
        val report = withContext(Dispatchers.IO) { CrashReporter.readReport(context) }
        if (!report.isNullOrBlank()) crashReport = report
    }

    // The service invokes this from an IO thread; hop to Main and clear it on dispose.
    val finishedScope = rememberCoroutineScope()
    DisposableEffect(Unit) {
        DownloadHub.onFinished = {
            finishedScope.launch { historyRefresh++ }
        }
        onDispose { DownloadHub.onFinished = null }
    }

    if (updateState.showUpdateDialog && updateState.available != null) {
        val release = updateState.available!!
        AlertDialog(
            onDismissRequest = { updateState.showUpdateDialog = false },
            title = { Text("Update available") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text("SnapVault ${release.tagName} is available (you have $appVersion).")
                    if (release.notes.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        Text(release.notes)
                    }
                }
            },
            confirmButton = {
                Button(onClick = { startUpdateDownload() }) { Text("Update now") }
            },
            dismissButton = {
                TextButton(onClick = { updateState.showUpdateDialog = false }) { Text("Later") }
            }
        )
    }

    if (updateState.downloading) {
        AlertDialog(
            onDismissRequest = { },
            title = { Text("Downloading update…") },
            text = {
                Column {
                    val p = updateState.progress
                    if (p != null) {
                        LinearProgressIndicator(progress = { p.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.height(8.dp))
                        Text("${(p * 100).toInt()}% downloaded")
                    } else {
                        CircularProgressIndicator()
                        Spacer(Modifier.height(8.dp))
                        Text("Downloading the new APK…")
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { updateState.job?.cancel() }) { Text("Cancel") }
            }
        )
    }

    if (updateState.showInstallDialog && updateState.downloadedFile != null) {
        AlertDialog(
            onDismissRequest = { updateState.showInstallDialog = false },
            title = { Text("Install update") },
            text = {
                Text(
                    if (Updater.canInstall(context)) {
                        "The new version is downloaded. Tap Install to update SnapVault."
                    } else {
                        "Android needs your permission to install apps from SnapVault. Tap Install, allow it, then tap Install again."
                    }
                )
            },
            confirmButton = {
                Button(onClick = { installDownloadedUpdate() }) { Text("Install") }
            },
            dismissButton = {
                TextButton(onClick = { updateState.showInstallDialog = false }) { Text("Later") }
            }
        )
    }

    if (crashReport != null) {
        val reportText = crashReport!!
        AlertDialog(
            onDismissRequest = { crashReport = null },
            title = { Text("Last crash report") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        "SnapVault crashed last time. Please copy this report and send it in the chat so it can be fixed:",
                        style = androidx.compose.material3.MaterialTheme.typography.bodySmall
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(reportText.take(6000), style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                Button(onClick = {
                    clipboard.setText(AnnotatedString(reportText))
                    context.showToast("Crash report copied — paste it in the chat")
                }) { Text("Copy report") }
            },
            dismissButton = {
                TextButton(onClick = {
                    CrashReporter.clearReport(context)
                    crashReport = null
                }) { Text("Clear & close") }
            }
        )
    }

    Scaffold(
        bottomBar = {
            if (playingUri == null && playingAudioUri == null && editingFile == null) {
            NavigationBar {
                NavigationBarItem(
                    selected = tab == 0,
                    onClick = { tab = 0 },
                    icon = { Icon(Icons.Filled.Download, contentDescription = "Download") },
                    label = { Text("Download") }
                )
                NavigationBarItem(
                    selected = tab == 1,
                    onClick = { tab = 1 },
                    icon = { Icon(Icons.Filled.VideoLibrary, contentDescription = "Library") },
                    label = { Text("Library") }
                )
                NavigationBarItem(
                    selected = tab == 2,
                    onClick = { tab = 2 },
                    icon = { Icon(Icons.Filled.Chat, contentDescription = "WhatsApp Status") },
                    label = { Text("Status") }
                )
                NavigationBarItem(
                    selected = tab == 3,
                    onClick = { tab = 3 },
                    icon = { Icon(Icons.Filled.History, contentDescription = "History") },
                    label = { Text("History") }
                )
                NavigationBarItem(
                    selected = tab == 4,
                    onClick = { tab = 4 },
                    icon = { Icon(Icons.Filled.Settings, contentDescription = "Settings") },
                    label = { Text("Settings") }
                )
            }
            }
        }
    ) { padding ->
        val activePlayerUri = playingUri
        val activeEditingFile = editingFile
        if (activePlayerUri != null) {
            PlayerScreen(
                uriString = activePlayerUri,
                title = playingTitle,
                sourceUrl = playingSourceUrl,
                onBack = { playingUri = null }
            )
        } else if (playingAudioUri != null) {
            AudioPlayerScreen(
                uriString = playingAudioUri!!,
                title = playingAudioTitle,
                onBack = { playingAudioUri = null }
            )
        } else if (activeEditingFile != null) {
            EditorScreen(
                fileUri = activeEditingFile.uri,
                title = activeEditingFile.name,
                onBack = { editingFile = null }
            )
        } else {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            when (tab) {
                0 -> DownloadScreen(
                    db = db,
                    state = downloadState,
                    initialUrl = incomingUrl,
                    onHistoryChanged = { historyRefresh++ },
                    onInitialUrlConsumed = onIncomingUrlConsumed
                )
                1 -> LibraryScreen(
                    onPlay = { file ->
                        if (file.isAudio) {
                            playingAudioUri = file.uri
                            playingAudioTitle = file.name
                        } else {
                            playingUri = file.uri
                            playingTitle = file.name
                            playingSourceUrl = null
                        }
                    },
                    onEdit = { file -> editingFile = file }
                )
                2 -> StatusScreen()
                3 -> HistoryScreen(
                    db = db,
                    refreshTick = historyRefresh,
                    onPlayVideo = { uri, title, source ->
                        playingUri = uri
                        playingTitle = title
                        playingSourceUrl = source
                    },
                    onPlayAudio = { uri, title ->
                        playingAudioUri = uri
                        playingAudioTitle = title
                    }
                )
                else -> SettingsScreen(
                    db = db,
                    updateMessage = updateState.message,
                    checkingUpdate = updateState.checking,
                    onCheckUpdate = { checkForUpdates(manual = true) },
                    appVersion = appVersion,
                    packageName = context.packageName,
                    themeMode = themeMode,
                    onThemeModeChange = onThemeModeChange
                )
            }
        }
        }
    }
}
