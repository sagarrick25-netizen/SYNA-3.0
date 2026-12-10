package com.syna.assistant.memory

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.content.SharedPreferences
import com.syna.assistant.diagnostics.DiagnosticsManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Local SQLite Central Memory storing episodic conversation history and semantic long-term facts.
 * Preserves all existing user data across schema upgrades.
 */
class CentralMemory(
    private val appContext: Context,
    private val diagnostics: DiagnosticsManager? = null
) : SQLiteOpenHelper(appContext, "syna_central_memory.db", null, 3) {

    private val retrievalOrder = "pinned DESC, CASE source_type WHEN 'explicit_correction' THEN 0 WHEN 'explicit_user' THEN 1 WHEN 'assistant_extracted' THEN 2 ELSE 3 END ASC, confidence DESC, importance DESC, updated_at DESC"

    private val memoryPrefs: SharedPreferences =
        appContext.getSharedPreferences("syna_memory_prefs", Context.MODE_PRIVATE)

    var storageBudgetBytes: Long
        get() = MemoryStoragePolicy.clampBudget(memoryPrefs.getLong("storage_budget_bytes", MemoryStoragePolicy.DEFAULT_BUDGET_BYTES))
        set(value) { memoryPrefs.edit().putLong("storage_budget_bytes", MemoryStoragePolicy.clampBudget(value)).apply() }

    override fun onCreate(db: SQLiteDatabase) {
        createMemoriesTable(db)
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
        createRevisionsTable(db)
        createMemoryIndexes(db)
        createFts(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            addColumnIfMissing(db, "memories", "pinned", "INTEGER DEFAULT 0")
        }
        if (oldVersion < 3) {
            addColumnIfMissing(db, "memories", "stable_id", "TEXT")
            addColumnIfMissing(db, "memories", "source_type", "TEXT NOT NULL DEFAULT 'legacy_unknown'")
            addColumnIfMissing(db, "memories", "source_ref", "TEXT NOT NULL DEFAULT ''")
            addColumnIfMissing(db, "memories", "confidence", "REAL NOT NULL DEFAULT 0.5")
            addColumnIfMissing(db, "memories", "created_at", "INTEGER NOT NULL DEFAULT 0")
            addColumnIfMissing(db, "memories", "last_accessed_at", "INTEGER NOT NULL DEFAULT 0")
            db.execSQL("UPDATE memories SET stable_id = 'memory-' || id WHERE stable_id IS NULL OR stable_id = ''")
            db.execSQL("UPDATE memories SET created_at = updated_at WHERE created_at = 0")
            db.execSQL("UPDATE memories SET last_accessed_at = updated_at WHERE last_accessed_at = 0")
            createRevisionsTable(db)
            createMemoryIndexes(db)
            createFts(db)
        }
    }

    private fun createMemoriesTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS memories (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                stable_id TEXT NOT NULL UNIQUE,
                category TEXT NOT NULL,
                mem_key TEXT NOT NULL UNIQUE,
                mem_value TEXT NOT NULL,
                importance INTEGER DEFAULT 5,
                pinned INTEGER DEFAULT 0,
                updated_at INTEGER NOT NULL,
                created_at INTEGER NOT NULL,
                last_accessed_at INTEGER NOT NULL,
                source_type TEXT NOT NULL DEFAULT 'explicit_user',
                source_ref TEXT NOT NULL DEFAULT '',
                confidence REAL NOT NULL DEFAULT 1.0
            )
            """.trimIndent()
        )
    }

    private fun createRevisionsTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS memory_revisions (
                revision_id INTEGER PRIMARY KEY AUTOINCREMENT,
                stable_id TEXT NOT NULL,
                mem_key TEXT NOT NULL,
                old_value TEXT NOT NULL,
                old_source_type TEXT NOT NULL,
                old_confidence REAL NOT NULL,
                changed_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    private fun createMemoryIndexes(db: SQLiteDatabase) {
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_memories_stable_id ON memories(stable_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_memories_category ON memories(category)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_memories_importance_updated ON memories(pinned, importance, updated_at)")
    }

    private fun addColumnIfMissing(db: SQLiteDatabase, table: String, column: String, definition: String) {
        val exists = db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
            val nameIndex = cursor.getColumnIndex("name")
            nameIndex >= 0 && generateSequence { if (cursor.moveToNext()) cursor.getString(nameIndex) else null }
                .any { it.equals(column, ignoreCase = true) }
        }
        if (!exists) db.execSQL("ALTER TABLE $table ADD COLUMN $column $definition")
    }

    private fun createFts(db: SQLiteDatabase) {
        runCatching {
            db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS memories_fts USING fts4(mem_key, mem_value, category)")
            db.execSQL("CREATE TRIGGER IF NOT EXISTS memories_fts_insert AFTER INSERT ON memories BEGIN INSERT INTO memories_fts(rowid, mem_key, mem_value, category) VALUES (new.id, new.mem_key, new.mem_value, new.category); END")
            db.execSQL("CREATE TRIGGER IF NOT EXISTS memories_fts_delete AFTER DELETE ON memories BEGIN DELETE FROM memories_fts WHERE rowid = old.id; END")
            db.execSQL("CREATE TRIGGER IF NOT EXISTS memories_fts_update AFTER UPDATE OF mem_key, mem_value, category ON memories BEGIN DELETE FROM memories_fts WHERE rowid = old.id; INSERT INTO memories_fts(rowid, mem_key, mem_value, category) VALUES (new.id, new.mem_key, new.mem_value, new.category); END")
            db.execSQL("DELETE FROM memories_fts")
            db.execSQL("INSERT INTO memories_fts(rowid, mem_key, mem_value, category) SELECT id, mem_key, mem_value, category FROM memories")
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

    private val writeLock = Any()

    fun saveFact(
        category: String,
        key: String,
        value: String,
        importance: Int = 5,
        pinned: Boolean = false,
        sourceType: String = "explicit_user",
        sourceRef: String = "",
        confidence: Double = 1.0
    ): Boolean {
        val cleanKey = key.trim()
        val cleanVal = value.trim()
        if (cleanKey.isEmpty() || cleanVal.isEmpty()) return false
        if (MemoryStoragePolicy.appearsToContainSecret("$cleanKey\n$cleanVal")) {
            reportMemoryIssue("MemorySecretRejected", "A memory write resembling a credential was rejected.")
            return false
        }
        val now = System.currentTimeMillis()
        return runCatching {
            synchronized(writeLock) {
                val db = writableDatabase
                db.beginTransaction()
                var committed = false
                try {
                    var existingId: Long? = null
                    var stableId: String? = null
                    var createdAt = now
                    var previousValue: String? = null
                    var previousSource = "legacy_unknown"
                    var previousConfidence = 0.5
                    db.rawQuery(
                        "SELECT id, stable_id, created_at, mem_value, source_type, confidence FROM memories WHERE mem_key = ?",
                        arrayOf(cleanKey)
                    ).use { cursor ->
                        if (cursor.moveToFirst()) {
                            existingId = cursor.getLong(0)
                            stableId = cursor.getString(1)
                            createdAt = cursor.getLong(2).takeIf { it > 0L } ?: now
                            previousValue = cursor.getString(3)
                            previousSource = cursor.getString(4)
                            previousConfidence = cursor.getDouble(5)
                        }
                    }
                    val consolidation = if (existingId == null) MemoryConsolidationPolicy.Decision.REPLACE else
                        MemoryConsolidationPolicy.decide(
                            previousSource, previousConfidence, previousValue.orEmpty(),
                            sourceType.trim().ifEmpty { "unverified" }, confidence.coerceIn(0.0, 1.0), cleanVal
                        )
                    if (consolidation != MemoryConsolidationPolicy.Decision.REPLACE) {
                        // Duplicate writes are idempotent. Lower-priority conflicting evidence
                        // cannot replace an explicit user fact or correction.
                        db.setTransactionSuccessful()
                        committed = true
                        return@synchronized true
                    }
                    val revisionBytes = if (existingId != null && previousValue != cleanVal) previousValue.orEmpty().length * 2L + 4_096L else 0L
                    val growthEstimate = if (existingId == null) (cleanKey.length + cleanVal.length) * 4L + 8_192L
                        else maxOf(0L, cleanVal.length.toLong() - previousValue.orEmpty().length) * 4L + revisionBytes + 8_192L
                    val hasBudget = durableStorageBytes() <= storageBudgetBytes - growthEstimate
                    if (hasBudget && existingId != null && previousValue != cleanVal) {
                        db.execSQL(
                            "INSERT INTO memory_revisions(stable_id, mem_key, old_value, old_source_type, old_confidence, changed_at) VALUES (?, ?, ?, ?, ?, ?)",
                            arrayOf(stableId ?: "memory-$existingId", cleanKey, previousValue.orEmpty(), previousSource, previousConfidence, now)
                        )
                    }
                    val values = ContentValues().apply {
                        put("stable_id", stableId ?: UUID.randomUUID().toString())
                        put("category", category.trim().ifEmpty { "general" })
                        put("mem_key", cleanKey)
                        put("mem_value", cleanVal)
                        put("importance", importance.coerceIn(1, 10))
                        put("pinned", if (pinned) 1 else 0)
                        put("updated_at", now)
                        put("created_at", createdAt)
                        put("last_accessed_at", now)
                        put("source_type", sourceType.trim().ifEmpty { "unverified" }.take(40))
                        put("source_ref", sourceRef.trim().take(200))
                        put("confidence", confidence.coerceIn(0.0, 1.0))
                    }
                    if (hasBudget) {
                        if (existingId == null) db.insertOrThrow("memories", null, values)
                        else db.update("memories", values, "mem_key = ?", arrayOf(cleanKey))
                        if (durableStorageBytes() <= storageBudgetBytes) {
                            db.setTransactionSuccessful()
                            committed = true
                        }
                    }
                } finally {
                    db.endTransaction()
                }
                if (!committed) reportMemoryIssue("MemoryBudgetReached", "Memory write was not committed because the local storage budget would be exceeded.")
                committed
            }
        }.getOrElse { error ->
            reportMemoryIssue("MemoryWriteFailed", "Local memory write failed (${error.javaClass.simpleName}).")
            false
        }
    }

    fun searchFacts(query: String = "", limit: Int = 15): JSONArray {
        val result = JSONArray()
        val max = limit.coerceIn(1, 5_000)
        val db = runCatching { readableDatabase }.getOrElse { error ->
            reportMemoryIssue("MemoryReadFailed", "Local memory read failed (${error.javaClass.simpleName}).")
            return result
        }
        val match = MemoryStoragePolicy.ftsMatchExpression(query)
        val useFts = query.isNotBlank() && match != null && tableExists(db, "memories_fts")
        val selection = when {
            query.isBlank() -> "SELECT id, stable_id, category, mem_key, mem_value, importance, pinned, updated_at, created_at, last_accessed_at, source_type, source_ref, confidence FROM memories ORDER BY $retrievalOrder LIMIT ?"
            useFts -> "SELECT m.id, m.stable_id, m.category, m.mem_key, m.mem_value, m.importance, m.pinned, m.updated_at, m.created_at, m.last_accessed_at, m.source_type, m.source_ref, m.confidence FROM memories_fts f JOIN memories m ON m.id = f.rowid WHERE memories_fts MATCH ? ORDER BY m.pinned DESC, CASE m.source_type WHEN 'explicit_correction' THEN 0 WHEN 'explicit_user' THEN 1 WHEN 'assistant_extracted' THEN 2 ELSE 3 END ASC, m.confidence DESC, m.importance DESC, m.updated_at DESC LIMIT ?"
            else -> "SELECT id, stable_id, category, mem_key, mem_value, importance, pinned, updated_at, created_at, last_accessed_at, source_type, source_ref, confidence FROM memories WHERE mem_key LIKE ? OR mem_value LIKE ? OR category LIKE ? ORDER BY $retrievalOrder LIMIT ?"
        }
        val args = when {
            query.isBlank() -> arrayOf(max.toString())
            useFts -> arrayOf(match!!, max.toString())
            else -> {
                val like = "%${query.trim()}%"
                arrayOf(like, like, like, max.toString())
            }
        }
        val accessedIds = mutableListOf<Long>()
        try {
            db.rawQuery(selection, args).use { cursor ->
                while (cursor.moveToNext()) {
                    accessedIds.add(cursor.getLong(0))
                    result.put(JSONObject().apply {
                        put("id", cursor.getLong(0))
                        put("stableId", cursor.getString(1))
                        put("category", cursor.getString(2))
                        put("key", cursor.getString(3))
                        put("value", cursor.getString(4))
                        put("importance", cursor.getInt(5))
                        put("pinned", cursor.getInt(6) == 1)
                        put("updatedAt", cursor.getLong(7))
                        put("createdAt", cursor.getLong(8))
                        put("lastAccessedAt", cursor.getLong(9))
                        put("sourceType", cursor.getString(10))
                        put("sourceRef", cursor.getString(11))
                        put("confidence", cursor.getDouble(12))
                    })
                }
            }
            val accessValues = ContentValues().apply { put("last_accessed_at", System.currentTimeMillis()) }
            accessedIds.forEach { db.update("memories", accessValues, "id = ?", arrayOf(it.toString())) }
        } catch (e: Exception) {
            reportMemoryIssue("MemorySearchFailed", "Memory search failed (${e.javaClass.simpleName}); fallback to bounded text search.")
            if (useFts) return searchFactsLike(db, query, max)
        }
        return result
    }

    private fun searchFactsLike(db: SQLiteDatabase, query: String, limit: Int): JSONArray = JSONArray().also { result ->
        val like = "%${query.trim()}%"
        runCatching {
            db.rawQuery("SELECT id, stable_id, category, mem_key, mem_value, importance, pinned, updated_at, created_at, last_accessed_at, source_type, source_ref, confidence FROM memories WHERE mem_key LIKE ? OR mem_value LIKE ? OR category LIKE ? ORDER BY $retrievalOrder LIMIT ?", arrayOf(like, like, like, limit.toString())).use { cursor ->
                while (cursor.moveToNext()) result.put(JSONObject().apply {
                    put("id", cursor.getLong(0)); put("stableId", cursor.getString(1)); put("category", cursor.getString(2))
                    put("key", cursor.getString(3)); put("value", cursor.getString(4)); put("importance", cursor.getInt(5))
                    put("pinned", cursor.getInt(6) == 1); put("updatedAt", cursor.getLong(7)); put("createdAt", cursor.getLong(8))
                    put("lastAccessedAt", cursor.getLong(9)); put("sourceType", cursor.getString(10)); put("sourceRef", cursor.getString(11))
                    put("confidence", cursor.getDouble(12))
                })
            }
        }.onFailure { reportMemoryIssue("MemorySearchFailed", "Fallback text search failed (${it.javaClass.simpleName}).") }
    }

    private fun tableExists(db: SQLiteDatabase, table: String): Boolean = runCatching {
        db.rawQuery("SELECT 1 FROM sqlite_master WHERE type IN ('table','view') AND name = ?", arrayOf(table)).use { it.moveToFirst() }
    }.getOrDefault(false)

    /** Durable DB plus SQLite sidecars; private speech/chat contents are never returned. */
    private fun databaseStorageBytes(): Long {
        val base = appContext.getDatabasePath("syna_central_memory.db")
        return listOf(base, File(base.path + "-wal"), File(base.path + "-shm"), File(base.path + "-journal"))
            .sumOf { if (it.isFile) it.length() else 0L }
    }

    private fun durableStorageBytes(): Long {
        val base = appContext.getDatabasePath("syna_central_memory.db")
        return listOf(base, File(base.path + "-wal"), File(base.path + "-shm"))
            .sumOf { if (it.isFile) it.length() else 0L }
    }

    private fun reportMemoryIssue(type: String, message: String) {
        runCatching {
            diagnostics?.recordError(type, message, "CentralMemory", category = "WARNING", severity = "WARNING")
        }
    }

    internal fun recordConsolidationFailure(error: Throwable) {
        reportMemoryIssue("MemoryConsolidationFailed", "Memory extraction or persistence failed (${error.javaClass.simpleName}).")
    }

    /** Bounded retention pass; only old, low-confidence, unpinned, unreferenced records qualify. */
    fun cleanupLowValueRecords(maxRecords: Int = 20): Int {
        val max = maxRecords.coerceIn(1, 100)
        val now = System.currentTimeMillis()
        var removed = 0
        val db = runCatching { writableDatabase }.getOrElse {
            reportMemoryIssue("MemoryCleanupFailed", "Memory retention cleanup could not open the local database.")
            return 0
        }
        val completed = runCatching {
            synchronized(writeLock) {
                db.beginTransaction()
                try {
                    val rows = mutableListOf<RetentionRow>()
                    db.rawQuery(
                        "SELECT id, stable_id, category, mem_key, mem_value, importance, pinned, updated_at, last_accessed_at, source_type, source_ref, confidence FROM memories WHERE pinned = 0 AND importance <= 2 AND confidence <= 0.5 AND source_ref = '' AND source_type IN ('legacy_unknown','unverified','imported_unverified') ORDER BY last_accessed_at ASC, updated_at ASC LIMIT 500",
                        null
                    ).use { cursor ->
                        while (cursor.moveToNext()) {
                            val row = RetentionRow(cursor.getLong(0), cursor.getString(1), cursor.getString(2), cursor.getString(3),
                                cursor.getString(4), cursor.getInt(5), cursor.getInt(6) == 1, cursor.getLong(7), cursor.getLong(8),
                                cursor.getString(9), cursor.getString(10), cursor.getDouble(11))
                            rows += row
                        }
                    }

                    // Remove structurally/semantically duplicate low-value rows first, keeping the
                    // most important/recent record. Source references must match to avoid merging
                    // independent evidence; archive each removed value in the existing revisions table.
                    val rowsById = rows.associateBy { it.id }
                    val candidates = rows.map { row -> MemoryRetentionPolicy.Candidate(
                        row.id, row.category, row.key, row.value, row.importance, row.sourceType,
                        row.sourceRef, row.updatedAt, row.lastAccessedAt, row.pinned, row.confidence, row.stableId
                    ) }
                    val toRemove = MemoryRetentionPolicy.planRemoval(candidates, now, max).mapNotNull { rowsById[it.id] }
                    toRemove.forEach { row ->
                        db.execSQL(
                            "INSERT INTO memory_revisions(stable_id, mem_key, old_value, old_source_type, old_confidence, changed_at) VALUES (?, ?, ?, ?, ?, ?)",
                            arrayOf(row.stableId, row.key, row.value, row.sourceType, row.confidence, now)
                        )
                        removed += db.delete("memories", "id = ?", arrayOf(row.id.toString()))
                    }
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }

                // VACUUM runs only on this caller's worker context (cleanup is scheduled off the UI)
                // and only after a bounded deletion batch, never inside a transaction.
                if (removed > 0 && databaseStorageBytes() > storageBudgetBytes) {
                    runCatching { db.execSQL("VACUUM") }.onFailure {
                        reportMemoryIssue("MemoryCompactionFailed", "Memory rows were archived, but SQLite file compaction failed (${it.javaClass.simpleName}).")
                    }
                }
            }
        }
        if (completed.isFailure) {
            reportMemoryIssue("MemoryCleanupFailed", "Memory retention cleanup failed (${completed.exceptionOrNull()?.javaClass?.simpleName ?: "database error"}).")
            return 0
        }
        if (removed > 0) {
            runCatching {
                diagnostics?.recordEvent("EVENT", "INFO", "CentralMemory", "MemoryRetentionCleanup", "A bounded low-value memory cleanup completed", metadata = JSONObject().put("removedRecords", removed).put("storageBytes", databaseStorageBytes()).toString())
            }
        }
        return removed
    }

    private data class RetentionRow(
        val id: Long, val stableId: String, val category: String, val key: String, val value: String,
        val importance: Int, val pinned: Boolean, val updatedAt: Long, val lastAccessedAt: Long,
        val sourceType: String, val sourceRef: String, val confidence: Double
    )

    fun getStorageSnapshot(): JSONObject = runCatching {
        val bytes = databaseStorageBytes()
        val budget = storageBudgetBytes
        JSONObject()
            .put("status", if (bytes <= budget) "PASS" else "WARNING")
            .put("storageBytes", bytes)
            .put("storageBudgetBytes", budget)
            .put("utilizationPercent", if (budget > 0L) (bytes * 100.0 / budget).coerceAtMost(1000.0) else 0.0)
            .put("memoryRecordCount", countRows(readableDatabase, "memories"))
            .put("messageRecordCount", countRows(readableDatabase, "messages"))
            .put("databaseVersion", readableDatabase.version)
            .put("ftsAvailable", tableExists(readableDatabase, "memories_fts"))
    }.getOrElse {
        JSONObject().put("status", "UNKNOWN").put("storageError", it.javaClass.simpleName)
    }

    private fun countRows(db: SQLiteDatabase, table: String): Long =
        db.rawQuery("SELECT COUNT(*) FROM $table", null).use { if (it.moveToFirst()) it.getLong(0) else 0L }

    fun deleteFact(key: String): Boolean {
        return runCatching {
            synchronized(writeLock) {
                val db = writableDatabase
                db.beginTransaction()
                val deleted = try {
                    val count = db.delete("memories", "mem_key = ?", arrayOf(key.trim()))
                    db.delete("memory_revisions", "mem_key = ?", arrayOf(key.trim()))
                    db.setTransactionSuccessful()
                    count
                } finally { db.endTransaction() }
                deleted > 0
            }
        }.getOrElse { reportMemoryIssue("MemoryDeleteFailed", "Memory deletion failed (${it.javaClass.simpleName})."); false }
    }

    fun clearAllFacts() {
        runCatching {
            synchronized(writeLock) {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    db.delete("memories", null, null)
                    db.delete("memory_revisions", null, null)
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            }
        }.onFailure { reportMemoryIssue("MemoryClearFailed", "Clearing memories failed (${it.javaClass.simpleName}).") }
    }

    fun appendMessage(role: String, content: String): Boolean {
        if (MemoryStoragePolicy.appearsToContainSecret(content)) {
            reportMemoryIssue("ChatSecretPersistenceRejected", "A chat-history write resembling a credential was not persisted.")
            return false
        }
        return runCatching {
            synchronized(writeLock) {
                val db = writableDatabase
                db.beginTransaction()
                var committed = false
                try {
                    val cv = ContentValues().apply {
                        put("role", role.take(20))
                        put("content", content)
                        put("timestamp", System.currentTimeMillis())
                    }
                    db.insertOrThrow("messages", null, cv)
                    if (durableStorageBytes() <= storageBudgetBytes) {
                        db.setTransactionSuccessful()
                        committed = true
                    }
                } finally { db.endTransaction() }
                if (!committed) reportMemoryIssue("MemoryBudgetReached", "Chat-history write was not committed because the local storage budget would be exceeded.")
                committed
            }
        }.getOrElse { reportMemoryIssue("MemoryWriteFailed", "Chat-history write failed (${it.javaClass.simpleName})."); false }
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
        runCatching { writableDatabase.delete("messages", null, null) }
            .onFailure { reportMemoryIssue("ChatHistoryClearFailed", "Clearing chat history failed (${it.javaClass.simpleName}).") }
    }

    fun exportSnapshot(): JSONObject = JSONObject().apply {
        put("version", 3)
        put("exportedAt", System.currentTimeMillis())
        put("facts", searchFacts("", 5_000))
    }

    fun importSnapshot(snapshot: JSONObject): Int {
        val facts = snapshot.optJSONArray("facts") ?: return 0
        var count = 0
        for (i in 0 until facts.length()) {
            val item = facts.optJSONObject(i) ?: continue
            val key = item.optString("key")
            val value = item.optString("value")
            if (key.isNotBlank() && value.isNotBlank()) {
                val saved = saveFact(
                    category = item.optString("category", "general"),
                    key = key,
                    value = value,
                    importance = item.optInt("importance", 5),
                    pinned = item.optBoolean("pinned", false),
                    sourceType = item.optString("sourceType", "imported_unverified"),
                    sourceRef = item.optString("sourceRef", ""),
                    confidence = item.optDouble("confidence", 0.5)
                )
                if (saved) count++
            }
        }
        return count
    }

    /** Read-only health probe; never returns conversation or memory content. */
    fun getDiagnosticsSnapshot(): JSONObject = runCatching {
        val db = readableDatabase
        fun count(table: String): Long = countRows(db, table)
        val integrity = db.rawQuery("PRAGMA integrity_check(1)", null).use {
            if (it.moveToFirst()) it.getString(0) else "unknown"
        }
        JSONObject().put("initialization", "PASS").put("databaseVersion", db.version)
            .put("migrationStatus", if (db.version >= 3) "CURRENT" else "OUTDATED")
            .put("readHealth", "PASS").put("writeHealth", "NOT_TESTED")
            .put("memoryRecordCount", count("memories")).put("messageRecordCount", count("messages"))
            .put("integrity", integrity).put("corruptionDetected", integrity != "ok")
            .put("backupRecoveryStatus", "UNKNOWN")
            .put("storageBytes", databaseStorageBytes()).put("storageBudgetBytes", storageBudgetBytes)
            .put("ftsAvailable", tableExists(db, "memories_fts"))
    }.getOrElse { error ->
        JSONObject().put("initialization", "UNKNOWN").put("readHealth", "FAIL")
            .put("errorType", error.javaClass.simpleName)
    }
}
