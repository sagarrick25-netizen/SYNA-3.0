package com.syna.assistant.memory

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

/**
 * Local SQLite Central Memory storing episodic conversation history and semantic long-term facts.
 */
class CentralMemory(context: Context) :
    SQLiteOpenHelper(context, "syna_central_memory.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS memories (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                category TEXT NOT NULL,
                mem_key TEXT NOT NULL UNIQUE,
                mem_value TEXT NOT NULL,
                importance INTEGER DEFAULT 5,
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
        db.execSQL("DROP TABLE IF EXISTS memories")
        db.execSQL("DROP TABLE IF EXISTS messages")
        onCreate(db)
    }

    fun saveFact(category: String, key: String, value: String, importance: Int = 5) {
        val now = System.currentTimeMillis()
        val cv = ContentValues().apply {
            put("category", category.trim().ifEmpty { "general" })
            put("mem_key", key.trim())
            put("mem_value", value.trim())
            put("importance", importance.coerceIn(1, 10))
            put("updated_at", now)
        }
        writableDatabase.insertWithOnConflict("memories", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun searchFacts(query: String = "", limit: Int = 15): JSONArray {
        val result = JSONArray()
        val sql: String
        val args: Array<String>
        if (query.isBlank()) {
            sql = "SELECT category, mem_key, mem_value, importance, updated_at FROM memories ORDER BY importance DESC, updated_at DESC LIMIT ?"
            args = arrayOf(limit.toString())
        } else {
            val like = "%${query.trim()}%"
            sql = "SELECT category, mem_key, mem_value, importance, updated_at FROM memories WHERE mem_key LIKE ? OR mem_value LIKE ? OR category LIKE ? ORDER BY importance DESC, updated_at DESC LIMIT ?"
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
                        put("updatedAt", cursor.getLong(4))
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

    fun appendMessage(role: String, content: String) {
        val cv = ContentValues().apply {
            put("role", role)
            put("content", content)
            put("timestamp", System.currentTimeMillis())
        }
        writableDatabase.insert("messages", null, cv)
    }

    fun getRecentMessages(limit: Int = 16): List<Pair<String, String>> {
        val list = mutableListOf<Pair<String, String>>()
        readableDatabase.rawQuery(
            "SELECT role, content FROM messages ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(cursor.getString(0) to cursor.getString(1))
            }
        }
        return list.reversed()
    }

    fun clearMessages() {
        writableDatabase.delete("messages", null, null)
    }

    fun exportSnapshot(): JSONObject = JSONObject().apply {
        put("exportedAt", System.currentTimeMillis())
        put("facts", searchFacts("", 200))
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
                    item.optString("category", "general"),
                    key,
                    value,
                    item.optInt("importance", 5)
                )
                count++
            }
        }
        return count
    }
}
