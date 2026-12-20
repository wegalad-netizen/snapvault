package com.vidgrab.app.download

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Job

class DownloadUiState {
    var active by mutableStateOf(false)
    var progress by mutableStateOf<Float?>(null)
    var message by mutableStateOf("")
    var title by mutableStateOf("")
    var error by mutableStateOf<String?>(null)
    var completedFileName by mutableStateOf<String?>(null)
    var completedUri by mutableStateOf<String?>(null)
    var queuedCount by mutableStateOf(0)
    var paused by mutableStateOf(false)
    @Volatile var job: Job? = null

    fun begin(title: String) {
        active = true
        paused = false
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
