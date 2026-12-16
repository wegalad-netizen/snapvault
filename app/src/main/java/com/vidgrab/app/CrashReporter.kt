package com.vidgrab.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File

object CrashReporter {

    private const val FILE_NAME = "vidgrab-crash.txt"

    fun install(context: Context) {
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                writeReport(appContext, throwable)
            } catch (_: Exception) {
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    /** Removes paths/query strings from URLs so signed download links never land in log files. */
    fun redactUrls(text: String): String =
        Regex("""(https?://[^/\s"']+)(/\S*)?""").replace(text) { m -> m.groupValues[1] + "/…" }

    private fun writeReport(context: Context, throwable: Throwable) {
        val report = redactUrls(buildString {
            append("SnapVault crash report\n")
            append("Time: ${java.util.Date()}\n")
            append("Version: ${runCatching {
                context.packageManager.getPackageInfo(context.packageName, 0).versionName
            }.getOrNull()}\n\n")
            append(throwable.stackTraceToString())
        })

        // 1) App-specific external files (always writable).
        try {
            context.getExternalFilesDir(null)?.let { dir ->
                File(dir, FILE_NAME).appendText(report + "\n\n---\n\n")
            }
        } catch (_: Exception) {
        }

        // 2) Visible Downloads copy via MediaStore (no permission needed on API 29+).
        try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "vidgrab-crash-${System.currentTimeMillis()}.txt")
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val uri: Uri? = context.contentResolver.insert(
                MediaStore.Files.getContentUri("external"), values
            )
            if (uri != null) {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(report.toByteArray(Charsets.UTF_8))
                }
            }
        } catch (_: Exception) {
        }
    }

    fun externalCrashFile(context: Context): File? =
        context.getExternalFilesDir(null)?.let { File(it, FILE_NAME) }

    fun readReport(context: Context): String? {
        val file = externalCrashFile(context) ?: return null
        if (!file.exists() || file.length() == 0L) return null
        return runCatching { file.readText() }.getOrNull()
    }

    fun clearReport(context: Context) {
        runCatching { externalCrashFile(context)?.delete() }
    }
}
