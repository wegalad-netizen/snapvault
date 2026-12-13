package com.vidgrab.app.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

fun sha256Hex(text: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}

fun practiceKey(uri: String): String = sha256Hex(uri).take(24)

data class Bookmark(val positionMs: Long, val label: String)

object BookmarkStore {
    private const val PREFS = "practice_bookmarks"

    fun load(context: Context, fileUri: String): List<Bookmark> {
        val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(practiceKey(fileUri), null) ?: return emptyList()
        val result = mutableListOf<Bookmark>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                result.add(Bookmark(o.optLong("pos"), o.optString("label")))
            }
        }
        return result.sortedBy { it.positionMs }
    }

    fun save(context: Context, fileUri: String, bookmarks: List<Bookmark>) {
        val arr = JSONArray()
        for (b in bookmarks.sortedBy { it.positionMs }) {
            arr.put(JSONObject().put("pos", b.positionMs).put("label", b.label))
        }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(practiceKey(fileUri), arr.toString()).apply()
    }
}

data class TakeMeta(val path: String, val name: String, val createdAt: Long)

object TakeStore {
    private const val PREFS = "practice_takes"

    fun load(context: Context, fileUri: String): List<TakeMeta> {
        val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(practiceKey(fileUri), null) ?: return emptyList()
        val result = mutableListOf<TakeMeta>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                result.add(TakeMeta(o.optString("path"), o.optString("name"), o.optLong("created")))
            }
        }
        return result.filter { File(it.path).exists() }
    }

    fun save(context: Context, fileUri: String, takes: List<TakeMeta>) {
        val arr = JSONArray()
        for (t in takes) {
            arr.put(JSONObject().put("path", t.path).put("name", t.name).put("created", t.createdAt))
        }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(practiceKey(fileUri), arr.toString()).apply()
    }

    fun add(context: Context, fileUri: String, take: TakeMeta): List<TakeMeta> {
        val updated = load(context, fileUri) + take
        save(context, fileUri, updated)
        return updated
    }

    fun remove(context: Context, fileUri: String, path: String): List<TakeMeta> {
        runCatching { File(path).delete() }
        val updated = load(context, fileUri).filter { it.path != path }
        save(context, fileUri, updated)
        return updated
    }
}

data class LibraryMeta(
    val project: String = "",
    val notes: String = "",
    val favorite: Boolean = false
)

object LibraryMetaStore {
    private const val PREFS = "library_meta"

    fun loadAll(context: Context, uris: List<String>): Map<String, LibraryMeta> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val result = mutableMapOf<String, LibraryMeta>()
        for (uri in uris) {
            val raw = prefs.getString("meta_" + practiceKey(uri), null) ?: continue
            runCatching {
                val o = JSONObject(raw)
                result[uri] = LibraryMeta(
                    project = o.optString("project"),
                    notes = o.optString("notes"),
                    favorite = o.optBoolean("favorite", false)
                )
            }
        }
        return result
    }

    fun save(context: Context, uri: String, meta: LibraryMeta) {
        val obj = JSONObject()
            .put("project", meta.project)
            .put("notes", meta.notes)
            .put("favorite", meta.favorite)
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString("meta_" + practiceKey(uri), obj.toString()).apply()
    }
}

/** Maps a video's canonical source URL to its downloaded .srt file (in app files). */
object SubtitleStore {
    private const val PREFS = "subtitle_map"

    fun localFileForSource(context: Context, sourceUrl: String): File {
        val dir = File(context.applicationContext.filesDir, "subtitles").apply { mkdirs() }
        return File(dir, sha256Hex(sourceUrl) + ".srt")
    }

    fun putBySource(context: Context, sourceUrl: String, path: String) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString("src_" + practiceKey(sourceUrl), path).apply()
    }

    fun pathForSource(context: Context, sourceUrl: String?): String? {
        if (sourceUrl.isNullOrBlank()) return null
        val local = localFileForSource(context, sourceUrl)
        if (local.exists()) return local.absolutePath
        return context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("src_" + practiceKey(sourceUrl), null)
    }
}
