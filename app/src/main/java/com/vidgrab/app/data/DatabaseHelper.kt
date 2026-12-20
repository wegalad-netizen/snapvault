package com.vidgrab.app.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class DatabaseHelper(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE history (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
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
        // Never drop user history on a schema bump: add missing columns in place.
        db.execSQL("DROP TABLE IF EXISTS users")
        val columns = mutableSetOf<String>()
        db.rawQuery("PRAGMA table_info(history)", null).use { c ->
            while (c.moveToNext()) columns.add(c.getString(1))
        }
        if (columns.isEmpty()) {
            onCreate(db)
            return
        }
        if ("thumbnail_url" !in columns) {
            db.execSQL("ALTER TABLE history ADD COLUMN thumbnail_url TEXT")
        }
    }

    private fun historyValues(item: HistoryItem): ContentValues = ContentValues().apply {
        put("platform", item.platform.name)
        put("title", item.title)
        put("source_url", item.sourceUrl)
        put("format_label", item.formatLabel)
        put("file_name", item.fileName)
        put("file_uri", item.fileUri)
        put("thumbnail_url", item.thumbnailUrl)
        put("downloaded_at", item.downloadedAt)
    }

    fun addHistory(item: HistoryItem): Long {
        return writableDatabase.insert("history", null, historyValues(item))
    }

    /** Atomically replaces the whole history (backup restore); returns rows written. */
    fun replaceHistory(items: List<HistoryItem>): Int {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("history", null, null)
            var count = 0
            for (item in items) {
                if (db.insert("history", null, historyValues(item)) >= 0) count++
            }
            db.setTransactionSuccessful()
            return count
        } finally {
            db.endTransaction()
        }
    }

    fun getHistory(): List<HistoryItem> {
        val result = mutableListOf<HistoryItem>()
        readableDatabase.query(
            "history", HISTORY_COLUMNS, null, null,
            null, null, "downloaded_at DESC"
        ).use { c ->
            while (c.moveToNext()) result.add(rowToHistory(c))
        }
        return result
    }

    fun deleteHistory(id: Long) {
        writableDatabase.delete("history", "id = ?", arrayOf(id.toString()))
    }

    fun clearHistory() {
        writableDatabase.delete("history", null, null)
    }

    private fun rowToHistory(c: android.database.Cursor): HistoryItem {
        val platform = runCatching {
            Platform.valueOf(c.getString(c.getColumnIndexOrThrow("platform")))
        }.getOrDefault(Platform.UNKNOWN)
        return HistoryItem(
            id = c.getLong(c.getColumnIndexOrThrow("id")),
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
        private const val DB_VERSION = 2
        private val HISTORY_COLUMNS = arrayOf(
            "id", "platform", "title", "source_url",
            "format_label", "file_name", "file_uri", "thumbnail_url", "downloaded_at"
        )
    }
}
