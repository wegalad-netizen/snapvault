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

data class TakeMeta(
    val path: String,
    val name: String,
    val createdAt: Long,
    val favorite: Boolean = false,
    val startOffsetMs: Long = 0L
)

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
                result.add(TakeMeta(o.optString("path"), o.optString("name"), o.optLong("created"), o.optBoolean("favorite", false), o.optLong("startOffsetMs", 0L)))
            }
        }
        return result.filter { File(it.path).exists() }
    }

    fun save(context: Context, fileUri: String, takes: List<TakeMeta>) {
        val arr = JSONArray()
        for (t in takes) {
            arr.put(JSONObject().put("path", t.path).put("name", t.name).put("created", t.createdAt).put("favorite", t.favorite).put("startOffsetMs", t.startOffsetMs))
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

data class VoicePreset(val name: String, val speed: Float, val pitch: Float)

object VoicePresets {
    private const val PREFS = "voice_presets"
    private const val KEY = "list"

    fun load(context: Context): List<VoicePreset> {
        val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, null) ?: return emptyList()
        val result = mutableListOf<VoicePreset>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                result.add(VoicePreset(o.optString("name"), o.optDouble("speed", 1.0).toFloat(), o.optDouble("pitch", 1.0).toFloat()))
            }
        }
        return result
    }

    fun save(context: Context, presets: List<VoicePreset>) {
        val arr = JSONArray()
        for (p in presets) {
            arr.put(JSONObject().put("name", p.name).put("speed", p.speed.toDouble()).put("pitch", p.pitch.toDouble()))
        }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, arr.toString()).apply()
    }

    fun add(context: Context, preset: VoicePreset): List<VoicePreset> {
        val updated = load(context).filter { it.name != preset.name } + preset
        save(context, updated)
        return updated
    }

    fun remove(context: Context, name: String): List<VoicePreset> {
        val updated = load(context).filter { it.name != name }
        save(context, updated)
        return updated
    }
}

object PeaksStore {
    private const val PREFS = "waveform_peaks"

    fun load(context: Context, fileUri: String): List<Float>? {
        val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(practiceKey(fileUri), null) ?: return null
        val result = mutableListOf<Float>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) result.add(arr.optDouble(i, 0.0).toFloat())
        }
        return result.takeIf { it.isNotEmpty() }
    }

    fun save(context: Context, fileUri: String, peaks: List<Float>) {
        val arr = JSONArray()
        for (p in peaks) arr.put(p.toDouble())
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(practiceKey(fileUri), arr.toString()).apply()
    }
}

object ScriptStore {
    private const val PREFS = "teleprompter_scripts"

    fun load(context: Context, fileUri: String): String =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(practiceKey(fileUri), "") ?: ""

    fun save(context: Context, fileUri: String, script: String) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(practiceKey(fileUri), script).apply()
    }

    fun clear(context: Context, fileUri: String) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(practiceKey(fileUri)).apply()
    }

    fun fontScale(context: Context, fileUri: String): Float =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getFloat("font_" + practiceKey(fileUri), 1f)

    fun saveFontScale(context: Context, fileUri: String, scale: Float) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putFloat("font_" + practiceKey(fileUri), scale).apply()
    }
}

data class EditorPreset(
    val name: String,
    val brightness: Float = 0f,
    val contrast: Float = 1f,
    val saturation: Float = 1f,
    val warmth: Float = 0f,
    val origGain: Float = 1f,
    val voiceGain: Float = 1f,
    val rotation: Int = 0,
    val speed: Float = 1f,
    val transitions: Boolean = true
)

object EditorPresets {
    private const val PREFS = "editor_presets"
    private const val KEY = "list"

    fun load(context: Context): List<EditorPreset> {
        val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, null) ?: return emptyList()
        val result = mutableListOf<EditorPreset>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                result.add(
                    EditorPreset(
                        name = o.optString("name"),
                        brightness = o.optDouble("brightness", 0.0).toFloat(),
                        contrast = o.optDouble("contrast", 1.0).toFloat(),
                        saturation = o.optDouble("saturation", 1.0).toFloat(),
                        warmth = o.optDouble("warmth", 0.0).toFloat(),
                        origGain = o.optDouble("origGain", 1.0).toFloat(),
                        voiceGain = o.optDouble("voiceGain", 1.0).toFloat(),
                        rotation = o.optInt("rotation", 0),
                        speed = o.optDouble("speed", 1.0).toFloat(),
                        transitions = o.optBoolean("transitions", true)
                    )
                )
            }
        }
        return result
    }

    fun save(context: Context, presets: List<EditorPreset>) {
        val arr = JSONArray()
        for (p in presets) {
            arr.put(
                JSONObject()
                    .put("name", p.name)
                    .put("brightness", p.brightness.toDouble())
                    .put("contrast", p.contrast.toDouble())
                    .put("saturation", p.saturation.toDouble())
                    .put("warmth", p.warmth.toDouble())
                    .put("origGain", p.origGain.toDouble())
                    .put("voiceGain", p.voiceGain.toDouble())
                    .put("rotation", p.rotation)
                    .put("speed", p.speed.toDouble())
                    .put("transitions", p.transitions)
            )
        }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, arr.toString()).apply()
    }

    fun add(context: Context, preset: EditorPreset): List<EditorPreset> {
        val updated = load(context).filter { it.name != preset.name } + preset
        save(context, updated)
        return updated
    }

    fun remove(context: Context, name: String): List<EditorPreset> {
        val updated = load(context).filter { it.name != name }
        save(context, updated)
        return updated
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
