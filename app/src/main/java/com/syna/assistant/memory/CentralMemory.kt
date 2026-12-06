package com.syna.assistant.memory

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Local SQLite Central Memory storing episodic conversation history and semantic long-term facts.
 * Preserves all existing user data across schema upgrades.
 */
class CentralMemory(private val appContext: Context) :
    SQLiteOpenHelper(appContext, "syna_central_memory.db", null, 2) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS memories (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                category TEXT NOT NULL,
                mem_key TEXT NOT NULL UNIQUE,
                mem_value TEXT NOT NULL,
                importance INTEGER DEFAULT 5,
                pinned INTEGER DEFAULT 0,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS messages (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                timestamp INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            runCatching {
                db.execSQL("ALTER TABLE memories ADD COLUMN pinned INTEGER DEFAULT 0")
            }
        }
    }

    /**
     * Corruption recovery that preserves data instead of silently deleting it.
     *
     * `SQLiteOpenHelper.onCorruption` is not part of the public SDK, so recovery
     * is applied where corruption actually surfaces: a read. The corrupt file is
     * copied to a timestamped backup in private storage before it is removed and
     * recreated, so no data is lost irrecoverably.
     *
     * @return true when the database was recovered and the caller may retry.
     */
    private fun recoverFromCorruption(): Boolean {
        return runCatching {
            val dbFile = appContext.getDatabasePath("syna_central_memory.db")
            if (dbFile.exists()) {
                val backup = File(
                    dbFile.parentFile,
                    "syna_central_memory.corrupt.${System.currentTimeMillis()}.db"
                )
                dbFile.copyTo(backup, overwrite = true)
                dbFile.delete()
            }
            close()
            true
        }.getOrDefault(false)
    }

    fun saveFact(category: String, key: String, value: String, importance: Int = 5, pinned: Boolean = false) {
        val cleanKey = key.trim()
        val cleanVal = value.trim()
        if (cleanKey.isEmpty() || cleanVal.isEmpty()) return
        val now = System.currentTimeMillis()
        val cv = ContentValues().apply {
            put("category", category.trim().ifEmpty { "general" })
            put("mem_key", cleanKey)
            put("mem_value", cleanVal)
            put("importance", importance.coerceIn(1, 10))
            put("pinned", if (pinned) 1 else 0)
            put("updated_at", now)
        }
        writableDatabase.insertWithOnConflict("memories", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun searchFacts(query: String = "", limit: Int = 15): JSONArray {
        val result = JSONArray()
        val sql: String
        val args: Array<String>
        if (query.isBlank()) {
            sql = "SELECT category, mem_key, mem_value, importance, pinned, updated_at FROM memories ORDER BY pinned DESC, importance DESC, updated_at DESC LIMIT ?"
            args = arrayOf(limit.toString())
        } else {
            val like = "%${query.trim()}%"
            sql = "SELECT category, mem_key, mem_value, importance, pinned, updated_at FROM memories WHERE mem_key LIKE ? OR mem_value LIKE ? OR category LIKE ? ORDER BY pinned DESC, importance DESC, updated_at DESC LIMIT ?"
            args = arrayOf(like, like, like, limit.toString())
        }
        readableDatabase.rawQuery(sql, args).use { cursor ->
            while (cursor.moveToNext()) {
                result.put(
                    JSONObject().apply {
                        put("category", cursor.getString(0))
                        put("key", cursor.getString(1))
                        put("value", cursor.getString(2))
                        put("importance", cursor.getInt(3))
                        put("pinned", cursor.getInt(4) == 1)
                        put("updatedAt", cursor.getLong(5))
                    }
                )
            }
        }
        return result
    }

    fun deleteFact(key: String): Boolean {
        val deleted = writableDatabase.delete("memories", "mem_key = ?", arrayOf(key.trim()))
        return deleted > 0
    }

    fun clearAllFacts() {
        writableDatabase.delete("memories", null, null)
    }

    fun appendMessage(role: String, content: String) {
        val cv = ContentValues().apply {
            put("role", role)
            put("content", content)
            put("timestamp", System.currentTimeMillis())
        }
        writableDatabase.insert("messages", null, cv)
    }

    fun getRecentMessages(limit: Int = 16): List<Pair<String, String>> {
        return getRecentMessagesWithTimestamps(limit).map { (role, content, _) -> role to content }
    }

    fun getRecentMessagesWithTimestamps(limit: Int = 16): List<Triple<String, String, Long>> {
        val list = mutableListOf<Triple<String, String, Long>>()
        try {
            readableDatabase.rawQuery(
                "SELECT role, content, timestamp FROM messages ORDER BY id DESC LIMIT ?",
                arrayOf(limit.toString())
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    list.add(Triple(cursor.getString(0), cursor.getString(1), cursor.getLong(2)))
                }
            }
        } catch (e: android.database.sqlite.SQLiteDatabaseCorruptException) {
            // Back up the corrupt file, recreate the database, return empty.
            recoverFromCorruption()
            return emptyList()
        }
        return list.reversed()
    }

    fun clearMessages() {
        writableDatabase.delete("messages", null, null)
    }

    fun exportSnapshot(): JSONObject = JSONObject().apply {
        put("version", 2)
        put("exportedAt", System.currentTimeMillis())
        put("facts", searchFacts("", 500))
    }

    fun importSnapshot(snapshot: JSONObject): Int {
        val facts = snapshot.optJSONArray("facts") ?: return 0
        var count = 0
        for (i in 0 until facts.length()) {
            val item = facts.optJSONObject(i) ?: continue
            val key = item.optString("key")
            val value = item.optString("value")
            if (key.isNotBlank() && value.isNotBlank()) {
                saveFact(
                    category = item.optString("category", "general"),
                    key = key,
                    value = value,
                    importance = item.optInt("importance", 5),
                    pinned = item.optBoolean("pinned", false)
                )
                count++
            }
        }
        return count
    }

    /** Read-only health probe; never returns conversation or memory content. */
    fun getDiagnosticsSnapshot(): JSONObject = runCatching {
        val db = readableDatabase
        fun count(table: String): Long = db.rawQuery("SELECT COUNT(*) FROM $table", null).use {
            if (it.moveToFirst()) it.getLong(0) else 0L
        }
        val integrity = db.rawQuery("PRAGMA integrity_check(1)", null).use {
            if (it.moveToFirst()) it.getString(0) else "unknown"
        }
        JSONObject().put("initialization", "PASS").put("databaseVersion", db.version)
            .put("migrationStatus", if (db.version >= 2) "CURRENT" else "OUTDATED")
            .put("readHealth", "PASS").put("writeHealth", "NOT_TESTED")
            .put("memoryRecordCount", count("memories")).put("messageRecordCount", count("messages"))
            .put("integrity", integrity).put("corruptionDetected", integrity != "ok")
            .put("backupRecoveryStatus", "UNKNOWN")
    }.getOrElse { error ->
        JSONObject().put("initialization", "UNKNOWN").put("readHealth", "FAIL")
            .put("errorType", error.javaClass.simpleName)
    }
}
