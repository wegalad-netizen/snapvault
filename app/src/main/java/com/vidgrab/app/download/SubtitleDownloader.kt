package com.vidgrab.app.download

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import com.vidgrab.app.data.CookieStore
import com.vidgrab.app.data.SubtitleStore
import com.vidgrab.app.data.SubtitleTrack
import com.vidgrab.app.data.VideoInfo
import com.vidgrab.app.data.sanitizeFileName
import com.vidgrab.app.network.Net
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

object SubtitleDownloader {

    /** Downloads the track as .srt, stores a copy for in-app practice, and exports one to Downloads/SnapVault. */
    suspend fun download(context: Context, info: VideoInfo, track: SubtitleTrack): String =
        withContext(Dispatchers.IO) {
            val url = track.baseUrl + if (track.baseUrl.contains("?")) "&fmt=srt" else "?fmt=srt"
            val headers = mutableMapOf("User-Agent" to Net.DESKTOP_UA)
            CookieStore.get(context, info.platform)?.let { headers["Cookie"] = it }
            val (_, body) = Net.getText(url, headers)
            if (body.isBlank() || !body.contains("-->")) {
                throw IOException("Subtitle download returned no readable SRT data")
            }

            val local = SubtitleStore.localFileForSource(context, info.sourceUrl)
            local.parentFile?.mkdirs()
            local.writeText(body)
            SubtitleStore.putBySource(context, info.sourceUrl, local.absolutePath)

            // Visible export in Downloads/SnapVault (best-effort).
            runCatching {
                val values = ContentValues().apply {
                    put(
                        MediaStore.MediaColumns.DISPLAY_NAME,
                        "${sanitizeFileName(info.title)}.${track.languageCode}.srt"
                    )
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/x-subrip")
                    put(
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        "${Environment.DIRECTORY_DOWNLOADS}/SnapVault"
                    )
                }
                val uri = context.contentResolver.insert(
                    MediaStore.Files.getContentUri("external"), values
                )
                if (uri != null) {
                    try {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(body.toByteArray(Charsets.UTF_8))
                        } ?: throw IOException("Could not open subtitle output stream")
                    } catch (e: Exception) {
                        runCatching { context.contentResolver.delete(uri, null, null) }
                        throw e
                    }
                }
            }
            local.absolutePath
        }
}
