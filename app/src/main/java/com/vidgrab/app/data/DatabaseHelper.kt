package com.vidgrab.app.data

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.security.MessageDigest
import java.security.SecureRandom

class DatabaseHelper(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE users (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                username TEXT UNIQUE NOT NULL,
                pass_hash TEXT NOT NULL,
                salt TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE history (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                username TEXT NOT NULL,
                platform TEXT NOT NULL,
                title TEXT NOT NULL,
                source_url TEXT NOT NULL,
                format_label TEXT NOT NULL,
                file_name TEXT NOT NULL,
                file_uri TEXT,
                thumbnail_url TEXT,
                downloaded_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS users")
        db.execSQL("DROP TABLE IF EXISTS history")
        onCreate(db)
    }

    /** Returns null on success, or an error message. */
    fun register(username: String, password: String): String? {
        val name = username.trim()
        if (name.length < 3) return "Username must be at least 3 characters"
        if (password.length < 6) return "Password must be at least 6 characters"
        if (userExists(name)) return "That username is already taken"
        val saltBytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val saltHex = saltBytes.toHex()
        val hashHex = hashPassword(password, saltBytes)
        val values = ContentValues().apply {
            put("username", name)
            put("pass_hash", hashHex)
            put("salt", saltHex)
            put("created_at", System.currentTimeMillis())
        }
        val rowId = writableDatabase.insert("users", null, values)
        return if (rowId == -1L) "Could not create account, please try again" else null
    }

    fun login(username: String, password: String): Boolean {
        val name = username.trim()
        readableDatabase.query(
            "users",
            arrayOf("pass_hash", "salt"),
            "username = ?",
            arrayOf(name),
            null, null, null
        ).use { c ->
            if (!c.moveToFirst()) return false
            val expected = c.getString(0) ?: return false
            val saltHex = c.getString(1) ?: return false
            val actual = hashPassword(password, saltHex.fromHex())
            return MessageDigest.isEqual(
                expected.toByteArray(Charsets.UTF_8),
                actual.toByteArray(Charsets.UTF_8)
            )
        }
    }

    private fun userExists(username: String): Boolean {
        readableDatabase.query(
            "users", arrayOf("id"), "username = ?", arrayOf(username), null, null, null
        ).use { return it.count > 0 }
    }

    fun addHistory(item: HistoryItem): Long {
        val values = ContentValues().apply {
            put("username", item.username)
            put("platform", item.platform.name)
            put("title", item.title)
            put("source_url", item.sourceUrl)
            put("format_label", item.formatLabel)
            put("file_name", item.fileName)
            put("file_uri", item.fileUri)
            put("thumbnail_url", item.thumbnailUrl)
            put("downloaded_at", item.downloadedAt)
        }
        return writableDatabase.insert("history", null, values)
    }

    fun getHistory(username: String): List<HistoryItem> {
        val result = mutableListOf<HistoryItem>()
        readableDatabase.query(
            "history", HISTORY_COLUMNS, "username = ?", arrayOf(username),
            null, null, "downloaded_at DESC"
        ).use { c ->
            while (c.moveToNext()) result.add(rowToHistory(c))
        }
        return result
    }

    fun deleteHistory(id: Long) {
        writableDatabase.delete("history", "id = ?", arrayOf(id.toString()))
    }

    fun clearHistory(username: String) {
        writableDatabase.delete("history", "username = ?", arrayOf(username))
    }

    private fun rowToHistory(c: android.database.Cursor): HistoryItem {
        val platform = runCatching {
            Platform.valueOf(c.getString(c.getColumnIndexOrThrow("platform")))
        }.getOrDefault(Platform.UNKNOWN)
        return HistoryItem(
            id = c.getLong(c.getColumnIndexOrThrow("id")),
            username = c.getString(c.getColumnIndexOrThrow("username")),
            platform = platform,
            title = c.getString(c.getColumnIndexOrThrow("title")) ?: "Untitled",
            sourceUrl = c.getString(c.getColumnIndexOrThrow("source_url")) ?: "",
            formatLabel = c.getString(c.getColumnIndexOrThrow("format_label")) ?: "",
            fileName = c.getString(c.getColumnIndexOrThrow("file_name")) ?: "",
            fileUri = c.getString(c.getColumnIndexOrThrow("file_uri")),
            thumbnailUrl = c.getString(c.getColumnIndexOrThrow("thumbnail_url")),
            downloadedAt = c.getLong(c.getColumnIndexOrThrow("downloaded_at"))
        )
    }

    companion object {
        private const val DB_NAME = "vidgrab.db"
        private const val DB_VERSION = 1
        private val HISTORY_COLUMNS = arrayOf(
            "id", "username", "platform", "title", "source_url",
            "format_label", "file_name", "file_uri", "thumbnail_url", "downloaded_at"
        )

        fun hashPassword(password: String, salt: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256")
            var data = salt + password.toByteArray(Charsets.UTF_8)
            repeat(10_000) { data = digest.digest(data) }
            return data.toHex()
        }
    }
}

private fun ByteArray.toHex(): String =
    joinToString("") { "%02x".format(it.toInt() and 0xFF) }

private fun String.fromHex(): ByteArray {
    if (length % 2 != 0) return ByteArray(0)
    return ByteArray(length / 2) { i ->
        val hi = Character.digit(this[2 * i], 16)
        val lo = Character.digit(this[2 * i + 1], 16)
        ((hi shl 4) + lo).toByte()
    }
}

object SessionManager {
    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences("vidgrab_session", Context.MODE_PRIVATE)

    fun getUser(context: Context): String? =
        prefs(context).getString(KEY_USER, null)

    fun setUser(context: Context, username: String) {
        prefs(context).edit().putString(KEY_USER, username).apply()
    }

    fun clear(context: Context) {
        prefs(context).edit().remove(KEY_USER).apply()
    }

    private const val KEY_USER = "session_user"
}
