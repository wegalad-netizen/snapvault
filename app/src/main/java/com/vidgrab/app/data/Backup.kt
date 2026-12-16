package com.vidgrab.app.data

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Local backup/restore of app data (history, projects/notes/favorites, bookmarks,
 * takes list, presets, settings flags). Cookies are deliberately NOT exported
 * (they are encrypted with a device key and cannot move to another phone).
 * Take audio files themselves are not included — only their index.
 */
object Backup {

    fun historyToJson(entries: List<HistoryItem>): String {
        val arr = JSONArray()
        for (e in entries) {
            val o = JSONObject()
                .put("platform", e.platform.name)
                .put("title", e.title)
                .put("sourceUrl", e.sourceUrl)
                .put("formatLabel", e.formatLabel)
                .put("fileName", e.fileName)
                .put("downloadedAt", e.downloadedAt)
            e.fileUri?.let { o.put("fileUri", it) }
            e.thumbnailUrl?.let { o.put("thumbnailUrl", it) }
            arr.put(o)
        }
        return arr.toString()
    }

    fun historyFromJson(json: String): List<HistoryItem> {
        val arr = JSONArray(json)
        val result = mutableListOf<HistoryItem>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val platform = runCatching { Platform.valueOf(o.optString("platform")) }
                .getOrDefault(Platform.UNKNOWN)
            result.add(
                HistoryItem(
                    platform = platform,
                    title = o.optString("title").ifBlank { "video" },
                    sourceUrl = o.optString("sourceUrl"),
                    formatLabel = o.optString("formatLabel"),
                    fileName = o.optString("fileName"),
                    fileUri = o.optString("fileUri").takeIf { it.isNotBlank() },
                    thumbnailUrl = o.optString("thumbnailUrl").takeIf { it.isNotBlank() },
                    downloadedAt = o.optLong("downloadedAt", System.currentTimeMillis())
                )
            )
        }
        return result
    }

    private fun prefsMapJson(context: Context, prefsName: String): JSONObject {
        val all = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE).all
        val obj = JSONObject()
        for ((k, v) in all) {
            if (v is String) obj.put(k, v)
        }
        return obj
    }

    private fun restorePrefsMap(context: Context, prefsName: String, obj: JSONObject?) {
        if (obj == null) return
        val editor = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            editor.putString(k, obj.optString(k))
        }
        editor.apply()
    }

    suspend fun exportToDownloads(context: Context): String? = withContext(Dispatchers.IO) {
        try {
            val db = DatabaseHelper(context)
            val history = db.getHistory()
            val root = JSONObject()
                .put("version", 1)
                .put("exportedAt", System.currentTimeMillis())
                .put("history", JSONArray(historyToJson(history)))
                .put("libraryMeta", prefsMapJson(context, "library_meta"))
                .put("bookmarks", prefsMapJson(context, "practice_bookmarks"))
                .put("takes", prefsMapJson(context, "practice_takes"))
                .put("scripts", prefsMapJson(context, "teleprompter_scripts"))
            val presets = JSONArray()
            for (p in VoicePresets.load(context)) {
                presets.put(JSONObject().put("name", p.name).put("speed", p.speed.toDouble()).put("pitch", p.pitch.toDouble()))
            }
            root.put("presets", presets)
            root.put(
                "settings", JSONObject()
                    .put("wifiOnly", DownloadPrefs.wifiOnly(context))
                    .put("waAutoSave", StatusPrefs.autoSave(context))
            )

            val body = root.toString()
            val displayName = "snapvault-backup-${System.currentTimeMillis()}.zip"
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DOWNLOADS}/SnapVault"
                )
            }
            val uri = context.contentResolver.insert(
                MediaStore.Files.getContentUri("external"), values
            ) ?: return@withContext null
            context.contentResolver.openOutputStream(uri)?.use { out ->
                ZipOutputStream(out).use { zip ->
                    zip.putNextEntry(ZipEntry("backup.json"))
                    zip.write(body.toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                    // Include recorded take audio files so takes restore on a new phone.
                    val takesObj = root.optJSONObject("takes")
                    if (takesObj != null) {
                        val usedNames = mutableSetOf<String>()
                        val keys = takesObj.keys()
                        while (keys.hasNext()) {
                            val raw = takesObj.optString(keys.next())
                            runCatching {
                                val arr = JSONArray(raw)
                                for (i in 0 until arr.length()) {
                                    val path = arr.optJSONObject(i)?.optString("path") ?: continue
                                    val f = File(path)
                                    if (!f.exists()) continue
                                    var entryName = f.name
                                    if (!usedNames.add(entryName)) entryName = "take_${usedNames.size}_${f.name}"
                                    zip.putNextEntry(ZipEntry("takes/$entryName"))
                                    f.inputStream().use { it.copyTo(zip) }
                                    zip.closeEntry()
                                }
                            }
                        }
                    }
                }
            } ?: return@withContext null
            displayName
        } catch (e: Exception) {
            null
        }
    }

    suspend fun importBackup(context: Context, json: String): Int = withContext(Dispatchers.IO) {
        val root = JSONObject(json)
        val db = DatabaseHelper(context)
        db.clearHistory()
        var count = 0
        val historyArr = root.optJSONArray("history")
        if (historyArr != null) {
            for (item in historyFromJson(historyArr.toString())) {
                db.addHistory(item)
                count++
            }
        }
        restorePrefsMap(context, "library_meta", root.optJSONObject("libraryMeta"))
        restorePrefsMap(context, "practice_bookmarks", root.optJSONObject("bookmarks"))
        restorePrefsMap(context, "practice_takes", root.optJSONObject("takes"))
        restorePrefsMap(context, "teleprompter_scripts", root.optJSONObject("scripts"))

        root.optJSONArray("presets")?.let { arr ->
            val presets = mutableListOf<VoicePreset>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                presets.add(
                    VoicePreset(
                        o.optString("name"),
                        o.optDouble("speed", 1.0).toFloat(),
                        o.optDouble("pitch", 1.0).toFloat()
                    )
                )
            }
            VoicePresets.save(context, presets)
        }

        root.optJSONObject("settings")?.let { s ->
            if (s.has("wifiOnly")) DownloadPrefs.setWifiOnly(context, s.optBoolean("wifiOnly"))
            if (s.has("waAutoSave")) StatusPrefs.setAutoSave(context, s.optBoolean("waAutoSave"))
        }
        if (StatusPrefs.autoSave(context)) {
            runCatching { com.vidgrab.app.ui.StatusAutoSave.schedule(context) }
        }
        count
    }

    /** Imports a backup from raw bytes: either the zip format (with take files) or legacy plain JSON. */
    suspend fun importBackupBytes(context: Context, bytes: ByteArray): Int = withContext(Dispatchers.IO) {
        val isZip = bytes.size >= 2 && bytes[0] == 80.toByte() && bytes[1] == 75.toByte()
        if (!isZip) {
            return@withContext importBackup(context, bytes.toString(Charsets.UTF_8))
        }
        var jsonText: String? = null
        val restoredByName = mutableMapOf<String, File>()
        ZipInputStream(bytes.inputStream()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val entryName = entry.name
                if (entryName == "backup.json") {
                    jsonText = zip.readBytes().toString(Charsets.UTF_8)
                } else if (entryName.startsWith("takes/")) {
                    val outFile = File(
                        context.applicationContext.filesDir,
                        "restored_takes/${entryName.removePrefix("takes/")}"
                    )
                    outFile.parentFile?.mkdirs()
                    outFile.outputStream().use { out -> zip.copyTo(out) }
                    restoredByName[outFile.name] = outFile
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        val parsed = jsonText ?: throw IOException("backup.json missing in zip")
        val count = importBackup(context, parsed)
        // Remap restored takes to their new file paths.
        val prefs = context.applicationContext.getSharedPreferences("practice_takes", Context.MODE_PRIVATE)
        for ((key, value) in prefs.all) {
            val raw = value as? String ?: continue
            runCatching {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val restored = restoredByName[File(obj.optString("path")).name]
                    if (restored != null) obj.put("path", restored.absolutePath)
                }
                prefs.edit().putString(key, arr.toString()).apply()
            }
        }
        count
    }
}
