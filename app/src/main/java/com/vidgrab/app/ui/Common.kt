package com.vidgrab.app.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.vidgrab.app.network.Net
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

fun Context.showToast(message: String) {
    if (Looper.myLooper() == Looper.getMainLooper()) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    } else {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }
}

@Composable
fun ThumbnailImage(url: String?, modifier: Modifier = Modifier, heightDp: Int = 180) {
    val context = LocalContext.current
    if (url.isNullOrBlank()) {
        androidx.compose.foundation.layout.Box(
            modifier = modifier.height(heightDp.dp)
        )
        return
    }
    AsyncImage(
        model = ImageRequest.Builder(context)
            .data(url)
            .addHeader("User-Agent", Net.BROWSER_UA)
            .crossfade(true)
            .build(),
        contentDescription = "Video thumbnail",
        contentScale = ContentScale.Crop,
        modifier = modifier.height(heightDp.dp)
    )
}

fun openDownloadedFile(context: Context, uriString: String) {
    val uri = android.net.Uri.parse(uriString)
    val type = context.contentResolver.getType(uri) ?: "video/*"
    val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
        setDataAndType(uri, type)
        addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    try {
        context.startActivity(intent)
    } catch (e: Exception) {
        context.showToast("No app found to open this file")
    }
}

fun formatDate(millis: Long): String =
    SimpleDateFormat("MMM d, yyyy • HH:mm", Locale.US).format(Date(millis))

fun friendlyError(e: Throwable): String {
    val msg = e.message?.trim().orEmpty()
    return when {
        msg.isNotBlank() -> msg.lineSequence().firstOrNull()?.take(300) ?: "Something went wrong"
        else -> "Something went wrong. Please try again."
    }
}
