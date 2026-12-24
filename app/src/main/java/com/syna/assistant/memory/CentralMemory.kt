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
) : SQLiteOpenHelper(appContext, "syna_central_memory.db", null, 8) {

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
        createPhase3Tables(db)
        upgradeUnifiedLearning(db)
        upgradeDatasetLifecycle(db)
        upgradeContentOptimization(db)
        upgradeStructuredMemory(db)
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
        if (oldVersion < 4) createPhase3Tables(db)
        if (oldVersion < 5) upgradeUnifiedLearning(db)
        if (oldVersion < 6) upgradeDatasetLifecycle(db)
        if (oldVersion < 7) upgradeContentOptimization(db)
        if (oldVersion < 8) upgradeStructuredMemory(db)
    }

    /**
     * Safe incremental migration for structured memory families, contradiction
     * metadata, confirmation/decay fields and correction feedback linkage.
     */
    private fun upgradeStructuredMemory(db: SQLiteDatabase) {
        addColumnIfMissing(db, "memories", "memory_type", "TEXT NOT NULL DEFAULT 'semantic'")
        addColumnIfMissing(db, "memories", "entities", "TEXT NOT NULL DEFAULT '[]'")
        addColumnIfMissing(db, "memories", "last_confirmed_at", "INTEGER NOT NULL DEFAULT 0")
        addColumnIfMissing(db, "memories", "confirmation_count", "INTEGER NOT NULL DEFAULT 1")
        addColumnIfMissing(db, "memories", "valid_from", "INTEGER NOT NULL DEFAULT 0")
        addColumnIfMissing(db, "memories", "valid_until", "INTEGER NOT NULL DEFAULT 0")
        addColumnIfMissing(db, "memories", "superseded_by", "TEXT NOT NULL DEFAULT ''")
        addColumnIfMissing(db, "memories", "supersedes_id", "TEXT NOT NULL DEFAULT ''")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_memories_type ON memories(memory_type)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_memories_confirmed ON memories(last_confirmed_at)")
        db.execSQL("UPDATE memories SET last_confirmed_at=updated_at WHERE last_confirmed_at=0")
        db.execSQL("UPDATE memories SET valid_from=created_at WHERE valid_from=0")
        db.execSQL("UPDATE memories SET memory_type='negative' WHERE category='negative' OR mem_key LIKE 'negative_%' OR mem_key LIKE 'exclude_%'")
        db.execSQL("UPDATE memories SET memory_type='procedural' WHERE category IN ('procedure','workflow','instruction') OR mem_key LIKE 'procedure_%' OR mem_key LIKE 'recurring_instruction_%'")
        db.execSQL("UPDATE memories SET memory_type='episodic' WHERE category IN ('episode','event') OR mem_key LIKE 'episode_%'")
        addColumnIfMissing(db, "memory_revisions", "old_stable_id", "TEXT NOT NULL DEFAULT ''")
        addColumnIfMissing(db, "memory_revisions", "old_category", "TEXT NOT NULL DEFAULT ''")
        addColumnIfMissing(db, "memory_revisions", "old_memory_type", "TEXT NOT NULL DEFAULT 'semantic'")
        addColumnIfMissing(db, "memory_revisions", "old_verification_status", "TEXT NOT NULL DEFAULT 'unknown'")
        addColumnIfMissing(db, "memory_revisions", "superseded_by", "TEXT NOT NULL DEFAULT ''")
        addColumnIfMissing(db, "memory_revisions", "revision_status", "TEXT NOT NULL DEFAULT 'superseded'")
        addColumnIfMissing(db, "memory_revisions", "reason", "TEXT NOT NULL DEFAULT ''")
        addColumnIfMissing(db, "learning_review", "repeat_count", "INTEGER NOT NULL DEFAULT 1")
        addColumnIfMissing(db, "learning_review", "last_seen_at", "INTEGER NOT NULL DEFAULT 0")
        addColumnIfMissing(db, "learning_review", "linked_memory_id", "TEXT NOT NULL DEFAULT ''")
        db.execSQL("UPDATE learning_review SET last_seen_at=created_at WHERE last_seen_at=0")
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS memory_conflicts (
                conflict_id TEXT PRIMARY KEY,
                mem_key TEXT NOT NULL,
                existing_stable_id TEXT NOT NULL,
                existing_value TEXT NOT NULL,
                existing_source TEXT NOT NULL,
                existing_confidence REAL NOT NULL,
                incoming_value TEXT NOT NULL,
                incoming_source TEXT NOT NULL,
                incoming_ref TEXT NOT NULL,
                incoming_confidence REAL NOT NULL,
                status TEXT NOT NULL DEFAULT 'needs_review',
                created_at INTEGER NOT NULL,
                resolved_at INTEGER NOT NULL DEFAULT 0,
                resolution TEXT NOT NULL DEFAULT ''
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS index_memory_conflicts_status ON memory_conflicts(status, created_at)")
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS correction_feedback (
                feedback_id TEXT PRIMARY KEY,
                request_id TEXT NOT NULL DEFAULT '',
                target_type TEXT NOT NULL DEFAULT 'answer',
                target_id TEXT NOT NULL DEFAULT '',
                target_memory_id TEXT NOT NULL DEFAULT '',
                query_hash TEXT NOT NULL DEFAULT '',
                signal TEXT NOT NULL DEFAULT '',
                feedback_kind TEXT NOT NULL,
                correction_text TEXT NOT NULL DEFAULT '',
                extracted_key TEXT NOT NULL DEFAULT '',
                extracted_value TEXT NOT NULL DEFAULT '',
                confidence REAL NOT NULL DEFAULT 0,
                review_candidate_id TEXT NOT NULL DEFAULT '',
                status TEXT NOT NULL DEFAULT 'needs_context',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                repeat_count INTEGER NOT NULL DEFAULT 1
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS index_correction_feedback_status ON correction_feedback(status, created_at)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_correction_feedback_signature ON correction_feedback(extracted_key, extracted_value, feedback_kind)")
    }

    private fun createPhase3Tables(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS memory_vectors (stable_id TEXT PRIMARY KEY, vector BLOB NOT NULL, dimensions INTEGER NOT NULL, updated_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS learning_review (stable_id TEXT PRIMARY KEY, category TEXT NOT NULL, mem_key TEXT NOT NULL, mem_value TEXT NOT NULL, source_type TEXT NOT NULL, source_ref TEXT NOT NULL, confidence REAL NOT NULL, importance INTEGER NOT NULL, status TEXT NOT NULL DEFAULT 'pending', created_at INTEGER NOT NULL, reviewed_at INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_learning_review_status ON learning_review(status, created_at)")
        db.execSQL("CREATE TABLE IF NOT EXISTS working_datasets (stable_id TEXT PRIMARY KEY, name TEXT NOT NULL, mime_type TEXT NOT NULL, content BLOB NOT NULL, sha256 TEXT NOT NULL, created_at INTEGER NOT NULL, archive_at INTEGER NOT NULL, expires_at INTEGER NOT NULL, status TEXT NOT NULL, destination TEXT NOT NULL DEFAULT 'google_drive', remote_id TEXT NOT NULL DEFAULT '', attempts INTEGER NOT NULL DEFAULT 0, last_error TEXT NOT NULL DEFAULT '', metadata TEXT NOT NULL DEFAULT '{}', verified_at INTEGER NOT NULL DEFAULT 0, local_deleted_at INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_datasets_due ON working_datasets(status, expires_at)")
        // Internal search cache for permanent-memory query results; rebuildable and separate from Drive retrieval cache.
        db.execSQL("CREATE TABLE IF NOT EXISTS retrieval_cache (cache_key TEXT PRIMARY KEY, payload BLOB NOT NULL, source_dataset TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL, expires_at INTEGER NOT NULL, last_accessed_at INTEGER NOT NULL DEFAULT 0, access_count INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_retrieval_cache_expiry ON retrieval_cache(expires_at)")
        // Separate 3-day temporary local cache for verified Google Drive archive downloads.
        db.execSQL("CREATE TABLE IF NOT EXISTS cloud_retrieval_cache (remote_reference TEXT PRIMARY KEY, dataset_id TEXT NOT NULL, name TEXT NOT NULL, mime_type TEXT NOT NULL, payload BLOB NOT NULL, sha256 TEXT NOT NULL, cached_at INTEGER NOT NULL, expires_at INTEGER NOT NULL, last_accessed_at INTEGER NOT NULL DEFAULT 0, access_count INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_cloud_retrieval_cache_expiry ON cloud_retrieval_cache(expires_at)")
        db.execSQL("CREATE TABLE IF NOT EXISTS archive_history (stable_id TEXT PRIMARY KEY, name TEXT NOT NULL, destination TEXT NOT NULL, remote_id TEXT NOT NULL, content_sha256 TEXT NOT NULL, archived_at INTEGER NOT NULL, verified INTEGER NOT NULL)")
    }

    private fun upgradeDatasetLifecycle(db: SQLiteDatabase) {
        addColumnIfMissing(db, "working_datasets", "verified_at", "INTEGER NOT NULL DEFAULT 0")
        addColumnIfMissing(db, "working_datasets", "local_deleted_at", "INTEGER NOT NULL DEFAULT 0")
        db.execSQL("CREATE TABLE IF NOT EXISTS cloud_retrieval_cache (remote_reference TEXT PRIMARY KEY, dataset_id TEXT NOT NULL, name TEXT NOT NULL, mime_type TEXT NOT NULL, payload BLOB NOT NULL, sha256 TEXT NOT NULL, cached_at INTEGER NOT NULL, expires_at INTEGER NOT NULL, last_accessed_at INTEGER NOT NULL DEFAULT 0, access_count INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_cloud_retrieval_cache_expiry ON cloud_retrieval_cache(expires_at)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_datasets_status_created ON working_datasets(status, created_at)")
        // Legacy rows waited 7 days before their first archive attempt. Move them to the
        // immediate upload queue and clear any pre-verification deletion timer.
        db.execSQL("UPDATE working_datasets SET status='uploading', archive_at=0, expires_at=0 WHERE status='pending_archive'")
        db.execSQL("UPDATE working_datasets SET status='failed', expires_at=0 WHERE status='retry'")
        db.execSQL("UPDATE working_datasets SET status='failed', expires_at=0, last_error=CASE WHEN last_error='' THEN 'Local content is missing after restore.' ELSE last_error END WHERE status='restore_content_missing' AND length(content)=0")
        db.execSQL("UPDATE working_datasets SET expires_at=0 WHERE status IN ('uploading','failed') AND expires_at>0")
        db.execSQL("UPDATE working_datasets SET verified_at = COALESCE((SELECT archived_at FROM archive_history WHERE archive_history.stable_id=working_datasets.stable_id LIMIT 1), 0) WHERE status='archived' AND verified_at=0")
    }

    private fun upgradeContentOptimization(db: SQLiteDatabase) {
        // Rebuildable chunk metadata/vector index; original dataset bytes remain authoritative
        // in working_datasets (compressed with a versioned lossless container).
        db.execSQL("CREATE TABLE IF NOT EXISTS dataset_chunks (dataset_id TEXT NOT NULL, chunk_index INTEGER NOT NULL, start_offset INTEGER NOT NULL, end_offset INTEGER NOT NULL, chunk_sha256 TEXT NOT NULL, vector BLOB NOT NULL, dimensions INTEGER NOT NULL, created_at INTEGER NOT NULL, PRIMARY KEY(dataset_id, chunk_index))")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_dataset_chunks_dataset ON dataset_chunks(dataset_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_dataset_chunks_hash ON dataset_chunks(chunk_sha256)")
    }

    private fun upgradeUnifiedLearning(db: SQLiteDatabase) {
        addColumnIfMissing(db, "memories", "dataset_id", "TEXT NOT NULL DEFAULT ''")
        addColumnIfMissing(db, "memories", "verification_status", "TEXT NOT NULL DEFAULT 'unknown'")
        addColumnIfMissing(db, "memories", "tags", "TEXT NOT NULL DEFAULT '[]'")
        addColumnIfMissing(db, "learning_review", "candidate_type", "TEXT NOT NULL DEFAULT 'fact'")
        addColumnIfMissing(db, "learning_review", "verification_status", "TEXT NOT NULL DEFAULT 'user_review_required'")
        addColumnIfMissing(db, "learning_review", "dataset_id", "TEXT NOT NULL DEFAULT ''")
        addColumnIfMissing(db, "learning_review", "tags", "TEXT NOT NULL DEFAULT '[]'")
        addColumnIfMissing(db, "learning_review", "content_hash", "TEXT NOT NULL DEFAULT ''")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_learning_review_source_hash ON learning_review(source_type,source_ref,content_hash) WHERE content_hash <> ''")
        db.execSQL("CREATE TABLE IF NOT EXISTS learning_history (operation_id TEXT PRIMARY KEY, source_type TEXT NOT NULL, source_ref TEXT NOT NULL, status TEXT NOT NULL, candidate_count INTEGER NOT NULL DEFAULT 0, skipped_count INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, detail_code TEXT NOT NULL DEFAULT '')")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_learning_history_updated ON learning_history(updated_at)")
        db.execSQL("CREATE TABLE IF NOT EXISTS learning_config (config_key TEXT PRIMARY KEY, config_value TEXT NOT NULL, updated_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS knowledge_relationships (stable_id TEXT PRIMARY KEY, from_id TEXT NOT NULL, to_id TEXT NOT NULL, relation_type TEXT NOT NULL, source_ref TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL, UNIQUE(from_id,to_id,relation_type))")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_knowledge_relationship_from ON knowledge_relationships(from_id)")
        db.execSQL("CREATE TABLE IF NOT EXISTS temporary_memories (stable_id TEXT PRIMARY KEY, mem_key TEXT NOT NULL, mem_value TEXT NOT NULL, source_ref TEXT NOT NULL, created_at INTEGER NOT NULL, expires_at INTEGER NOT NULL, content_hash TEXT NOT NULL UNIQUE)")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_temporary_memories_expiry ON temporary_memories(expires_at)")
        db.execSQL("INSERT OR IGNORE INTO learning_config(config_key,config_value,updated_at) VALUES ('engine_version','1',?)", arrayOf(System.currentTimeMillis()))
        db.execSQL("INSERT OR IGNORE INTO learning_config(config_key,config_value,updated_at) VALUES ('temporary_ttl_days','30',?)", arrayOf(System.currentTimeMillis()))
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
                confidence REAL NOT NULL DEFAULT 1.0,
                dataset_id TEXT NOT NULL DEFAULT '',
                verification_status TEXT NOT NULL DEFAULT 'unknown',
                tags TEXT NOT NULL DEFAULT '[]',
                memory_type TEXT NOT NULL DEFAULT 'semantic',
                entities TEXT NOT NULL DEFAULT '[]',
                last_confirmed_at INTEGER NOT NULL DEFAULT 0,
                confirmation_count INTEGER NOT NULL DEFAULT 1,
                valid_from INTEGER NOT NULL DEFAULT 0,
                valid_until INTEGER NOT NULL DEFAULT 0,
                superseded_by TEXT NOT NULL DEFAULT '',
                supersedes_id TEXT NOT NULL DEFAULT ''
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
                changed_at INTEGER NOT NULL,
                old_stable_id TEXT NOT NULL DEFAULT '',
                old_category TEXT NOT NULL DEFAULT '',
                old_memory_type TEXT NOT NULL DEFAULT 'semantic',
                old_verification_status TEXT NOT NULL DEFAULT 'unknown',
                superseded_by TEXT NOT NULL DEFAULT '',
                revision_status TEXT NOT NULL DEFAULT 'superseded',
                reason TEXT NOT NULL DEFAULT ''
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

    private fun deriveEntities(key: String, value: String, category: String, explicit: String): String {
        val out = linkedSetOf<String>()
        runCatching {
            val arr = JSONArray(explicit)
            for (i in 0 until arr.length()) {
                val item = arr.optString(i).trim().lowercase()
                if (item.length in 2..80) out += item
            }
        }
        if (out.isEmpty()) {
            Regex("[\\p{L}\\p{M}\\p{N}_-]{3,}").findAll("$category $key $value".lowercase())
                .map { QueryUnderstanding.canonical(it.value) }
                .filterNot { it in setOf("the", "and", "for", "with", "that", "this", "from", "about", "what", "when", "where", "which", "who", "how", "remember", "project") }
                .distinct()
                .take(12)
                .forEach { out += it }
        }
        return JSONArray(out.take(16)).toString()
    }

    private fun recordConflict(
        db: SQLiteDatabase, cleanKey: String, existingStableId: String, existingValue: String,
        existingSource: String, existingConfidence: Double, incomingValue: String,
        incomingSource: String, incomingRef: String, incomingConfidence: Double,
        category: String, importance: Int, datasetId: String, tags: String, now: Long
    ) {
        val conflictId = java.security.MessageDigest.getInstance("SHA-256")
            .digest("$cleanKey|$existingValue|$incomingValue|$incomingSource|$incomingRef".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        db.insertWithOnConflict("memory_conflicts", null, ContentValues().apply {
            put("conflict_id", conflictId); put("mem_key", cleanKey); put("existing_stable_id", existingStableId)
            put("existing_value", existingValue.take(8_000)); put("existing_source", existingSource.take(40))
            put("existing_confidence", existingConfidence); put("incoming_value", incomingValue.take(8_000))
            put("incoming_source", incomingSource.take(40)); put("incoming_ref", incomingRef.take(200))
            put("incoming_confidence", incomingConfidence); put("status", "needs_review"); put("created_at", now)
            put("resolved_at", 0L); put("resolution", "")
        }, SQLiteDatabase.CONFLICT_IGNORE)
        val contentHash = java.security.MessageDigest.getInstance("SHA-256")
            .digest("$incomingSource|$incomingRef|$cleanKey|$incomingValue".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        db.insertWithOnConflict("learning_review", null, ContentValues().apply {
            put("stable_id", UUID.randomUUID().toString()); put("category", category.take(50)); put("mem_key", cleanKey)
            put("mem_value", incomingValue.take(8_000)); put("source_type", incomingSource.take(40)); put("source_ref", incomingRef.take(500))
            put("confidence", incomingConfidence.coerceIn(0.0, 1.0)); put("importance", importance.coerceIn(1, 10))
            put("status", "pending"); put("created_at", now); put("reviewed_at", 0L)
            put("candidate_type", "conflict_review"); put("verification_status", "user_review_required")
            put("dataset_id", datasetId.take(120)); put("tags", tags.take(2_000)); put("content_hash", contentHash)
            put("repeat_count", 1); put("last_seen_at", now); put("linked_memory_id", existingStableId.take(160))
        }, SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun saveFact(
        category: String,
        key: String,
        value: String,
        importance: Int = 5,
        pinned: Boolean = false,
        sourceType: String = "explicit_user",
        sourceRef: String = "",
        confidence: Double = 1.0,
        datasetId: String = "",
        verificationStatus: String = "verified",
        tags: String = "[]",
        memoryType: String = "",
        entities: String = ""
    ): Boolean {
        val cleanKey = key.trim()
        val cleanVal = value.trim()
        if (cleanKey.isEmpty() || cleanVal.isEmpty()) return false
        if (MemoryStoragePolicy.appearsToContainSecret("$cleanKey\n$cleanVal")) {
            reportMemoryIssue("MemorySecretRejected", "A memory write resembling a credential was rejected.")
            return false
        }
        val now = System.currentTimeMillis()
        val cleanSource = sourceType.trim().ifEmpty { "unverified" }
        val cleanCategory = category.trim().ifEmpty { "general" }
        val cleanConfidence = confidence.coerceIn(0.0, 1.0)
        val cleanType = MemoryTypePolicy.normalize(memoryType) ?: MemoryTypePolicy.infer(cleanCategory, cleanKey, cleanVal)
        val cleanEntities = deriveEntities(cleanKey, cleanVal, cleanCategory, entities)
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
                    var previousCategory = cleanCategory
                    var previousType = "semantic"
                    var previousVerification = "unknown"
                    var previousConfirmations = 1
                    db.rawQuery(
                        "SELECT id, stable_id, created_at, mem_value, source_type, confidence, category, memory_type, verification_status, confirmation_count FROM memories WHERE mem_key = ?",
                        arrayOf(cleanKey)
                    ).use { cursor ->
                        if (cursor.moveToFirst()) {
                            existingId = cursor.getLong(0)
                            stableId = cursor.getString(1)
                            createdAt = cursor.getLong(2).takeIf { it > 0L } ?: now
                            previousValue = cursor.getString(3)
                            previousSource = cursor.getString(4)
                            previousConfidence = cursor.getDouble(5)
                            previousCategory = cursor.getString(6)
                            previousType = MemoryTypePolicy.normalize(cursor.getString(7)) ?: "semantic"
                            previousVerification = cursor.getString(8)
                            previousConfirmations = cursor.getInt(9).coerceAtLeast(1)
                        }
                    }
                    val consolidation = if (existingId == null) MemoryConsolidationPolicy.Decision.REPLACE else
                        MemoryConsolidationPolicy.decide(
                            previousSource, previousConfidence, previousValue.orEmpty(),
                            cleanSource, cleanConfidence, cleanVal
                        )
                    if (consolidation == MemoryConsolidationPolicy.Decision.DUPLICATE) {
                        // Confirmation requires authoritative provenance; repeated unverified
                        // candidates can never bypass user approval or inflate certainty.
                        if (MemoryConsolidationPolicy.isAuthoritativeSource(cleanSource)) {
                            val updated = ContentValues().apply {
                                put("last_confirmed_at", now)
                                put("last_accessed_at", now)
                                put("confirmation_count", (previousConfirmations + 1).coerceAtMost(100))
                                put("confidence", maxOf(previousConfidence, cleanConfidence).coerceIn(0.0, 1.0))
                                if (!MemoryConsolidationPolicy.isAuthoritativeSource(previousSource)) {
                                    put("source_type", cleanSource.take(40))
                                    put("verification_status", verificationStatus.take(40))
                                }
                                if (cleanEntities != "[]") put("entities", cleanEntities)
                            }
                            db.update("memories", updated, "mem_key = ?", arrayOf(cleanKey))
                        }
                        db.setTransactionSuccessful()
                        committed = true
                        return@synchronized true
                    }
                    if (consolidation != MemoryConsolidationPolicy.Decision.REPLACE) {
                        // Uncertain or lower-priority conflicting evidence is preserved in
                        // the structured version/conflict ledger and routed to review; it
                        // never silently overwrites the existing fact.
                        if (!previousValue.orEmpty().trim().equals(cleanVal, true)) {
                            recordConflict(db, cleanKey, stableId ?: "memory-$existingId", previousValue.orEmpty(),
                                previousSource, previousConfidence, cleanVal, cleanSource, sourceRef,
                                cleanConfidence, cleanCategory, importance, datasetId, tags, now)
                        }
                        db.setTransactionSuccessful()
                        committed = true
                        return@synchronized true
                    }
                    val revisionBytes = if (existingId != null && previousValue != cleanVal) previousValue.orEmpty().length * 2L + 4_096L else 0L
                    val growthEstimate = if (existingId == null) (cleanKey.length + cleanVal.length) * 4L + 8_192L
                        else maxOf(0L, cleanVal.length.toLong() - previousValue.orEmpty().length) * 4L + revisionBytes + 8_192L
                    val hasBudget = durableStorageBytes() <= storageBudgetBytes - growthEstimate
                    if (hasBudget && existingId != null && previousValue != cleanVal) {
                        val actualStable = stableId ?: "memory-$existingId"
                        db.execSQL(
                            "INSERT INTO memory_revisions(stable_id, mem_key, old_value, old_source_type, old_confidence, changed_at, old_stable_id, old_category, old_memory_type, old_verification_status, superseded_by, revision_status, reason) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                            arrayOf(actualStable, cleanKey, previousValue.orEmpty(), previousSource, previousConfidence, now,
                                actualStable, previousCategory, previousType, previousVerification, actualStable,
                                "superseded", if (cleanSource == "explicit_correction") "explicit_correction" else "replaced")
                        )
                    }
                    val values = ContentValues().apply {
                        put("stable_id", stableId ?: UUID.randomUUID().toString())
                        put("category", cleanCategory)
                        put("mem_key", cleanKey)
                        put("mem_value", cleanVal)
                        put("importance", importance.coerceIn(1, 10))
                        put("pinned", if (pinned) 1 else 0)
                        put("updated_at", now)
                        put("created_at", createdAt)
                        put("last_accessed_at", now)
                        put("source_type", cleanSource.take(40))
                        put("source_ref", sourceRef.trim().take(200))
                        put("confidence", cleanConfidence)
                        put("dataset_id", datasetId.take(120))
                        put("verification_status", verificationStatus.take(40))
                        put("tags", tags.take(2_000))
                        put("memory_type", cleanType)
                        put("entities", cleanEntities)
                        put("last_confirmed_at", now)
                        put("confirmation_count", 1)
                        put("valid_from", now)
                        put("valid_until", 0L)
                        put("superseded_by", "")
                        put("supersedes_id", stableId.orEmpty())
                    }
                    if (hasBudget) {
                        if (existingId == null) db.insertOrThrow("memories", null, values)
                        else db.update("memories", values, "mem_key = ?", arrayOf(cleanKey))
                        val actualStableId = values.getAsString("stable_id")
                        val vector = LocalVectorIndex.encode("$cleanKey $cleanVal $cleanCategory $cleanType $cleanEntities")
                        db.insertWithOnConflict("memory_vectors", null, ContentValues().apply {
                            put("stable_id", actualStableId); put("vector", vector); put("dimensions", LocalVectorIndex.DIMENSIONS); put("updated_at", now)
                        }, SQLiteDatabase.CONFLICT_REPLACE)
                        if (durableStorageBytes() <= storageBudgetBytes) {
                            db.setTransactionSuccessful()
                            committed = true
                        }
                    }
                } finally {
                    db.endTransaction()
                }
                if (committed) runCatching { db.delete("retrieval_cache", null, null) }
                if (!committed) reportMemoryIssue("MemoryBudgetReached", "Memory write was not committed because the local storage budget would be exceeded.")
                committed
            }
        }.getOrElse { error ->
            reportMemoryIssue("MemoryWriteFailed", "Local memory write failed (${error.javaClass.simpleName}).")
            false
        }
    }

    private val factColumns = "id,stable_id,category,mem_key,mem_value,importance,pinned,updated_at,created_at,last_accessed_at,source_type,source_ref,confidence,dataset_id,verification_status,tags,memory_type,entities,last_confirmed_at,confirmation_count,valid_from,valid_until,superseded_by,supersedes_id"

    private fun cursorFact(c: android.database.Cursor): JSONObject = JSONObject().apply {
        put("id", c.getLong(0)); put("stableId", c.getString(1)); put("category", c.getString(2))
        put("key", c.getString(3)); put("value", c.getString(4)); put("importance", c.getInt(5))
        put("pinned", c.getInt(6) == 1); put("updatedAt", c.getLong(7)); put("createdAt", c.getLong(8))
        put("lastAccessedAt", c.getLong(9)); put("sourceType", c.getString(10)); put("sourceRef", c.getString(11))
        put("confidence", c.getDouble(12)); put("datasetId", c.getString(13))
        put("verificationStatus", c.getString(14)); put("tags", c.getString(15))
        put("memoryType", MemoryTypePolicy.normalize(c.getString(16)) ?: "semantic")
        put("entities", c.getString(17)); put("lastConfirmedAt", c.getLong(18))
        put("confirmationCount", c.getInt(19).coerceAtLeast(1)); put("validFrom", c.getLong(20))
        put("validUntil", c.getLong(21)); put("supersededBy", c.getString(22)); put("supersedesId", c.getString(23))
    }

    private fun factFeatures(item: JSONObject) = RetrievalEvidencePolicy.FactFeatures(
        stableId = item.optString("stableId"), category = item.optString("category"),
        memoryType = item.optString("memoryType", "semantic"), key = item.optString("key"),
        value = item.optString("value"), tags = item.optString("tags", "[]"),
        entities = item.optString("entities", "[]"), sourceType = item.optString("sourceType", "legacy_unknown"),
        verificationStatus = item.optString("verificationStatus", "unknown"),
        confidence = item.optDouble("confidence", 0.5), importance = item.optInt("importance", 5),
        pinned = item.optBoolean("pinned", false), createdAt = item.optLong("createdAt", 0L),
        updatedAt = item.optLong("updatedAt", 0L), lastConfirmedAt = item.optLong("lastConfirmedAt", 0L),
        confirmationCount = item.optInt("confirmationCount", 1),
        lastAccessedAt = item.optLong("lastAccessedAt", 0L)
    )

    /**
     * Bounded hybrid local search: lexical/FTS/LIKE, canonical English-Hindi-Hinglish
     * synonyms, entity/tags, vector similarity, memory-type/intent/date signals and
     * linked relationships. Scores are transparent and deterministic.
     */
    fun searchFacts(query: String = "", limit: Int = 15): JSONArray {
        val max = limit.coerceIn(1, 5_000)
        val db = runCatching { readableDatabase }.getOrElse { error ->
            reportMemoryIssue("MemoryReadFailed", "Local memory read failed (${error.javaClass.simpleName}).")
            return JSONArray()
        }
        val now = System.currentTimeMillis()
        val cleanQuery = query.trim().take(2_000)
        val profile = QueryUnderstanding.analyze(cleanQuery)
        val activeWhere = "superseded_by='' AND (valid_until=0 OR valid_until>?)"
        if (cleanQuery.isBlank()) {
            val out = JSONArray()
            val accessed = mutableListOf<Long>()
            runCatching {
                db.rawQuery("SELECT $factColumns FROM memories WHERE $activeWhere ORDER BY $retrievalOrder LIMIT ?", arrayOf(now.toString(), max.toString())).use { c ->
                    while (c.moveToNext()) {
                        val item = cursorFact(c)
                        item.put("retrievalScore", 1.0).put("relevanceScore", 1.0)
                        item.put("evidenceTags", JSONArray(listOf("continuity", "structured")))
                        item.put("indexed", item.optString("stableId") in indexedVectorIds(db))
                        out.put(item); accessed += c.getLong(0)
                    }
                }
                val cv = ContentValues().apply { put("last_accessed_at", now) }
                accessed.forEach { db.update("memories", cv, "id = ?", arrayOf(it.toString())) }
            }
            return out
        }
        val candidates = LinkedHashMap<String, JSONObject>()
        val candidatesById = HashMap<Long, JSONObject>()
        fun collect(c: android.database.Cursor) {
            while (c.moveToNext()) {
                val item = cursorFact(c)
                val sid = item.optString("stableId").ifBlank { item.optString("key") }
                if (sid !in candidates) {
                    candidates[sid] = item
                    candidatesById[item.optLong("id")] = item
                }
            }
        }
        runCatching {
            db.rawQuery("SELECT $factColumns FROM memories WHERE $activeWhere ORDER BY updated_at DESC LIMIT 1200", arrayOf(now.toString())).use(::collect)
        }
        val ftsMatch = MemoryStoragePolicy.ftsMatchExpression(cleanQuery)
        if (ftsMatch != null && tableExists(db, "memories_fts")) {
            runCatching {
                db.rawQuery("SELECT ${"m." + factColumns.replace(",", ",m.")} FROM memories_fts JOIN memories m ON m.id=memories_fts.rowid WHERE memories_fts MATCH ? AND m.superseded_by='' AND (m.valid_until=0 OR m.valid_until>?) LIMIT 200", arrayOf(ftsMatch, now.toString())).use(::collect)
            }
        }
        // Bounded LIKE probes ensure older rows outside the newest 1200 are still found
        // for inflected/Hindi/Hinglish terms even when FTS tokenization does not match.
        val probeTerms = (profile.terms + profile.rawTerms.filter { it.length >= 3 }).distinct().take(6)
        probeTerms.forEach { term ->
            val like = "%${term.take(60)}%"
            runCatching {
                db.rawQuery("SELECT $factColumns FROM memories WHERE $activeWhere AND (mem_key LIKE ? OR mem_value LIKE ? OR category LIKE ? OR tags LIKE ? OR entities LIKE ?) ORDER BY updated_at DESC LIMIT 80",
                    arrayOf(now.toString(), like, like, like, like, like)).use(::collect)
            }
        }
        val queryVector = LocalVectorIndex.encode(cleanQuery)
        val scored = mutableListOf<Pair<Double, JSONObject>>()
        val directMatches = mutableListOf<JSONObject>()
        candidates.values.forEach { item ->
            val fact = factFeatures(item)
            val features = RetrievalEvidencePolicy.score(profile, fact, now)
            val haystack = "${fact.category} ${fact.memoryType} ${fact.key} ${fact.value} ${fact.tags} ${fact.entities}".lowercase()
            val similarity = runCatching { LocalVectorIndex.cosine(queryVector, LocalVectorIndex.encode(haystack)) }.getOrDefault(0.0)
            val tags = linkedSetOf<String>()
            if (features.matchedTerms > 0) tags += "lexical"
            if (features.exactPhraseMatch) tags += "exact"
            if (features.matchedEntities.isNotEmpty()) tags += "entity"
            if (similarity >= 0.12) tags += "vector"
            if (profile.intents.isNotEmpty()) tags += "intent"
            if (features.typeIntentMatch) tags += "type_intent"
            if (profile.dates.any { it in haystack }) tags += "date"
            if (fact.memoryType in MemoryTypePolicy.ALL) tags += "type:${fact.memoryType}"
            if (fact.memoryType == MemoryTypePolicy.NEGATIVE) tags += "negative"
            val matches = features.matchedTerms > 0 || features.exactPhraseMatch || similarity >= 0.12 ||
                (profile.terms.isEmpty() && features.matchedEntities.isNotEmpty())
            if (!matches) return@forEach
            val combined = (features.relevance * 0.55 + features.finalScore * 0.30 + similarity * 0.15).coerceIn(0.0, 1.5)
            item.put("retrievalScore", combined)
            item.put("relevanceScore", features.relevance)
            item.put("decayedConfidence", features.decayedConfidence)
            item.put("vectorSimilarity", similarity)
            item.put("matchedTerms", features.matchedTerms)
            item.put("termCoverage", features.termCoverage)
            item.put("entityCoverage", features.entityCoverage)
            item.put("evidenceTags", JSONArray(tags))
            item.put("indexed", true)
            scored += combined to item
            if (tags.contains("lexical") || tags.contains("exact") || tags.contains("entity")) directMatches += item
        }
        // Bounded multi-hop related expansion through saved knowledge relationships.
        val seenIds = candidates.values.map { it.optString("stableId") }.toMutableSet()
        directMatches.sortedByDescending { it.optDouble("retrievalScore", 0.0) }.take(3).forEach { anchor ->
            val anchorId = anchor.optString("stableId")
            runCatching {
                val relatedIds = linkedSetOf<String>()
                db.rawQuery("SELECT from_id,to_id FROM knowledge_relationships WHERE from_id=? OR to_id=? LIMIT 12", arrayOf(anchorId, anchorId)).use { c ->
                    while (c.moveToNext()) {
                        val from = c.getString(0); val to = c.getString(1)
                        relatedIds += if (from == anchorId) to else from
                    }
                }
                relatedIds.filter { it !in seenIds }.take(2).forEach { rid ->
                    db.rawQuery("SELECT $factColumns FROM memories WHERE stable_id=? AND $activeWhere LIMIT 1", arrayOf(rid, now.toString())).use { c ->
                        if (c.moveToFirst()) {
                            val rel = cursorFact(c)
                            val base = anchor.optDouble("retrievalScore", 0.2) * 0.72
                            rel.put("retrievalScore", base).put("relevanceScore", base)
                            rel.put("evidenceTags", JSONArray(listOf("related", "multi_hop")))
                            rel.put("relatedTo", anchorId)
                            scored += base to rel
                            seenIds += rid
                            candidates[rid] = rel
                        }
                    }
                }
            }
        }
        val ordered = scored.sortedWith(compareByDescending<Pair<Double, JSONObject>> { it.first }
            .thenByDescending { it.second.optBoolean("pinned") }
            .thenByDescending { it.second.optInt("importance") }
            .thenByDescending { it.second.optLong("updatedAt") }).take(max)
        val out = JSONArray()
        val accessedIds = mutableListOf<Long>()
        ordered.forEach { (_, item) -> out.put(item); accessedIds += item.optLong("id") }
        if (accessedIds.isNotEmpty()) runCatching {
            val cv = ContentValues().apply { put("last_accessed_at", now) }
            accessedIds.forEach { db.update("memories", cv, "id = ?", arrayOf(it.toString())) }
        }
        return out
    }

    private fun indexedVectorIds(db: SQLiteDatabase): Set<String> = runCatching {
        val ids = mutableSetOf<String>()
        db.rawQuery("SELECT stable_id FROM memory_vectors", null).use { c -> while (c.moveToNext()) ids += c.getString(0) }
        ids
    }.getOrDefault(emptySet())

    private fun searchFactsLike(db: SQLiteDatabase, query: String, limit: Int): JSONArray = JSONArray().also { result ->
        val like = "%${query.trim()}%"
        runCatching {
            db.rawQuery("SELECT $factColumns FROM memories WHERE mem_key LIKE ? OR mem_value LIKE ? OR category LIKE ? ORDER BY $retrievalOrder LIMIT ?", arrayOf(like, like, like, limit.toString())).use { cursor ->
                while (cursor.moveToNext()) result.put(cursorFact(cursor).put("indexed", false))
            }
        }.onFailure { reportMemoryIssue("MemorySearchFailed", "Fallback text search failed (${it.javaClass.simpleName}).") }
    }

    /** Open contradiction ledger entries relevant to a query, used to avoid silent conflict suppression. */
    fun openConflictsForQuery(query: String, limit: Int = 6): JSONArray = JSONArray().also { out ->
        runCatching {
            val profile = QueryUnderstanding.analyze(query)
            readableDatabase.rawQuery("SELECT conflict_id,mem_key,existing_stable_id,existing_value,existing_source,existing_confidence,incoming_value,incoming_source,incoming_ref,incoming_confidence,created_at FROM memory_conflicts WHERE status='needs_review' ORDER BY created_at DESC LIMIT 120", null).use { c ->
                while (c.moveToNext() && out.length() < limit.coerceIn(1, 20)) {
                    val haystack = "${c.getString(1)} ${c.getString(3)} ${c.getString(6)}".lowercase()
                    val relevant = profile.terms.isEmpty() || profile.terms.any { QueryUnderstanding.textMatchesTerm(haystack, it) }
                    if (!relevant) continue
                    out.put(JSONObject().put("conflictId", c.getString(0)).put("key", c.getString(1))
                        .put("existingStableId", c.getString(2)).put("existingValue", c.getString(3))
                        .put("existingSource", c.getString(4)).put("existingConfidence", c.getDouble(5))
                        .put("incomingValue", c.getString(6)).put("incomingSource", c.getString(7))
                        .put("incomingRef", c.getString(8)).put("incomingConfidence", c.getDouble(9))
                        .put("createdAt", c.getLong(10)).put("status", "needs_review"))
                }
            }
        }.onFailure { reportMemoryIssue("ConflictReadFailed", "Conflict ledger could not be read (${it.javaClass.simpleName}).") }
    }

    /** Version history for a key, preserving superseded facts without silently discarding them. */
    fun getMemoryHistory(key: String, limit: Int = 40): JSONArray = JSONArray().also { out ->
        runCatching {
            val clean = key.trim().take(160)
            val current = searchFacts(clean, 20)
            for (i in 0 until current.length()) {
                val item = current.optJSONObject(i) ?: continue
                if (item.optString("key") == clean) {
                    out.put(item.put("current", true).put("versionStatus", "active"))
                }
            }
            readableDatabase.rawQuery("SELECT revision_id,stable_id,mem_key,old_value,old_source_type,old_confidence,changed_at,old_category,old_memory_type,old_verification_status,superseded_by,revision_status,reason FROM memory_revisions WHERE mem_key=? ORDER BY changed_at DESC LIMIT ?", arrayOf(clean, limit.coerceIn(1, 200).toString())).use { c ->
                while (c.moveToNext()) out.put(JSONObject()
                    .put("revisionId", c.getLong(0)).put("stableId", c.getString(1)).put("key", c.getString(2))
                    .put("value", c.getString(3)).put("oldValue", c.getString(3)).put("sourceType", c.getString(4))
                    .put("confidence", c.getDouble(5)).put("changedAt", c.getLong(6)).put("category", c.getString(7))
                    .put("memoryType", c.getString(8)).put("verificationStatus", c.getString(9))
                    .put("supersededBy", c.getString(10)).put("revisionStatus", c.getString(11))
                    .put("reason", c.getString(12)).put("current", false))
            }
            readableDatabase.rawQuery("SELECT conflict_id,existing_value,incoming_value,existing_source,incoming_source,status,created_at,resolved_at,resolution FROM memory_conflicts WHERE mem_key=? ORDER BY created_at DESC LIMIT 20", arrayOf(clean)).use { c ->
                while (c.moveToNext()) out.put(JSONObject().put("conflictId", c.getString(0)).put("existingValue", c.getString(1))
                    .put("incomingValue", c.getString(2)).put("existingSource", c.getString(3)).put("incomingSource", c.getString(4))
                    .put("conflictStatus", c.getString(5)).put("createdAt", c.getLong(6)).put("resolvedAt", c.getLong(7))
                    .put("resolution", c.getString(8)).put("recordType", "conflict"))
            }
        }.onFailure { reportMemoryIssue("MemoryHistoryFailed", "Memory history could not be read (${it.javaClass.simpleName}).") }
    }

    fun resolveConflict(conflictId: String, resolution: String, approveIncoming: Boolean): Boolean = runCatching {
        val conflict = readableDatabase.rawQuery("SELECT mem_key,incoming_value,incoming_source,incoming_ref,incoming_confidence,existing_stable_id FROM memory_conflicts WHERE conflict_id=? AND status='needs_review' LIMIT 1", arrayOf(conflictId)).use { c ->
            if (!c.moveToFirst()) null else listOf(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getDouble(4).toString(), c.getString(5))
        } ?: return@runCatching false
        val existing = readableDatabase.rawQuery("SELECT category,tags,importance FROM memories WHERE mem_key=? LIMIT 1", arrayOf(conflict[0])).use { c ->
            if (c.moveToFirst()) Triple(c.getString(0), c.getString(1), c.getInt(2)) else Triple("general", "[]", 6)
        }
        val now = System.currentTimeMillis()
        if (approveIncoming) {
            val saved = saveFact(existing.first, conflict[0], conflict[1], existing.third, sourceType = "explicit_correction",
                sourceRef = conflict[3], confidence = 1.0, verificationStatus = "user_verified", tags = existing.second)
            if (!saved) return@runCatching false
        }
        val db = writableDatabase
        db.update("memory_conflicts", ContentValues().apply {
            put("status", "resolved"); put("resolved_at", now); put("resolution", resolution.take(80))
        }, "conflict_id=?", arrayOf(conflictId))
        db.update("learning_review", ContentValues().apply {
            put("status", if (approveIncoming) "approved" else "rejected"); put("reviewed_at", now)
        }, "mem_key=? AND mem_value=? AND status='pending' AND candidate_type='conflict_review'", arrayOf(conflict[0], conflict[1]))
        val linked = stableIdForMemoryKey(conflict[0]).orEmpty().ifBlank { conflict[5] }
        db.update("correction_feedback", ContentValues().apply {
            put("status", "resolved"); put("updated_at", now); put("target_memory_id", linked.take(160))
        }, "extracted_key=? OR target_memory_id=?", arrayOf(conflict[0], conflict[5]))
        true
    }.getOrDefault(false)

    /** Rebuildable index: embeddings can always be reconstructed from the permanent source rows. */
    fun rebuildMissingVectorIndex(): Int = runCatching {
        val db = writableDatabase
        var indexed = 0
        db.beginTransaction()
        try {
            db.rawQuery("SELECT m.stable_id,m.mem_key,m.mem_value,m.category FROM memories m LEFT JOIN memory_vectors v ON v.stable_id=m.stable_id WHERE v.stable_id IS NULL OR v.dimensions<>? LIMIT 5000", arrayOf(LocalVectorIndex.DIMENSIONS.toString())).use { c ->
                val rows = mutableListOf<Array<String>>()
                while (c.moveToNext()) rows += arrayOf(c.getString(0), c.getString(1), c.getString(2), c.getString(3))
                rows.forEach { row -> db.insertWithOnConflict("memory_vectors", null, ContentValues().apply {
                    put("stable_id", row[0]); put("vector", LocalVectorIndex.encode("${row[1]} ${row[2]} ${row[3]}")); put("dimensions", LocalVectorIndex.DIMENSIONS); put("updated_at", System.currentTimeMillis())
                }, SQLiteDatabase.CONFLICT_REPLACE); indexed++ }
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        indexed
    }.onFailure { reportMemoryIssue("VectorIndexRebuildFailed", "Local vector index rebuild failed (${it.javaClass.simpleName}).") }.getOrDefault(0)

    private fun tableExists(db: SQLiteDatabase, table: String): Boolean = runCatching {
        db.rawQuery("SELECT 1 FROM sqlite_master WHERE type IN ('table','view') AND name = ?", arrayOf(table)).use { it.moveToFirst() }
    }.getOrDefault(false)

    fun hasLearningReviewCandidate(key: String, value: String): Boolean = runCatching {
        readableDatabase.rawQuery(
            "SELECT 1 FROM learning_review WHERE mem_key=? AND mem_value=? LIMIT 1",
            arrayOf(key.trim().take(120), value.trim().take(8_000))
        ).use { it.moveToFirst() }
    }.getOrDefault(false)

    fun enqueueLearningReview(
        category: String, key: String, value: String, sourceRef: String, confidence: Double, importance: Int,
        sourceType: String = "assistant_extracted", candidateType: String = "fact",
        verificationStatus: String = "user_review_required", tags: String = "[]", datasetId: String = "",
        stableId: String = ""
    ): String? {
        val cleanKey = key.trim().take(120); val cleanValue = value.trim().take(8_000)
        if (cleanKey.isBlank() || cleanValue.isBlank() || MemoryStoragePolicy.appearsToContainSecret("$cleanKey\n$cleanValue")) return null
        return runCatching {
            val db = writableDatabase
            val now = System.currentTimeMillis()
            val candidateId = stableId.ifBlank { UUID.randomUUID().toString() }
            // Duplicate pending evidence is collapsed into one review card and its
            // repetition is tracked without bypassing approval.
            val existingPending = db.rawQuery(
                "SELECT stable_id,repeat_count FROM learning_review WHERE status='pending' AND mem_key=? AND mem_value=? LIMIT 1",
                arrayOf(cleanKey, cleanValue)
            ).use { c -> if (c.moveToFirst()) c.getString(0) to c.getInt(1).coerceAtLeast(1) else null }
            if (existingPending != null) {
                db.update("learning_review", ContentValues().apply {
                    put("repeat_count", (existingPending.second + 1).coerceAtMost(100)); put("last_seen_at", now)
                    put("confidence", maxOf(confidence.coerceIn(0.0, 1.0), 0.0))
                }, "stable_id=? AND status='pending'", arrayOf(existingPending.first))
                return@runCatching existingPending.first
            }
            // Rejected low-confidence suggestions are not repeatedly re-queued.
            val priorRejected = db.rawQuery(
                "SELECT confidence FROM learning_review WHERE status='rejected' AND mem_key=? AND mem_value=? ORDER BY reviewed_at DESC LIMIT 1",
                arrayOf(cleanKey, cleanValue)
            ).use { c -> if (c.moveToFirst()) c.getDouble(0) else null }
            if (priorRejected != null && confidence.coerceIn(0.0, 1.0) < 0.85) return@runCatching null
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest("${sourceType}|${sourceRef}|${category}|${cleanKey}|${cleanValue}".toByteArray()).joinToString("") { "%02x".format(it) }
            val inserted = db.insertWithOnConflict("learning_review", null, ContentValues().apply {
                put("stable_id", candidateId); put("category", category.trim().ifBlank { "general" }.take(50)); put("mem_key", cleanKey)
                put("mem_value", cleanValue); put("source_type", sourceType.take(40)); put("source_ref", sourceRef.take(500))
                put("confidence", confidence.coerceIn(0.0, 1.0)); put("importance", importance.coerceIn(1, 10)); put("status", "pending")
                put("created_at", now); put("reviewed_at", 0L)
                put("candidate_type", candidateType.take(60)); put("verification_status", verificationStatus.take(40))
                put("dataset_id", datasetId.take(120)); put("tags", tags.take(2_000)); put("content_hash", digest)
                put("repeat_count", 1); put("last_seen_at", now); put("linked_memory_id", stableIdForMemoryKey(cleanKey).orEmpty().take(160))
            }, SQLiteDatabase.CONFLICT_IGNORE)
            if (inserted != -1L) candidateId else db.rawQuery(
                "SELECT stable_id FROM learning_review WHERE source_type=? AND source_ref=? AND content_hash=? LIMIT 1",
                arrayOf(sourceType.take(40), sourceRef.take(500), digest)
            ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.onFailure { reportMemoryIssue("MemoryReviewQueueFailed", "A learning review candidate could not be queued (${it.javaClass.simpleName}).") }.getOrNull()
    }

    fun getLearningReviewQueue(limit: Int = 100): JSONArray = JSONArray().also { out -> runCatching {
        val db = readableDatabase
        db.rawQuery("SELECT stable_id,category,mem_key,mem_value,source_type,source_ref,confidence,importance,status,created_at,candidate_type,verification_status,dataset_id,tags,repeat_count,last_seen_at,linked_memory_id FROM learning_review WHERE status='pending' ORDER BY created_at DESC LIMIT ?", arrayOf(limit.coerceIn(1, 500).toString())).use { c ->
            while (c.moveToNext()) {
                val key = c.getString(2)
                val value = c.getString(3)
                val existingForKey = db.rawQuery("SELECT mem_value FROM memories WHERE mem_key=? LIMIT 1", arrayOf(key)).use { q -> if (q.moveToFirst()) q.getString(0) else null }
                val sameValueKey = if (existingForKey == null) {
                    db.rawQuery("SELECT mem_key FROM memories WHERE mem_value=? LIMIT 1", arrayOf(value)).use { q -> if (q.moveToFirst()) q.getString(0) else null }
                } else null
                val duplicateType = when {
                    existingForKey != null && existingForKey.trim() != value.trim() -> "same_key_conflict"
                    existingForKey != null -> "same_key_same_value"
                    sameValueKey != null -> "same_value_other_key"
                    else -> "none"
                }
                out.put(JSONObject().apply {
                    put("stableId", c.getString(0)); put("category", c.getString(1)); put("key", key); put("value", value)
                    put("sourceType", c.getString(4)); put("sourceRef", c.getString(5)); put("confidence", c.getDouble(6)); put("importance", c.getInt(7))
                    put("status", c.getString(8)); put("createdAt", c.getLong(9)); put("candidateType", c.getString(10))
                    put("verificationStatus", c.getString(11)); put("datasetId", c.getString(12)); put("tags", c.getString(13))
                    put("hasConflict", duplicateType == "same_key_conflict")
                    put("duplicateType", duplicateType)
                    put("existingValue", existingForKey ?: JSONObject.NULL)
                    put("existingValueKey", sameValueKey ?: JSONObject.NULL)
                    put("repeatCount", c.getInt(14)).put("lastSeenAt", c.getLong(15)).put("linkedMemoryId", c.getString(16))
                })
            }
        }
    }.onFailure { reportMemoryIssue("MemoryReviewReadFailed", "Learning review queue could not be read (${it.javaClass.simpleName}).") } }

    fun hasLearningOperation(operationId: String): Boolean = runCatching {
        readableDatabase.rawQuery("SELECT 1 FROM learning_history WHERE operation_id=? AND status='completed'", arrayOf(operationId)).use { it.moveToFirst() }
    }.getOrDefault(false)

    fun recordLearningOperation(operationId: String, sourceType: String, sourceRef: String, status: String, candidateCount: Int, skippedCount: Int, detailCode: String = ""): Boolean = runCatching {
        writableDatabase.insertWithOnConflict("learning_history", null, ContentValues().apply {
            put("operation_id", operationId.take(240)); put("source_type", sourceType.take(40)); put("source_ref", sourceRef.take(500))
            put("status", status.take(40)); put("candidate_count", candidateCount.coerceAtLeast(0)); put("skipped_count", skippedCount.coerceAtLeast(0))
            put("updated_at", System.currentTimeMillis()); put("detail_code", detailCode.take(80))
        }, SQLiteDatabase.CONFLICT_REPLACE) != -1L
    }.onFailure { reportMemoryIssue("LearningHistoryWriteFailed", "Learning state could not be saved (${it.javaClass.simpleName}).") }.getOrDefault(false)

    fun getLearningHistory(limit: Int = 250): JSONArray = JSONArray().also { out -> runCatching {
        readableDatabase.rawQuery("SELECT operation_id,source_type,source_ref,status,candidate_count,skipped_count,updated_at,detail_code FROM learning_history ORDER BY updated_at DESC LIMIT ?", arrayOf(limit.coerceIn(1, 2_000).toString())).use { c ->
            while (c.moveToNext()) out.put(JSONObject().put("operationId", c.getString(0)).put("sourceType", c.getString(1)).put("sourceRef", c.getString(2)).put("status", c.getString(3)).put("candidateCount", c.getInt(4)).put("skippedCount", c.getInt(5)).put("updatedAt", c.getLong(6)).put("detailCode", c.getString(7)))
        }
    }.onFailure { reportMemoryIssue("LearningHistoryReadFailed", "Learning history could not be read (${it.javaClass.simpleName}).") } }

    /**
     * Structured feedback/correction learning. Negative reactions are recorded but
     * never converted into factual claims; explicit factual corrections are linked
     * to affected memories/queries and routed through the review inbox.
     */
    fun recordCorrectionFeedback(
        requestId: String,
        targetType: String,
        targetId: String,
        targetMemoryId: String,
        query: String,
        signal: String,
        correctionText: String
    ): JSONObject {
        val analysis = CorrectionLearningPolicy.analyze(signal, correctionText)
        val now = System.currentTimeMillis()
        val queryHash = RetrievalDiagnosticsPolicy.queryHash(query)
        val signature = java.security.MessageDigest.getInstance("SHA-256")
            .digest("${analysis.kind}|${analysis.extractedKey.orEmpty()}|${analysis.extractedValue.orEmpty()}|${queryHash}".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val feedbackId = "fb_${signature.take(32)}"
        return runCatching {
            val db = writableDatabase
            val linkedMemory = targetMemoryId.ifBlank {
                analysis.extractedKey?.let { stableIdForMemoryKey(it) }.orEmpty()
            }
            var reviewCandidateId = ""
            if (analysis.shouldQueueFactReview && analysis.extractedKey != null && analysis.extractedValue != null) {
                val tags = JSONArray(listOf("correction", analysis.kind.name.lowercase(), "query:$queryHash")).toString()
                reviewCandidateId = enqueueLearningReview(
                    category = if (analysis.kind == CorrectionLearningPolicy.FeedbackKind.PREFERENCE_CORRECTION) "preference" else "correction",
                    key = analysis.extractedKey, value = analysis.extractedValue,
                    sourceRef = "feedback:$feedbackId|query:$queryHash", confidence = analysis.confidence,
                    importance = 8, sourceType = "explicit_correction", candidateType = "user_correction",
                    verificationStatus = "user_review_required", tags = tags,
                    stableId = "correction_${signature.take(32)}"
                ).orEmpty()
                if (linkedMemory.isNotBlank() && reviewCandidateId.isNotBlank()) {
                    db.update("learning_review", ContentValues().apply { put("linked_memory_id", linkedMemory.take(160)) }, "stable_id=?", arrayOf(reviewCandidateId))
                }
            }
            val existingFeedback = db.rawQuery("SELECT repeat_count,created_at FROM correction_feedback WHERE feedback_id=?", arrayOf(feedbackId)).use { c ->
                if (c.moveToFirst()) c.getInt(0) to c.getLong(1) else 0 to 0L
            }
            val existingRepeat = existingFeedback.first
            val firstCreatedAt = existingFeedback.second.takeIf { it > 0L } ?: now
            val status = when {
                analysis.shouldQueueFactReview && reviewCandidateId.isNotBlank() -> "queued_for_review"
                analysis.kind == CorrectionLearningPolicy.FeedbackKind.NEGATIVE_REACTION -> "needs_context"
                else -> "recorded"
            }
            val repeat = existingRepeat + 1
            db.insertWithOnConflict("correction_feedback", null, ContentValues().apply {
                put("feedback_id", feedbackId); put("request_id", requestId.take(120))
                put("target_type", targetType.take(40)); put("target_id", targetId.take(160))
                put("target_memory_id", linkedMemory.take(160)); put("query_hash", queryHash)
                put("signal", signal.take(240)); put("feedback_kind", analysis.kind.name)
                put("correction_text", analysis.correctionText.take(2_000))
                put("extracted_key", analysis.extractedKey.orEmpty().take(120))
                put("extracted_value", analysis.extractedValue.orEmpty().take(4_000))
                put("confidence", analysis.confidence); put("review_candidate_id", reviewCandidateId.take(160))
                put("status", status); put("created_at", firstCreatedAt); put("updated_at", now); put("repeat_count", repeat)
            }, SQLiteDatabase.CONFLICT_REPLACE)
            if (linkedMemory.isNotBlank()) {
                db.insertWithOnConflict("knowledge_relationships", null, ContentValues().apply {
                    put("stable_id", java.security.MessageDigest.getInstance("SHA-256").digest("$feedbackId|$linkedMemory|correction_feedback".toByteArray()).joinToString("") { "%02x".format(it) })
                    put("from_id", feedbackId); put("to_id", linkedMemory); put("relation_type", "correction_feedback")
                    put("source_ref", "feedback:$feedbackId"); put("created_at", now)
                }, SQLiteDatabase.CONFLICT_IGNORE)
            }
            JSONObject().put("ok", true).put("feedbackId", feedbackId)
                .put("kind", analysis.kind.name).put("repeatCount", repeat)
                .put("queuedForReview", reviewCandidateId.isNotBlank())
                .put("reviewCandidateId", reviewCandidateId).put("status", status)
                .put("explicitReplacement", analysis.explicitReplacement)
        }.getOrElse { error ->
            reportMemoryIssue("CorrectionFeedbackFailed", "Correction feedback could not be recorded (${error.javaClass.simpleName}).")
            JSONObject().put("ok", false).put("error", "Feedback could not be recorded")
        }
    }

    fun getCorrectionFeedback(limit: Int = 100): JSONArray = JSONArray().also { out -> runCatching {
        readableDatabase.rawQuery("SELECT feedback_id,request_id,target_type,target_id,target_memory_id,query_hash,feedback_kind,extracted_key,extracted_value,confidence,review_candidate_id,status,created_at,updated_at,repeat_count FROM correction_feedback ORDER BY updated_at DESC LIMIT ?", arrayOf(limit.coerceIn(1, 500).toString())).use { c ->
            while (c.moveToNext()) out.put(JSONObject()
                .put("feedbackId", c.getString(0)).put("requestId", c.getString(1)).put("targetType", c.getString(2))
                .put("targetId", c.getString(3)).put("targetMemoryId", c.getString(4)).put("queryHash", c.getString(5))
                .put("kind", c.getString(6)).put("extractedKey", c.getString(7)).put("extractedValue", c.getString(8))
                .put("confidence", c.getDouble(9)).put("reviewCandidateId", c.getString(10)).put("status", c.getString(11))
                .put("createdAt", c.getLong(12)).put("updatedAt", c.getLong(13)).put("repeatCount", c.getInt(14)))
        }
    }.onFailure { reportMemoryIssue("CorrectionFeedbackReadFailed", "Correction feedback could not be read (${it.javaClass.simpleName}).") } }

    fun setLearningConfig(key: String, value: String): Boolean {
        if (key.isBlank() || key.length > 100 || value.length > 8_000 || MemoryStoragePolicy.appearsToContainSecret(value)) return false
        return runCatching { writableDatabase.insertWithOnConflict("learning_config", null, ContentValues().apply {
            put("config_key", key); put("config_value", value); put("updated_at", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_REPLACE) != -1L }.getOrDefault(false)
    }

    fun getLearningConfig(): JSONObject = JSONObject().also { out -> runCatching {
        readableDatabase.rawQuery("SELECT config_key,config_value FROM learning_config ORDER BY config_key", null).use { c -> while (c.moveToNext()) out.put(c.getString(0), c.getString(1)) }
    } }

    fun getLearningSystemStatus(): JSONObject = runCatching {
        val db = readableDatabase
        fun count(sql: String, args: Array<String>? = null): Long = db.rawQuery(sql, args).use { if (it.moveToFirst()) it.getLong(0) else 0L }
        val latest = getLearningHistory(1).optJSONObject(0)
        JSONObject().put("state", "available")
            .put("description", "Local knowledge learning and retrieval; it does not train external model weights.")
            .put("permanentRecords", count("SELECT COUNT(*) FROM memories"))
            .put("pendingReviewCandidates", count("SELECT COUNT(*) FROM learning_review WHERE status='pending'"))
            .put("learningOperations", count("SELECT COUNT(*) FROM learning_history"))
            .put("temporaryMemories", count("SELECT COUNT(*) FROM temporary_memories WHERE expires_at>?", arrayOf(System.currentTimeMillis().toString())))
            .put("datasets", count("SELECT COUNT(*) FROM working_datasets"))
            .put("indexedRecords", count("SELECT COUNT(*) FROM memory_vectors"))
            .put("lastOperation", latest ?: JSONObject.NULL)
            .put("sources", JSONObject().put("userConversationCandidates", "enabled_review_required")
                .put("aiResponseCandidates", "enabled_unverified_review_required")
                .put("userImportedTextDatasets", "enabled_permanent_memory")
                .put("authorizedDriveArchives", "available_on_verified_retrieval")
                .put("privateMode", "isolated_excluded"))
    }.getOrElse { error ->
        reportMemoryIssue("LearningStatusFailed", "Learning system status could not be read (${error.javaClass.simpleName}).")
        JSONObject().put("state", "unknown")
    }

    fun currentSchemaVersion(): Int = runCatching { readableDatabase.version }.getOrDefault(0)

    fun saveKnowledgeRelationship(fromId: String, toId: String, relationType: String, sourceRef: String = ""): Boolean {
        if (fromId.isBlank() || toId.isBlank() || fromId == toId) return false
        val id = java.security.MessageDigest.getInstance("SHA-256").digest("$fromId|$toId|$relationType".toByteArray()).joinToString("") { "%02x".format(it) }
        return runCatching { writableDatabase.insertWithOnConflict("knowledge_relationships", null, ContentValues().apply {
            put("stable_id", id); put("from_id", fromId.take(160)); put("to_id", toId.take(160)); put("relation_type", relationType.take(60)); put("source_ref", sourceRef.take(500)); put("created_at", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_IGNORE) != -1L }.getOrDefault(false)
    }

    fun stableIdForMemoryKey(key: String): String? = runCatching {
        readableDatabase.rawQuery("SELECT stable_id FROM memories WHERE mem_key=?", arrayOf(key)).use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()

    fun saveTemporaryMemory(key: String, value: String, sourceRef: String, ttlMs: Long = MemoryLifecyclePolicy.TEMPORARY_MEMORY_TTL_MS): String? {
        val cleanKey = key.trim().take(120); val cleanValue = value.trim().take(8_000)
        if (cleanKey.isBlank() || cleanValue.isBlank() || MemoryStoragePolicy.appearsToContainSecret("$cleanKey\n$cleanValue")) return null
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest("${cleanKey.lowercase()}|${cleanValue.lowercase()}".toByteArray()).joinToString("") { "%02x".format(it) }
        return runCatching {
            val now = System.currentTimeMillis(); val id = digest.take(40)
            writableDatabase.insertWithOnConflict("temporary_memories", null, ContentValues().apply {
                put("stable_id", id); put("mem_key", cleanKey); put("mem_value", cleanValue); put("source_ref", sourceRef.take(500))
                put("created_at", now); put("expires_at", now + ttlMs.coerceIn(MemoryLifecyclePolicy.DAY_MS, 365L * MemoryLifecyclePolicy.DAY_MS)); put("content_hash", digest)
            }, SQLiteDatabase.CONFLICT_REPLACE)
            id
        }.onFailure { reportMemoryIssue("TemporaryMemoryWriteFailed", "Temporary memory was not saved (${it.javaClass.simpleName}).") }.getOrNull()
    }

    fun findTemporaryMemories(query: String = "", limit: Int = 10, now: Long = System.currentTimeMillis()): JSONArray = JSONArray().also { out -> runCatching {
        writableDatabase.delete("temporary_memories", "expires_at<=?", arrayOf(now.toString()))
        val terms = query.trim().split(Regex("\\s+")).filter(String::isNotBlank).take(12)
        val where = if (terms.isEmpty()) " WHERE expires_at>?" else " WHERE expires_at>? AND (mem_key LIKE ? OR mem_value LIKE ?)"
        val args = if (terms.isEmpty()) arrayOf(now.toString(), limit.coerceIn(1, 50).toString()) else arrayOf(now.toString(), "%${terms.joinToString("%")}%", "%${terms.joinToString("%")}%", limit.coerceIn(1, 50).toString())
        readableDatabase.rawQuery("SELECT stable_id,mem_key,mem_value,source_ref,created_at,expires_at FROM temporary_memories$where ORDER BY created_at DESC LIMIT ?", args).use { c ->
            while (c.moveToNext()) out.put(JSONObject().put("stableId", c.getString(0)).put("key", c.getString(1)).put("value", c.getString(2)).put("sourceRef", c.getString(3)).put("createdAt", c.getLong(4)).put("expiresAt", c.getLong(5)))
        }
    }.onFailure { reportMemoryIssue("TemporaryMemoryReadFailed", "Temporary memory retrieval failed (${it.javaClass.simpleName}).") } }

    fun deleteTemporaryMemory(id: String): Boolean = runCatching { writableDatabase.delete("temporary_memories", "stable_id=?", arrayOf(id)) == 1 }.getOrDefault(false)

    fun reviewLearningCandidate(id: String, decision: String, editedCategory: String? = null, editedKey: String? = null, editedValue: String? = null): Boolean = runCatching {
        synchronized(writeLock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                val item = db.rawQuery("SELECT category,mem_key,mem_value,source_type,source_ref,confidence,importance,status,dataset_id,tags,candidate_type FROM learning_review WHERE stable_id=?", arrayOf(id)).use { c ->
                    if (!c.moveToFirst()) null else JSONObject().put("category", c.getString(0)).put("key", c.getString(1)).put("value", c.getString(2))
                        .put("sourceType", c.getString(3)).put("sourceRef", c.getString(4)).put("confidence", c.getDouble(5)).put("importance", c.getInt(6)).put("status", c.getString(7))
                        .put("datasetId", c.getString(8)).put("tags", c.getString(9)).put("candidateType", c.getString(10))
                } ?: return@synchronized false
                val status = when (decision.lowercase()) { "approve" -> "approved"; "reject" -> "rejected"; "delete" -> "deleted"; else -> return@synchronized false }
                if (item.optString("status") != "pending") return@synchronized false
                if (status == "approved") {
                    val key = (editedKey ?: item.optString("key")).trim()
                    val value = (editedValue ?: item.optString("value")).trim()
                    if (key.isBlank() || value.isBlank() || MemoryStoragePolicy.appearsToContainSecret("$key\n$value")) return@synchronized false
                    val sourceType = when (item.optString("sourceType")) {
                        "ai_response_unverified" -> "user_approved_ai"
                        "cloud_dataset_unverified" -> "user_approved_cloud"
                        else -> "explicit_user"
                    }
                    // An explicit review approval/conflict resolution is authoritative over
                    // an older permanent value with the same key.
                    val existingValue = db.rawQuery("SELECT mem_value FROM memories WHERE mem_key=? LIMIT 1", arrayOf(key)).use { q -> if (q.moveToFirst()) q.getString(0) else null }
                    val isConflict = existingValue != null && existingValue.trim() != value.trim()
                    val effectiveSource = if (isConflict) "explicit_correction" else sourceType
                    // A user-approved conflict is authoritative over any prior source
                    // rank (including a previous correction), so use full confidence.
                    val approvedConfidence = if (isConflict) 1.0 else item.optDouble("confidence").coerceAtLeast(0.75)
                    if (!saveFact(editedCategory ?: item.optString("category"), key, value, item.optInt("importance"),
                            sourceType = effectiveSource, sourceRef = item.optString("sourceRef"),
                            confidence = approvedConfidence, datasetId = item.optString("datasetId"),
                            verificationStatus = "user_verified", tags = item.optString("tags", "[]"))) return@synchronized false
                    val persisted = db.rawQuery("SELECT mem_value FROM memories WHERE mem_key=?", arrayOf(key)).use { q -> if (q.moveToFirst()) q.getString(0) else null }
                    if (persisted == null || persisted.trim() != value.trim()) return@synchronized false
                    val linkedId = stableIdForMemoryKey(key).orEmpty()
                    db.update("memory_conflicts", ContentValues().apply {
                        put("status", "resolved"); put("resolved_at", System.currentTimeMillis()); put("resolution", "approved_review")
                    }, "mem_key=? AND status='needs_review'", arrayOf(key))
                    db.update("correction_feedback", ContentValues().apply {
                        put("status", "resolved"); put("updated_at", System.currentTimeMillis()); put("review_candidate_id", id)
                    }, "(review_candidate_id=? OR extracted_key=?) AND status IN ('queued_for_review','needs_context','recorded')", arrayOf(id, key))
                    db.update("learning_review", ContentValues().apply { put("linked_memory_id", linkedId) }, "stable_id=?", arrayOf(id))
                }
                val reviewedAt = System.currentTimeMillis()
                val changed = db.update("learning_review", ContentValues().apply {
                    put("status", status); put("reviewed_at", reviewedAt)
                    if (status == "approved") put("verification_status", "user_verified")
                }, "stable_id=? AND status='pending'", arrayOf(id)) == 1
                if (changed) {
                    db.insertWithOnConflict("learning_history", null, ContentValues().apply {
                        put("operation_id", "review:$id:$status"); put("source_type", "learning_review"); put("source_ref", id)
                        put("status", "completed"); put("candidate_count", if (status == "approved") 1 else 0); put("skipped_count", 0)
                        put("updated_at", reviewedAt); put("detail_code", status)
                    }, SQLiteDatabase.CONFLICT_REPLACE)
                    db.setTransactionSuccessful()
                }
                changed
            } finally { db.endTransaction() }
        }
    }.onFailure { reportMemoryIssue("MemoryReviewWriteFailed", "Learning review action failed (${it.javaClass.simpleName}).") }.getOrDefault(false)

    fun persistWorkingDataset(name: String, mimeType: String, content: ByteArray, metadata: JSONObject = JSONObject()): String? {
        if (name.isBlank() || content.isEmpty() || content.size > 32 * 1024 * 1024) return null
        val normalizedMetadata = JSONObject()
            .put("allowInjection", metadata.optBoolean("allowInjection", true))
            // The local payload is a temporary staging copy for a verified Drive upload.
            .put("retainLocal", true)
            .put("stagingRetention", "7_days_after_verified_upload")
            .put("localCopyExpired", false)
            .put("normalization", "original_bytes_preserved; index_text_nfkc_whitespace_normalized")
        return runCatching { synchronized(writeLock) {
            val db = writableDatabase; val id = UUID.randomUUID().toString(); val now = System.currentTimeMillis()
            val hash = sha256Hex(content)
            val encoded = LosslessCompressionCodec.encode(content)
            val storedBytes = encoded.bytes
            normalizedMetadata
                .put("contentCodec", encoded.codec)
                .put("contentFormatVersion", encoded.version)
                .put("contentContainer", "syna-lossless-container")
                .put("originalSize", encoded.originalSize)
                .put("storedSize", storedBytes.size)
                .put("contentSha256", encoded.sha256)
            db.beginTransaction()
            try {
                db.insertOrThrow("working_datasets", null, ContentValues().apply {
                    put("stable_id", id); put("name", name.take(240)); put("mime_type", mimeType.take(160)); put("content", storedBytes)
                    put("sha256", hash); put("created_at", now)
                    // First archive attempt is immediate. No 7-day deletion timer exists until verification.
                    put("archive_at", 0L); put("expires_at", MemoryLifecyclePolicy.initialDatasetExpiresAt())
                    put("status", "uploading"); put("destination", "google_drive"); put("metadata", normalizedMetadata.toString())
                    put("verified_at", 0L); put("local_deleted_at", 0L)
                })
                indexDatasetChunks(db, id, content, name, mimeType, now)
                if (durableStorageBytes() > storageBudgetBytes) return@runCatching null
                db.setTransactionSuccessful(); id
            } finally { db.endTransaction() }
        } }.onFailure { reportMemoryIssue("DatasetPersistFailed", "Imported dataset was not persisted (${it.javaClass.simpleName}).") }.getOrNull()
    }

    /** Updates only the explicit injection policy for a working dataset. */
    fun updateDatasetMetadata(id: String, patch: JSONObject): Boolean = runCatching { synchronized(writeLock) {
        val db = writableDatabase
        val raw = db.rawQuery("SELECT metadata FROM working_datasets WHERE stable_id=?", arrayOf(id)).use { c ->
            if (!c.moveToFirst()) null else c.getString(0)
        } ?: return@synchronized false
        val merged = runCatching { JSONObject(raw.ifBlank { "{}" }) }.getOrDefault(JSONObject())
        if (patch.has("allowInjection")) merged.put("allowInjection", patch.optBoolean("allowInjection"))
        if (patch.has("retainLocal")) merged.put("retainLocalRequested", patch.optBoolean("retainLocal"))
        merged.put("retainLocal", true)
        db.update("working_datasets", ContentValues().apply { put("metadata", merged.toString()) }, "stable_id=?", arrayOf(id)) == 1
    } }.getOrDefault(false)

    /**
     * Explicitly removes only the local staging payload after verified archive upload.
     * The authoritative Drive original, archive_history and Permanent Learning Memory are untouched.
     */
    fun deleteWorkingDatasetLocalCopy(id: String, now: Long = System.currentTimeMillis()): Boolean = runCatching { synchronized(writeLock) {
        val db = writableDatabase
        val row = db.rawQuery("SELECT status,length(content),metadata FROM working_datasets WHERE stable_id=?", arrayOf(id)).use { c ->
            if (!c.moveToFirst()) null else Triple(c.getString(0), c.getLong(1), c.getString(2))
        } ?: return@synchronized false
        if (!MemoryLifecyclePolicy.canDeleteDatasetLocalCopy(row.first, row.second)) return@synchronized false
        val metadata = runCatching { JSONObject(row.third.ifBlank { "{}" }) }.getOrDefault(JSONObject())
        metadata.put("localCopyExpired", true).put("localCopyDeletedByUser", true).put("localDeletedAt", now)
        val updated = db.update(
            "working_datasets",
            ContentValues().apply { put("content", byteArrayOf()); put("metadata", metadata.toString()); put("local_deleted_at", now) },
            "stable_id=? AND status='archived' AND length(content)>0",
            arrayOf(id)
        ) == 1
        if (updated) runCatching {
            db.delete("dataset_chunks", "dataset_id=?", arrayOf(id))
            diagnostics?.recordEvent("EVENT", "INFO", "MemoryArchive", "DatasetLocalCopyDeleted", "Temporary local dataset staging copy was deleted; Drive original was preserved", metadata = JSONObject().put("datasetId", id).put("deletedAt", now).toString())
        }
        updated
    } }.onFailure { reportMemoryIssue("DatasetLocalDeletionFailed", "Local dataset staging copy could not be deleted (${it.javaClass.simpleName}).") }.getOrDefault(false)

    /** Removes only temporary local staging copies after the 7-day post-verification window. */
    fun purgeExpiredWorkingDatasetContent(now: Long = System.currentTimeMillis()): Int = runCatching { synchronized(writeLock) {
        val db = writableDatabase
        val expired = mutableListOf<String>()
        db.rawQuery("SELECT stable_id FROM working_datasets WHERE status='archived' AND expires_at>0 AND expires_at<=? AND length(content)>0", arrayOf(now.toString())).use { c ->
            while (c.moveToNext()) expired += c.getString(0)
        }
        if (expired.isEmpty()) return@synchronized 0
        var removed = 0
        db.beginTransaction()
        try {
            for (id in expired) {
                val row = db.rawQuery("SELECT status,expires_at,length(content),metadata FROM working_datasets WHERE stable_id=? AND length(content)>0", arrayOf(id)).use { c ->
                    if (!c.moveToFirst()) null else listOf(c.getString(0), c.getLong(1), c.getLong(2), c.getString(3))
                } ?: continue
                if (!MemoryLifecyclePolicy.shouldPurgeDatasetStagingCopy(row[0] as String, row[1] as Long, row[2] as Long, now)) continue
                val metadata = runCatching { JSONObject((row[3] as String).ifBlank { "{}" }) }.getOrDefault(JSONObject())
                metadata.put("localCopyExpired", true).put("localCopyDeletedByUser", false).put("localDeletedAt", now)
                val purged = db.update(
                    "working_datasets",
                    ContentValues().apply { put("content", byteArrayOf()); put("metadata", metadata.toString()); put("local_deleted_at", now) },
                    "stable_id=? AND status='archived' AND expires_at>0 AND expires_at<=? AND length(content)>0",
                    arrayOf(id, now.toString())
                )
                if (purged > 0) db.delete("dataset_chunks", "dataset_id=?", arrayOf(id))
                removed += purged
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        if (removed > 0) runCatching {
            diagnostics?.recordEvent("EVENT", "INFO", "MemoryArchive", "DatasetStagingCopyExpired", "Expired temporary local dataset staging copies were removed; Drive originals and permanent memories were preserved", metadata = JSONObject().put("removed", removed).put("deletedAt", now).put("reason", "seven_day_post_verification_expiry").toString())
        }
        removed
    } }.onFailure { reportMemoryIssue("DatasetLocalCopyCleanupFailed", "Expired local dataset copy cleanup failed (${it.javaClass.simpleName}).") }.getOrDefault(0)

    fun listWorkingDatasets(limit: Int = 200): JSONArray = JSONArray().also { out -> runCatching {
        val now = System.currentTimeMillis()
        readableDatabase.rawQuery("SELECT stable_id,name,mime_type,sha256,created_at,archive_at,expires_at,status,destination,remote_id,attempts,last_error,metadata,length(content),verified_at,local_deleted_at FROM working_datasets ORDER BY created_at DESC LIMIT ?", arrayOf(limit.coerceIn(1, 500).toString())).use { c ->
            while (c.moveToNext()) {
                val status = c.getString(7)
                val metadataText = c.getString(12)
                val meta = runCatching { JSONObject(metadataText.ifBlank { "{}" }) }.getOrDefault(JSONObject())
                val storedBytes = c.getLong(13)
                val sizeBytes = if (storedBytes > 0L) meta.optLong("originalSize", storedBytes) else 0L
                val expiresAt = c.getLong(6)
                val localRetentionActive = status == "archived" && storedBytes > 0L && expiresAt > 0L
                out.put(JSONObject().apply {
                    put("id", c.getString(0)); put("name", c.getString(1)); put("mimeType", c.getString(2)); put("sha256", c.getString(3)); put("createdAt", c.getLong(4))
                    put("archiveAt", c.getLong(5)); put("expiresAt", expiresAt); put("status", status); put("destination", c.getString(8)); put("remoteId", c.getString(9))
                    put("attempts", c.getInt(10)); put("lastError", c.getString(11)); put("metadata", c.getString(12)); put("sizeBytes", sizeBytes)
                    put("verifiedAt", c.getLong(14)); put("localDeletedAt", c.getLong(15)); put("hasLocalCopy", storedBytes > 0L)
                    put("localCopyExpiresAt", if (localRetentionActive) expiresAt else 0L)
                    put("remainingDays", if (localRetentionActive) MemoryLifecyclePolicy.remainingDays(expiresAt, now) else 0)
                })
            }
        }
    }.onFailure { reportMemoryIssue("DatasetListFailed", "Dataset status could not be read (${it.javaClass.simpleName}).") } }

    data class DatasetToArchive(
        val id: String, val name: String, val mimeType: String, val content: ByteArray,
        val sha256: String, val destination: String, val createdAt: Long,
        val metadata: JSONObject = JSONObject()
    )

    /** Decodes a versioned lossless container or a legacy raw row and verifies its original SHA-256. */
    private fun decodeDatasetContent(stored: ByteArray, expectedSha256: String): ByteArray? {
        if (stored.isEmpty()) return null
        val raw = LosslessCompressionCodec.decode(stored) ?: return null
        if (expectedSha256.isNotBlank() && !sha256Hex(raw).equals(expectedSha256, true)) {
            raw.fill(0)
            return null
        }
        return raw
    }

    private fun datasetRowToArchive(c: android.database.Cursor): DatasetToArchive? {
        val stored = c.getBlob(3) ?: return null
        val raw = decodeDatasetContent(stored, c.getString(4)) ?: return null
        val metadata = if (c.columnCount > 7) runCatching {
            JSONObject(c.getString(7).ifBlank { "{}" })
        }.getOrDefault(JSONObject()) else JSONObject()
        return DatasetToArchive(c.getString(0), c.getString(1), c.getString(2), raw, c.getString(4), c.getString(5), c.getLong(6), metadata)
    }

    /** Indexes normalized, structure-preserving chunks and vectors without replacing the original payload. */
    private fun indexDatasetChunks(db: SQLiteDatabase, datasetId: String, raw: ByteArray, name: String, mimeType: String, now: Long) {
        val extension = name.substringAfterLast('.', "").lowercase()
        val textLike = mimeType.lowercase().startsWith("text/") || mimeType.lowercase().contains("json") ||
            mimeType.lowercase().contains("xml") || extension in setOf("txt", "md", "csv", "json", "xml", "log")
        if (!textLike || raw.size > 8 * 1024 * 1024) return
        val text = runCatching {
            Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(raw)).toString()
        }.getOrNull() ?: return
        if (MemoryStoragePolicy.appearsToContainSecret(text)) return
        val chunks = ContentChunker.chunk(TextNormalizer.normalizeLineEndings(text), ContentChunker.DEFAULT_MAX_CHARS).take(5_000)
        db.delete("dataset_chunks", "dataset_id=?", arrayOf(datasetId))
        chunks.forEach { chunk ->
            db.insertWithOnConflict("dataset_chunks", null, ContentValues().apply {
                put("dataset_id", datasetId); put("chunk_index", chunk.index); put("start_offset", chunk.start)
                put("end_offset", chunk.end); put("chunk_sha256", chunk.sha256)
                put("vector", LocalVectorIndex.encode(chunk.text)); put("dimensions", LocalVectorIndex.DIMENSIONS)
                put("created_at", now)
            }, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    fun getWorkingDataset(id: String): DatasetToArchive? = runCatching {
        readableDatabase.rawQuery("SELECT stable_id,name,mime_type,content,sha256,destination,created_at,metadata FROM working_datasets WHERE stable_id=? LIMIT 1", arrayOf(id)).use { c ->
            if (!c.moveToFirst()) null else datasetRowToArchive(c)
        }
    }.getOrNull()

    /** Immediate upload queue: no first-upload delay; failed uploads retain local staging content and retry safely. */
    fun dueDatasets(now: Long = System.currentTimeMillis(), limit: Int = 10): List<DatasetToArchive> = runCatching {
        buildList {
            readableDatabase.rawQuery(
                "SELECT stable_id,name,mime_type,content,sha256,destination,created_at,metadata FROM working_datasets WHERE status IN ('uploading','failed','pending_archive','retry') AND length(content)>0 ORDER BY created_at ASC LIMIT ?",
                arrayOf(limit.coerceIn(1, 25).toString())
            ).use { c ->
                while (c.moveToNext()) datasetRowToArchive(c)?.let { add(it) }
            }
        }
    }.getOrElse { reportMemoryIssue("DatasetDueReadFailed", "Due upload records could not be read (${it.javaClass.simpleName})."); emptyList() }

    fun markDatasetUploading(id: String): Boolean = runCatching {
        writableDatabase.execSQL("UPDATE working_datasets SET status='uploading', last_error='' WHERE stable_id=? AND status IN ('failed','pending_archive','retry')", arrayOf(id))
        true
    }.getOrDefault(false)

    fun markDatasetArchiveVerified(id: String, remoteId: String, verifiedSha256: String): Boolean = runCatching { synchronized(writeLock) {
        val db = writableDatabase; db.beginTransaction()
        try {
            val current = db.rawQuery("SELECT name,sha256,destination,metadata,status,remote_id,expires_at FROM working_datasets WHERE stable_id=?", arrayOf(id)).use { c ->
                if (!c.moveToFirst()) null else listOf(
                    c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getString(5),
                    c.getLong(6)
                )
            } ?: return@synchronized false
            val name = current[0] as String
            val expectedSha = current[1] as String
            val destination = current[2] as String
            val rawMetadata = current[3] as String
            val currentStatus = current[4] as String
            val currentRemoteId = current[5] as String
            val currentExpiresAt = current[6] as Long
            if (remoteId.isBlank() || !expectedSha.equals(verifiedSha256, true)) return@synchronized false
            if (currentStatus == "archived") {
                // Duplicate verification is idempotent and must never extend the 7-day retention window.
                // A legacy row may lack verified_at yet still be archived under the same remote id.
                val alreadyVerified = currentRemoteId == remoteId
                if (alreadyVerified) { db.setTransactionSuccessful(); return@synchronized true }
                return@synchronized false
            }
            if (!MemoryLifecyclePolicy.isDatasetUploadDue(currentStatus)) return@synchronized false
            val now = System.currentTimeMillis()
            db.insertWithOnConflict("archive_history", null, ContentValues().apply {
                put("stable_id", id); put("name", name); put("destination", destination)
                put("remote_id", remoteId); put("content_sha256", verifiedSha256); put("archived_at", now); put("verified", 1)
            }, SQLiteDatabase.CONFLICT_REPLACE)
            val metadata = runCatching { JSONObject(rawMetadata.ifBlank { "{}" }) }.getOrDefault(JSONObject())
            // The 7-day staging-retention timer starts only now, after successful upload and SHA-256 readback.
            val retentionExpiresAt = MemoryLifecyclePolicy.datasetRetentionAfterVerification(currentStatus, currentExpiresAt, now)
            metadata.put("localCopyRetained", true).put("localCopyExpired", false)
                .put("stagingRetentionStartedAt", now).put("localRetentionExpiresAt", retentionExpiresAt)
            val values = ContentValues().apply {
                put("status", "archived"); put("remote_id", remoteId); put("last_error", ""); put("metadata", metadata.toString())
                put("expires_at", retentionExpiresAt); put("verified_at", now); put("archive_at", now)
                // Local staging content is retained until expiry or explicit user deletion.
            }
            val updated = db.update("working_datasets", values, "stable_id=? AND sha256=? AND status IN ('uploading','failed','pending_archive','retry')", arrayOf(id, expectedSha)) == 1
            if (updated) db.setTransactionSuccessful()
            updated
        } finally { db.endTransaction() }
    } }.onFailure { reportMemoryIssue("DatasetArchiveCommitFailed", "Verified archive could not be committed (${it.javaClass.simpleName}).") }.getOrDefault(false)

    fun recordDatasetArchiveFailure(id: String, reason: String, countAttempt: Boolean = true): Boolean = runCatching {
        val safeReason = reason.take(300)
        if (countAttempt) {
            writableDatabase.execSQL(
                "UPDATE working_datasets SET status='failed',attempts=attempts+1,last_error=? WHERE stable_id=? AND status IN ('uploading','failed','pending_archive','retry')",
                arrayOf(safeReason, id)
            )
        } else {
            writableDatabase.execSQL(
                "UPDATE working_datasets SET status='failed',last_error=? WHERE stable_id=? AND status IN ('uploading','failed','pending_archive','retry')",
                arrayOf(safeReason, id)
            )
        }
        true
    }.getOrDefault(false)

    private data class ExistingLocalArchive(
        val status: String, val contentBytes: Long, val sha256: String, val remoteId: String, val metadata: String
    )

    /**
     * Rebuilds local, metadata-only archive index rows from a discovered SYNA cloud
     * manifest. This is safe after a full local reset or cache loss: it never
     * downloads payloads, never overwrites retained local staging content, and never
     * deletes or re-uploads authoritative Drive archives.
     */
    internal fun importDiscoveredCloudArchives(account: Int, archives: List<DriveManifest.DiscoveredArchive>): Int {
        if (account !in 1..2 || archives.isEmpty()) return 0
        return runCatching { synchronized(writeLock) {
            val db = writableDatabase
            var imported = 0
            db.beginTransaction()
            try {
                for (archive in archives) {
                    val datasetId = archive.datasetId.trim()
                    val fileId = archive.fileId.trim()
                    if (datasetId.isBlank() || fileId.isBlank() || !DriveManifest.isSha256(archive.sha256)) continue
                    if (archive.sourceReference != "drive:$account:$fileId") continue
                    val now = System.currentTimeMillis()
                    val archivedAt = archive.archivedAt.takeIf { it > 0L } ?: now
                    val createdAt = archive.createdAt.takeIf { it > 0L } ?: archivedAt
                    val cloudMetadata = runCatching { JSONObject(archive.metadata.toString()) }.getOrDefault(JSONObject()).apply {
                        put("cloudDiscovered", true)
                        put("cloudAccount", account)
                        put("cloudFileId", fileId)
                        put("cloudSourceReference", archive.sourceReference)
                        put("allowInjection", false)
                    }
                    val existing = db.rawQuery(
                        "SELECT status,length(content),sha256,remote_id,metadata FROM working_datasets WHERE stable_id=? LIMIT 1",
                        arrayOf(datasetId)
                    ).use { c ->
                        if (!c.moveToFirst()) null else ExistingLocalArchive(
                            c.getString(0), c.getLong(1), c.getString(2), c.getString(3), c.getString(4)
                        )
                    }
                    if (existing == null) {
                        val inserted = db.insertWithOnConflict("working_datasets", null, ContentValues().apply {
                            put("stable_id", datasetId); put("name", archive.name.take(240)); put("mime_type", archive.mimeType.take(160))
                            put("content", byteArrayOf()); put("sha256", archive.sha256.lowercase())
                            put("created_at", createdAt); put("archive_at", archivedAt); put("expires_at", 0L)
                            put("status", "archived"); put("destination", "google_drive"); put("remote_id", archive.sourceReference)
                            put("attempts", 0); put("last_error", ""); put("metadata", cloudMetadata.toString())
                            put("verified_at", archivedAt); put("local_deleted_at", 0L)
                        }, SQLiteDatabase.CONFLICT_IGNORE)
                        if (inserted != -1L) imported++
                    } else if (existing.status == "archived" && existing.contentBytes == 0L &&
                        existing.sha256.equals(archive.sha256, true) && existing.remoteId != archive.sourceReference) {
                        // Update only the cloud slot reference on a metadata-only row after
                        // the same archive is rediscovered through another account slot.
                        val existingMeta = runCatching { JSONObject(existing.metadata.ifBlank { "{}" }) }.getOrDefault(JSONObject())
                        cloudMetadata.keys().forEach { key ->
                            if (!existingMeta.has(key)) existingMeta.put(key, cloudMetadata.opt(key))
                        }
                        existingMeta.put("cloudAccount", account).put("cloudFileId", fileId)
                            .put("cloudSourceReference", archive.sourceReference).put("cloudDiscovered", true)
                        val updated = db.update(
                            "working_datasets",
                            ContentValues().apply {
                                put("remote_id", archive.sourceReference)
                                put("metadata", existingMeta.toString())
                            },
                            "stable_id=? AND status='archived' AND length(content)=0",
                            arrayOf(datasetId)
                        )
                        if (updated > 0) imported++
                    }
                    val history = db.rawQuery(
                        "SELECT content_sha256,remote_id FROM archive_history WHERE stable_id=? LIMIT 1",
                        arrayOf(datasetId)
                    ).use { c -> if (!c.moveToFirst()) null else c.getString(0) to c.getString(1) }
                    if (history == null) {
                        db.insertWithOnConflict("archive_history", null, ContentValues().apply {
                            put("stable_id", datasetId); put("name", archive.name.take(240)); put("destination", "google_drive")
                            put("remote_id", archive.sourceReference); put("content_sha256", archive.sha256.lowercase())
                            put("archived_at", archivedAt); put("verified", 1)
                        }, SQLiteDatabase.CONFLICT_IGNORE)
                    } else if (history.first.equals(archive.sha256, true) && history.second != archive.sourceReference) {
                        db.update(
                            "archive_history",
                            ContentValues().apply { put("remote_id", archive.sourceReference) },
                            "stable_id=? AND content_sha256=?",
                            arrayOf(datasetId, history.first)
                        )
                    }
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            imported
        } }.onFailure { reportMemoryIssue("CloudArchiveIndexImportFailed", "Discovered Drive archive metadata could not be indexed (${it.javaClass.simpleName}).") }.getOrDefault(0)
    }

    // Internal permanent-memory search cache (rebuildable; not the Drive retrieval cache).
    fun putSearchCache(key: String, payload: ByteArray, sourceDataset: String = ""): Boolean {
        if (key.isBlank() || payload.size > 8 * 1024 * 1024) return false
        val now = System.currentTimeMillis()
        return runCatching { writableDatabase.insertWithOnConflict("retrieval_cache", null, ContentValues().apply {
            put("cache_key", key.take(240)); put("payload", payload); put("source_dataset", sourceDataset.take(120)); put("created_at", now)
            put("expires_at", MemoryLifecyclePolicy.cacheExpiry(now)); put("last_accessed_at", now); put("access_count", 0)
        }, SQLiteDatabase.CONFLICT_REPLACE) != -1L }.getOrDefault(false)
    }

    fun getSearchCache(key: String, now: Long = System.currentTimeMillis()): ByteArray? {
        deleteExpiredSearchCache(now)
        return runCatching {
            writableDatabase.rawQuery("SELECT payload FROM retrieval_cache WHERE cache_key=? AND expires_at>?", arrayOf(key, now.toString())).use { c ->
                if (!c.moveToFirst()) null else c.getBlob(0).also { writableDatabase.execSQL("UPDATE retrieval_cache SET last_accessed_at=?,access_count=access_count+1 WHERE cache_key=?", arrayOf(now, key)) }
            }
        }.getOrNull()
    }

    fun deleteExpiredSearchCache(now: Long = System.currentTimeMillis()): Int = runCatching {
        writableDatabase.delete("retrieval_cache", "expires_at<=?", arrayOf(now.toString()))
    }.getOrDefault(0)

    data class CachedCloudDataset(
        val remoteReference: String, val datasetId: String, val name: String, val mimeType: String,
        val sha256: String, val payload: ByteArray, val cachedAt: Long, val expiresAt: Long
    )

    /** Stores only a downloaded payload whose SHA-256 was already verified; 3-day timer starts now. */
    fun putCloudRetrievalCache(
        remoteReference: String, datasetId: String, name: String, mimeType: String,
        sha256: String, payload: ByteArray, now: Long = System.currentTimeMillis()
    ): Boolean {
        if (remoteReference.isBlank() || datasetId.isBlank() || payload.isEmpty() || payload.size > 32 * 1024 * 1024) return false
        if (!sha256Hex(payload).equals(sha256.trim(), ignoreCase = true)) return false
        return runCatching { writableDatabase.insertWithOnConflict("cloud_retrieval_cache", null, ContentValues().apply {
            put("remote_reference", remoteReference.take(300)); put("dataset_id", datasetId.take(120)); put("name", name.take(240))
            put("mime_type", mimeType.take(160)); put("payload", payload); put("sha256", sha256.trim().lowercase())
            put("cached_at", now); put("expires_at", MemoryLifecyclePolicy.cacheExpiry(now)); put("last_accessed_at", now); put("access_count", 0)
        }, SQLiteDatabase.CONFLICT_REPLACE) != -1L }.getOrDefault(false)
    }

    fun getCloudRetrievalCache(remoteReference: String, now: Long = System.currentTimeMillis()): CachedCloudDataset? {
        deleteExpiredCloudRetrievalCache(now)
        return runCatching {
            val db = writableDatabase
            val cached = db.rawQuery(
                "SELECT dataset_id,name,mime_type,payload,sha256,cached_at,expires_at FROM cloud_retrieval_cache WHERE remote_reference=? AND expires_at>? AND cached_at>0",
                arrayOf(remoteReference, now.toString())
            ).use { c ->
                if (!c.moveToFirst()) null else CachedCloudDataset(
                    remoteReference, c.getString(0), c.getString(1), c.getString(2), c.getString(4), c.getBlob(3), c.getLong(5), c.getLong(6)
                )
            } ?: return@runCatching null
            if (cached.payload.isEmpty() || !sha256Hex(cached.payload).equals(cached.sha256, ignoreCase = true)) {
                cached.payload.fill(0)
                db.delete("cloud_retrieval_cache", "remote_reference=?", arrayOf(remoteReference))
                return@runCatching null
            }
            db.execSQL("UPDATE cloud_retrieval_cache SET last_accessed_at=?,access_count=access_count+1 WHERE remote_reference=?", arrayOf(now, remoteReference))
            cached
        }.getOrNull()
    }

    fun getCloudRetrievalCacheCount(now: Long = System.currentTimeMillis()): Long {
        deleteExpiredCloudRetrievalCache(now)
        return runCatching { countRows(readableDatabase, "cloud_retrieval_cache") }.getOrDefault(0L)
    }

    fun listCloudRetrievalCacheStatus(limit: Int = 200, now: Long = System.currentTimeMillis()): JSONArray = JSONArray().also { out ->
        deleteExpiredCloudRetrievalCache(now)
        runCatching {
            readableDatabase.rawQuery("SELECT remote_reference,dataset_id,name,mime_type,sha256,cached_at,expires_at,last_accessed_at,access_count,length(payload) FROM cloud_retrieval_cache ORDER BY expires_at LIMIT ?", arrayOf(limit.coerceIn(1, 500).toString())).use { c ->
                while (c.moveToNext()) out.put(JSONObject()
                    .put("remoteReference", c.getString(0)).put("datasetId", c.getString(1)).put("name", c.getString(2))
                    .put("mimeType", c.getString(3)).put("sha256", c.getString(4))
                    .put("cachedAt", c.getLong(5)).put("createdAt", c.getLong(5)).put("expiresAt", c.getLong(6))
                    .put("lastAccessedAt", c.getLong(7)).put("accessCount", c.getInt(8)).put("sizeBytes", c.getLong(9))
                    .put("remainingDays", MemoryLifecyclePolicy.remainingDays(c.getLong(6), now)))
            }
        }.onFailure { reportMemoryIssue("RetrievalCacheListFailed", "Drive retrieval cache status could not be read (${it.javaClass.simpleName}).") }
    }

    /** Deletes only expired temporary Drive download cache rows; Drive originals are never touched. */
    fun deleteExpiredCloudRetrievalCache(now: Long = System.currentTimeMillis()): Int = runCatching {
        writableDatabase.delete("cloud_retrieval_cache", "expires_at<=?", arrayOf(now.toString())).also { removed ->
            if (removed > 0) runCatching {
                diagnostics?.recordEvent("EVENT", "INFO", "CentralMemory", "RetrievalCacheExpired", "Expired local Drive retrieval cache entries were removed; source archives were preserved", metadata = JSONObject().put("removed", removed).put("deletedAt", now).put("reason", "three_day_expiry").toString())
            }
        }
    }.onFailure { reportMemoryIssue("RetrievalCacheCleanupFailed", "Expired retrieval cache cleanup failed (${it.javaClass.simpleName}).") }.getOrDefault(0)

    data class LocalRetrievedChunk(
        val datasetId: String, val name: String, val mimeType: String, val sourceReference: String,
        val chunkIndex: Int, val text: String, val chunkSha256: String, val contentSha256: String,
        val fromCloudCache: Boolean
    )

    private fun decodeTextForRetrieval(bytes: ByteArray, name: String, mimeType: String): String? {
        val mime = mimeType.lowercase()
        val extension = name.substringAfterLast('.', "").lowercase()
        val textLike = mime.startsWith("text/") || mime.contains("json") || mime.contains("xml") ||
            extension in setOf("txt", "md", "csv", "json", "xml", "log")
        if (!textLike) return null
        return runCatching {
            Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        }.getOrNull()
    }

    /**
     * Local-index retrieval pass: searches the temporary 3-day verified Drive cache
     * without network. Expired entries are removed and naturally trigger refetch.
     */
    fun searchCloudRetrievalCache(query: String, maxChunks: Int = 4, now: Long = System.currentTimeMillis()): List<LocalRetrievedChunk> {
        if (query.isBlank()) return emptyList()
        deleteExpiredCloudRetrievalCache(now)
        val results = mutableListOf<LocalRetrievedChunk>()
        runCatching {
            val rows = mutableListOf<Array<String>>()
            writableDatabase.rawQuery(
                "SELECT remote_reference,dataset_id,name,mime_type,sha256 FROM cloud_retrieval_cache WHERE expires_at>? AND cached_at>0 ORDER BY last_accessed_at DESC LIMIT 20",
                arrayOf(now.toString())
            ).use { c -> while (c.moveToNext()) rows += arrayOf(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4)) }
            for (row in rows) {
                if (results.size >= maxChunks) break
                val reference = row[0]
                val payload = writableDatabase.rawQuery("SELECT payload FROM cloud_retrieval_cache WHERE remote_reference=? AND expires_at>?", arrayOf(reference, now.toString())).use { c ->
                    if (!c.moveToFirst()) null else c.getBlob(0)
                } ?: continue
                try {
                    val expectedSha = row[4]
                    if (!sha256Hex(payload).equals(expectedSha, true)) {
                        writableDatabase.delete("cloud_retrieval_cache", "remote_reference=?", arrayOf(reference))
                        continue
                    }
                    val text = decodeTextForRetrieval(payload, row[2], row[3]) ?: continue
                    if (MemoryStoragePolicy.appearsToContainSecret(text)) continue
                    val chunks = ContentChunker.chunk(TextNormalizer.normalizeLineEndings(text))
                    if (!ContentChunker.verify(chunks)) continue
                    val selected = RelevantChunkSelector.select(chunks, query, maxChunks - results.size)
                    for ((chunk, _) in selected) {
                        results += LocalRetrievedChunk(
                            datasetId = row[1], name = row[2], mimeType = row[3], sourceReference = reference,
                            chunkIndex = chunk.index, text = chunk.text, chunkSha256 = chunk.sha256,
                            contentSha256 = expectedSha, fromCloudCache = true
                        )
                    }
                } finally { payload.fill(0) }
            }
        }.onFailure { reportMemoryIssue("RetrievalCacheSearchFailed", "Local retrieval cache search failed (${it.javaClass.simpleName}).") }
        return results
    }

    /** Local staging/index pass: searches retained working datasets (decompressed, hash-verified, non-secret text). */
    fun searchLocalWorkingDatasetChunks(query: String, maxChunks: Int = 3): List<LocalRetrievedChunk> {
        if (query.isBlank()) return emptyList()
        val results = mutableListOf<LocalRetrievedChunk>()
        runCatching {
            readableDatabase.rawQuery(
                "SELECT stable_id,name,mime_type,content,sha256 FROM working_datasets WHERE length(content)>0 ORDER BY created_at DESC LIMIT 12", null
            ).use { c ->
                while (c.moveToNext() && results.size < maxChunks) {
                    val stored = c.getBlob(3) ?: continue
                    val raw = decodeDatasetContent(stored, c.getString(4)) ?: continue
                    try {
                        val text = decodeTextForRetrieval(raw, c.getString(1), c.getString(2)) ?: continue
                        if (MemoryStoragePolicy.appearsToContainSecret(text)) continue
                        val chunks = ContentChunker.chunk(TextNormalizer.normalizeLineEndings(text))
                        if (!ContentChunker.verify(chunks)) continue
                        val selected = RelevantChunkSelector.select(chunks, query, maxChunks - results.size)
                        val contentSha = sha256Hex(raw)
                        for ((chunk, _) in selected) {
                            results += LocalRetrievedChunk(
                                datasetId = c.getString(0), name = c.getString(1), mimeType = c.getString(2),
                                sourceReference = "local:${c.getString(0)}", chunkIndex = chunk.index,
                                text = chunk.text, chunkSha256 = chunk.sha256, contentSha256 = contentSha,
                                fromCloudCache = false
                            )
                        }
                    } finally { raw.fill(0) }
                }
            }
        }.onFailure { reportMemoryIssue("LocalDatasetIndexSearchFailed", "Local dataset index search failed (${it.javaClass.simpleName}).") }
        return results
    }

    fun getArchiveHistory(limit: Int = 100): JSONArray = JSONArray().also { out -> runCatching {
        readableDatabase.rawQuery("SELECT stable_id,name,destination,remote_id,content_sha256,archived_at,verified FROM archive_history ORDER BY archived_at DESC LIMIT ?", arrayOf(limit.coerceIn(1, 500).toString())).use { c ->
            while (c.moveToNext()) out.put(JSONObject().put("id", c.getString(0)).put("name", c.getString(1)).put("destination", c.getString(2)).put("remoteId", c.getString(3)).put("sha256", c.getString(4)).put("archivedAt", c.getLong(5)).put("verified", c.getInt(6) == 1))
        }
    } }

    /** Durable DB plus SQLite sidecars; private speech/chat contents are never returned. */
    private fun databaseStorageBytes(): Long {
        val base = appContext.getDatabasePath("syna_central_memory.db")
        return listOf(base, File(base.path + "-wal"), File(base.path + "-shm"), File(base.path + "-journal"))
            .sumOf { if (it.isFile) it.length() else 0L }
    }

    private fun sha256Hex(data: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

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
            .put("datasetChunkIndexCount", countRows(readableDatabase, "dataset_chunks"))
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
                    db.delete("memory_vectors", "stable_id NOT IN (SELECT stable_id FROM memories)", null)
                    db.delete("retrieval_cache", null, null)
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
                    db.delete("memory_vectors", null, null)
                    db.delete("retrieval_cache", null, null)
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            }
        }.onFailure { reportMemoryIssue("MemoryClearFailed", "Clearing memories failed (${it.javaClass.simpleName}).") }
    }

    /**
     * Destructive app reset: removes every local memory/archive/cache table and restores
     * default learning configuration. Used only by the explicit Reset Application action;
     * cleanup workers never call this method.
     */
    fun clearAllLocalData() {
        runCatching {
            synchronized(writeLock) {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    listOf(
                        "messages", "memories", "memory_revisions", "memory_vectors",
                        "retrieval_cache", "cloud_retrieval_cache", "working_datasets",
                        "dataset_chunks", "archive_history", "learning_review", "learning_history",
                        "knowledge_relationships", "temporary_memories", "learning_config",
                        "memory_conflicts", "correction_feedback"
                    ).forEach { db.delete(it, null, null) }
                    val now = System.currentTimeMillis()
                    db.execSQL("INSERT OR IGNORE INTO learning_config(config_key,config_value,updated_at) VALUES ('engine_version','1',?)", arrayOf(now))
                    db.execSQL("INSERT OR IGNORE INTO learning_config(config_key,config_value,updated_at) VALUES ('temporary_ttl_days','30',?)", arrayOf(now))
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            }
        }.onFailure { reportMemoryIssue("ApplicationResetFailed", "Resetting local memory data failed (${it.javaClass.simpleName}).") }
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

    /** Complete local, non-private backup payload. Cloud file contents are referenced, not copied. */
    fun exportCompleteSnapshot(includeWorkingDatasetContent: Boolean = true, scope: String = DataExportPolicy.PERSONAL): JSONObject {
        val exportScope = DataExportPolicy.normalizeScope(scope)
        val publicPortable = exportScope == DataExportPolicy.PUBLIC
        val publicOmittedCategories = java.util.concurrent.atomic.AtomicInteger(0)
        val publicRedactedValues = java.util.concurrent.atomic.AtomicInteger(0)
        val result = JSONObject().put("schemaVersion", 1).put("databaseSchemaVersion", readableDatabase.version)
            .put("exportedAt", System.currentTimeMillis()).put("learningEngineVersion", 1)
            .put("exportScope", exportScope).put("portable", publicPortable)
            .put("containsPersonalOnlyData", !publicPortable)
            .put("facts", exportAllFacts(publicPortable, { publicOmittedCategories.incrementAndGet() }, { publicRedactedValues.incrementAndGet() })).put("learningConfig", exportLearningConfig())
            .put("learningHistory", if (publicPortable) JSONArray() else exportLearningHistory())
        var omittedSensitive = 0
        var omittedDatasetContent = 0
        var omittedPersonalOnly = 0
        var redactedIdentifiers = 0
        val messages = JSONArray()
        if (!publicPortable) {
            readableDatabase.rawQuery("SELECT role,content,timestamp FROM messages ORDER BY id", null).use { c ->
                while (c.moveToNext()) {
                    val role = c.getString(0); val content = c.getString(1); val timestamp = c.getLong(2)
                    if (MemoryStoragePolicy.appearsToContainSecret(content)) { omittedSensitive++; continue }
                    val stable = java.security.MessageDigest.getInstance("SHA-256").digest("$role\u0000$timestamp\u0000$content".toByteArray()).joinToString("") { "%02x".format(it) }
                    messages.put(JSONObject().put("stableId", stable).put("role", role).put("content", content).put("timestamp", timestamp))
                }
            }
        } else {
            readableDatabase.rawQuery("SELECT COUNT(*) FROM messages", null).use { c -> if (c.moveToFirst()) omittedPersonalOnly += c.getInt(0) }
        }
        result.put("messages", messages)
        val datasets = JSONArray()
        if (!publicPortable) {
            readableDatabase.rawQuery("SELECT stable_id,name,mime_type,content,sha256,created_at,archive_at,expires_at,status,destination,remote_id,attempts,last_error,metadata,verified_at,local_deleted_at FROM working_datasets ORDER BY created_at", null).use { c ->
                while (c.moveToNext()) datasets.put(JSONObject().apply {
                    put("id", c.getString(0)); put("name", c.getString(1)); put("mimeType", c.getString(2))
                    val storedBytes = c.getBlob(3)
                    val rawBytes = if (storedBytes.isNotEmpty()) decodeDatasetContent(storedBytes, c.getString(4)) else null
                    if (includeWorkingDatasetContent && rawBytes != null && rawBytes.isNotEmpty()) {
                        val textCandidate = runCatching { String(rawBytes, Charsets.UTF_8) }.getOrDefault("")
                        if (!MemoryStoragePolicy.appearsToContainSecret(textCandidate)) put("contentBase64", android.util.Base64.encodeToString(rawBytes, android.util.Base64.NO_WRAP))
                        else { put("contentOmittedReason", "sensitive_material_detected"); omittedDatasetContent++ }
                        rawBytes.fill(0)
                    }
                    put("sha256", c.getString(4)); put("createdAt", c.getLong(5)); put("archiveAt", c.getLong(6)); put("expiresAt", c.getLong(7)); put("status", c.getString(8))
                    put("destination", c.getString(9)); put("remoteId", safeExportReference(c.getString(10))); put("attempts", c.getInt(11))
                    val error = c.getString(12); put("lastError", if (MemoryStoragePolicy.appearsToContainSecret(error)) "sensitive_error_redacted" else error)
                    val metadata = c.getString(13); put("metadata", if (MemoryStoragePolicy.appearsToContainSecret(metadata)) "{}" else metadata)
                    put("verifiedAt", c.getLong(14)); put("localDeletedAt", c.getLong(15))
                })
            }
        } else {
            omittedPersonalOnly += countRows(readableDatabase, "working_datasets").toInt()
        }
        val archives = JSONArray()
        if (!publicPortable) {
            readableDatabase.rawQuery("SELECT stable_id,name,destination,remote_id,content_sha256,archived_at,verified FROM archive_history ORDER BY archived_at", null).use { c ->
                while (c.moveToNext()) archives.put(JSONObject().put("id", c.getString(0)).put("name", c.getString(1)).put("destination", c.getString(2))
                    .put("remoteId", safeExportReference(c.getString(3))).put("sha256", c.getString(4)).put("archivedAt", c.getLong(5)).put("verified", c.getInt(6) == 1))
            }
        } else {
            omittedPersonalOnly += countRows(readableDatabase, "archive_history").toInt()
        }
        val reviewRecords = if (publicPortable) {
            omittedPersonalOnly += countRows(readableDatabase, "learning_review").toInt()
            JSONArray()
        } else getLearningReviewRecords()
        val temporary = if (publicPortable) {
            omittedPersonalOnly += countRows(readableDatabase, "temporary_memories").toInt()
            JSONArray()
        } else exportTemporaryMemories()
        if (publicPortable) {
            omittedPersonalOnly += countRows(readableDatabase, "memory_conflicts").toInt()
            omittedPersonalOnly += countRows(readableDatabase, "correction_feedback").toInt()
        }
        val conflictsExport = exportMemoryConflicts(publicPortable) { publicOmittedCategories.incrementAndGet() }
        val feedbackExport = exportCorrectionFeedback(publicPortable) { publicOmittedCategories.incrementAndGet() }
        result.put("workingDatasets", datasets).put("archiveReferences", archives)
            .put("retrievalCacheCount", countRows(readableDatabase, "retrieval_cache"))
            .put("cloudRetrievalCacheCount", countRows(readableDatabase, "cloud_retrieval_cache"))
            .put("learningReview", reviewRecords)
            .put("temporaryMemories", temporary)
            .put("memoryRevisions", exportMemoryRevisions(publicPortable, { publicRedactedValues.incrementAndGet() }))
            .put("memoryConflicts", conflictsExport)
            .put("correctionFeedback", feedbackExport)
            .put("knowledgeRelationships", if (publicPortable) JSONArray() else exportKnowledgeRelationships())
            .put("omittedSensitiveRecords", omittedSensitive).put("omittedSensitiveDatasetPayloads", omittedDatasetContent)
            .put("sanitizationAudit", JSONObject()
                .put("exportScope", exportScope)
                .put("secretsExcluded", omittedSensitive)
                .put("accountIdentifiersRedacted", redactedIdentifiers + publicRedactedValues.get())
                .put("personalOnlyRecordsExcluded", omittedPersonalOnly + publicOmittedCategories.get())
                .put("sensitiveDatasetPayloadsExcluded", omittedDatasetContent)
                .put("originalsDeleted", false)
                .put("privateModeIncluded", false)
                .put("credentialsIncluded", false)
                .put("auditAt", System.currentTimeMillis()))
        return result
    }

    private fun exportAllFacts(
        publicPortable: Boolean = false,
        onPersonalOmitted: () -> Unit = {},
        onRedacted: () -> Unit = {}
    ): JSONArray = JSONArray().also { out ->
        readableDatabase.rawQuery("SELECT id,stable_id,category,mem_key,mem_value,importance,pinned,updated_at,created_at,last_accessed_at,source_type,source_ref,confidence,dataset_id,verification_status,tags,memory_type,entities,last_confirmed_at,confirmation_count,valid_from,valid_until,superseded_by,supersedes_id FROM memories ORDER BY id", null).use { c ->
            while (c.moveToNext()) {
                val category = c.getString(2)
                val key = c.getString(3)
                val rawValue = c.getString(4)
                if (MemoryStoragePolicy.appearsToContainSecret("$key\n$rawValue")) continue
                if (publicPortable && !DataExportPolicy.publicCategoryAllowed(category)) { onPersonalOmitted(); continue }
                if (publicPortable && (category.equals("private", true) || key.startsWith("private_") || key.startsWith("account_"))) { onPersonalOmitted(); continue }
                val rawSourceRef = c.getString(11)
                val sourceRef = if (publicPortable) DataExportPolicy.sanitizePublicSourceReference(rawSourceRef) else safeExportReference(rawSourceRef)
                val exportedValue = if (publicPortable) DataExportPolicy.redactAccountAndSecrets(rawValue) else rawValue
                if (publicPortable && exportedValue == "REDACTED_SECRET") { onPersonalOmitted(); continue }
                if (publicPortable && (exportedValue != rawValue || sourceRef != safeExportReference(rawSourceRef))) onRedacted()
                out.put(JSONObject().apply { put("id", c.getLong(0)); put("stableId", c.getString(1)); put("category", category); put("key", key); put("value", exportedValue)
                put("importance", c.getInt(5)); put("pinned", c.getInt(6) == 1); put("updatedAt", c.getLong(7)); put("createdAt", c.getLong(8))
                put("lastAccessedAt", c.getLong(9)); put("sourceType", c.getString(10)); put("sourceRef", sourceRef); put("confidence", c.getDouble(12))
                val exportedTags = if (publicPortable) DataExportPolicy.redactAccountAndSecrets(c.getString(15)) else c.getString(15)
                val exportedEntities = if (publicPortable) DataExportPolicy.redactAccountAndSecrets(c.getString(17)) else c.getString(17)
                put("datasetId", if (publicPortable) "" else c.getString(13)); put("verificationStatus", c.getString(14)); put("tags", exportedTags)
                put("memoryType", c.getString(16)); put("entities", exportedEntities); put("lastConfirmedAt", c.getLong(18))
                put("confirmationCount", c.getInt(19)); put("validFrom", c.getLong(20)); put("validUntil", c.getLong(21))
                put("supersededBy", c.getString(22)); put("supersedesId", c.getString(23))
                put("portable", publicPortable)
                })
            }
        }
    }

    private fun exportLearningHistory(): JSONArray = JSONArray().also { out ->
        readableDatabase.rawQuery("SELECT operation_id,source_type,source_ref,status,candidate_count,skipped_count,updated_at,detail_code FROM learning_history ORDER BY updated_at", null).use { c ->
            while (c.moveToNext()) out.put(JSONObject().put("operationId", c.getString(0)).put("sourceType", c.getString(1)).put("sourceRef", safeExportReference(c.getString(2))).put("status", c.getString(3)).put("candidateCount", c.getInt(4)).put("skippedCount", c.getInt(5)).put("updatedAt", c.getLong(6)).put("detailCode", safeExportReference(c.getString(7))))
        }
    }

    private fun exportLearningConfig(): JSONObject = JSONObject().also { out ->
        val config = getLearningConfig()
        config.keys().forEach { key ->
            val value = config.optString(key)
            if (!Regex("(?i)(api.?key|token|password|secret|credential|authorization)").containsMatchIn(key) &&
                !MemoryStoragePolicy.appearsToContainSecret(value)) out.put(key, value)
        }
    }

    private fun safeExportReference(value: String): String =
        if (MemoryStoragePolicy.appearsToContainSecret(value)) "sensitive_reference_redacted" else value

    private fun getLearningReviewRecords(): JSONArray = JSONArray().also { out ->
        readableDatabase.rawQuery("SELECT stable_id,category,mem_key,mem_value,source_type,source_ref,confidence,importance,status,created_at,reviewed_at,candidate_type,verification_status,dataset_id,tags,content_hash FROM learning_review ORDER BY created_at DESC", null).use { c ->
            while (c.moveToNext()) {
                if (MemoryStoragePolicy.appearsToContainSecret("${c.getString(2)}\n${c.getString(3)}")) continue
                out.put(JSONObject().put("stableId", c.getString(0)).put("category", c.getString(1)).put("key", c.getString(2)).put("value", c.getString(3)).put("sourceType", c.getString(4)).put("sourceRef", safeExportReference(c.getString(5))).put("confidence", c.getDouble(6)).put("importance", c.getInt(7)).put("status", c.getString(8)).put("createdAt", c.getLong(9)).put("reviewedAt", c.getLong(10)).put("candidateType", c.getString(11)).put("verificationStatus", c.getString(12)).put("datasetId", c.getString(13)).put("tags", c.getString(14)).put("contentHash", c.getString(15)))
            }
        }
    }

    private fun exportTemporaryMemories(): JSONArray = JSONArray().also { out ->
        val now = System.currentTimeMillis()
        readableDatabase.rawQuery("SELECT stable_id,mem_key,mem_value,source_ref,created_at,expires_at,content_hash FROM temporary_memories WHERE expires_at>? ORDER BY created_at", arrayOf(now.toString())).use { c ->
            while (c.moveToNext()) {
                if (MemoryStoragePolicy.appearsToContainSecret("${c.getString(1)}\n${c.getString(2)}")) continue
                out.put(JSONObject().put("stableId", c.getString(0)).put("key", c.getString(1)).put("value", c.getString(2)).put("sourceRef", safeExportReference(c.getString(3))).put("createdAt", c.getLong(4)).put("expiresAt", c.getLong(5)).put("contentHash", c.getString(6)))
            }
        }
    }

    private fun exportMemoryRevisions(publicPortable: Boolean = false, onRedacted: () -> Unit = {}): JSONArray = JSONArray().also { out ->
        readableDatabase.rawQuery("SELECT revision_id,stable_id,mem_key,old_value,old_source_type,old_confidence,changed_at,old_category,old_memory_type,old_verification_status,superseded_by,revision_status,reason FROM memory_revisions ORDER BY revision_id", null).use { c ->
            while (c.moveToNext()) {
                val key = c.getString(2); val oldValue = c.getString(3)
                if (MemoryStoragePolicy.appearsToContainSecret("$key\n$oldValue")) continue
                if (publicPortable && (!DataExportPolicy.publicCategoryAllowed(c.getString(7)) || key.startsWith("private_") || key.startsWith("account_"))) continue
                val exportedValue = if (publicPortable) DataExportPolicy.redactAccountAndSecrets(oldValue) else oldValue
                if (publicPortable && exportedValue == "REDACTED_SECRET") continue
                if (publicPortable && exportedValue != oldValue) onRedacted()
                out.put(JSONObject().put("revisionId", c.getLong(0)).put("stableId", c.getString(1)).put("key", key).put("oldValue", exportedValue).put("oldSourceType", c.getString(4)).put("oldConfidence", c.getDouble(5)).put("changedAt", c.getLong(6))
                    .put("oldCategory", c.getString(7)).put("oldMemoryType", c.getString(8)).put("oldVerificationStatus", c.getString(9))
                    .put("supersededBy", c.getString(10)).put("revisionStatus", c.getString(11)).put("reason", c.getString(12)))
            }
        }
    }

    private fun exportMemoryConflicts(publicPortable: Boolean = false, onPersonalOmitted: () -> Unit = {}): JSONArray = JSONArray().also { out ->
        if (publicPortable) {
            onPersonalOmitted()
            return@also
        }
        readableDatabase.rawQuery("SELECT conflict_id,mem_key,existing_stable_id,existing_value,existing_source,existing_confidence,incoming_value,incoming_source,incoming_ref,incoming_confidence,status,created_at,resolved_at,resolution FROM memory_conflicts ORDER BY created_at", null).use { c ->
            while (c.moveToNext()) {
                val key = c.getString(1); val existingVal = c.getString(3); val incomingVal = c.getString(6)
                if (MemoryStoragePolicy.appearsToContainSecret("$key\n$existingVal\n$incomingVal")) continue
                out.put(JSONObject().put("conflictId", c.getString(0)).put("key", key).put("existingStableId", c.getString(2))
                    .put("existingValue", existingVal).put("existingSource", c.getString(4)).put("existingConfidence", c.getDouble(5))
                    .put("incomingValue", incomingVal).put("incomingSource", c.getString(7)).put("incomingRef", safeExportReference(c.getString(8)))
                    .put("incomingConfidence", c.getDouble(9)).put("status", c.getString(10)).put("createdAt", c.getLong(11))
                    .put("resolvedAt", c.getLong(12)).put("resolution", c.getString(13)))
            }
        }
    }

    private fun exportCorrectionFeedback(publicPortable: Boolean = false, onPersonalOmitted: () -> Unit = {}): JSONArray = JSONArray().also { out ->
        if (publicPortable) {
            onPersonalOmitted()
            return@also
        }
        readableDatabase.rawQuery("SELECT feedback_id,request_id,target_type,target_id,target_memory_id,query_hash,signal,feedback_kind,correction_text,extracted_key,extracted_value,confidence,review_candidate_id,status,created_at,updated_at,repeat_count FROM correction_feedback ORDER BY created_at", null).use { c ->
            while (c.moveToNext()) {
                val signal = c.getString(6); val correction = c.getString(8); val extractedValue = c.getString(10)
                if (MemoryStoragePolicy.appearsToContainSecret("$signal\n$correction\n$extractedValue")) continue
                out.put(JSONObject().put("feedbackId", c.getString(0)).put("requestId", c.getString(1))
                    .put("targetType", c.getString(2)).put("targetId", c.getString(3)).put("targetMemoryId", c.getString(4))
                    .put("queryHash", c.getString(5)).put("signal", signal).put("kind", c.getString(7))
                    .put("correctionText", correction).put("extractedKey", c.getString(9)).put("extractedValue", extractedValue)
                    .put("confidence", c.getDouble(11)).put("reviewCandidateId", c.getString(12)).put("status", c.getString(13))
                    .put("createdAt", c.getLong(14)).put("updatedAt", c.getLong(15)).put("repeatCount", c.getInt(16)))
            }
        }
    }

    private fun exportKnowledgeRelationships(): JSONArray = JSONArray().also { out ->
        readableDatabase.rawQuery("SELECT stable_id,from_id,to_id,relation_type,source_ref,created_at FROM knowledge_relationships ORDER BY created_at", null).use { c ->
            while (c.moveToNext()) out.put(JSONObject().put("stableId", c.getString(0)).put("fromId", c.getString(1)).put("toId", c.getString(2)).put("relationType", c.getString(3)).put("sourceRef", safeExportReference(c.getString(4))).put("createdAt", c.getLong(5)))
        }
    }

    /** Transactional merge/replacement of personal, non-secret local data. */
    fun restoreCompleteSnapshot(snapshot: JSONObject, replace: Boolean, targetScope: String = DataExportPolicy.PERSONAL): JSONObject = runCatching {
        require(snapshot.optInt("schemaVersion", -1) == 1) { "Unsupported backup schema version" }
        val snapshotScope = DataExportPolicy.normalizeScope(snapshot.optString("exportScope", DataExportPolicy.PERSONAL))
        val normalizedTarget = DataExportPolicy.normalizeScope(targetScope)
        require(DataExportPolicy.isCompatibleRestore(snapshotScope, normalizedTarget)) { "Backup export scope '$snapshotScope' is incompatible with target scope '$normalizedTarget'" }
        val facts = snapshot.optJSONArray("facts") ?: JSONArray()
        val messages = snapshot.optJSONArray("messages") ?: JSONArray()
        val reviews = snapshot.optJSONArray("learningReview") ?: JSONArray()
        val datasets = snapshot.optJSONArray("workingDatasets") ?: JSONArray()
        val temporary = snapshot.optJSONArray("temporaryMemories") ?: JSONArray()
        val history = snapshot.optJSONArray("learningHistory") ?: JSONArray()
        val relations = snapshot.optJSONArray("knowledgeRelationships") ?: JSONArray()
        val revisions = snapshot.optJSONArray("memoryRevisions") ?: JSONArray()
        val conflicts = snapshot.optJSONArray("memoryConflicts") ?: JSONArray()
        val feedback = snapshot.optJSONArray("correctionFeedback") ?: JSONArray()
        val config = snapshot.optJSONObject("learningConfig") ?: JSONObject()
        synchronized(writeLock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                if (replace) {
                    listOf("memories", "memory_revisions", "memory_vectors", "messages", "learning_review", "working_datasets", "dataset_chunks", "retrieval_cache", "cloud_retrieval_cache", "archive_history", "learning_history", "knowledge_relationships", "temporary_memories", "learning_config", "memory_conflicts", "correction_feedback").forEach { db.delete(it, null, null) }
                }
                var factCount = 0
                for (i in 0 until facts.length()) {
                    val item = facts.getJSONObject(i); val key = item.optString("key").trim(); val value = item.optString("value").trim()
                    if (key.isBlank() || value.isBlank() || MemoryStoragePolicy.appearsToContainSecret("$key\n$value")) continue
                    val stable = item.optString("stableId").ifBlank { UUID.randomUUID().toString() }
                    if (db.rawQuery("SELECT 1 FROM memories WHERE stable_id=? OR mem_key=?", arrayOf(stable, key)).use { it.moveToFirst() }) continue
                    val now = item.optLong("updatedAt", System.currentTimeMillis())
                    db.insertOrThrow("memories", null, ContentValues().apply {
                        put("stable_id", stable); put("category", item.optString("category", "general")); put("mem_key", key); put("mem_value", value)
                        put("importance", item.optInt("importance", 5).coerceIn(1, 10)); put("pinned", if (item.optBoolean("pinned")) 1 else 0)
                        put("updated_at", now); put("created_at", item.optLong("createdAt", now)); put("last_accessed_at", item.optLong("lastAccessedAt", now))
                        put("source_type", item.optString("sourceType", "imported_unverified")); put("source_ref", safeExportReference(item.optString("sourceRef", ""))); put("confidence", item.optDouble("confidence", 0.5).coerceIn(0.0, 1.0))
                        put("dataset_id", item.optString("datasetId", "")); put("verification_status", item.optString("verificationStatus", "unknown")); put("tags", item.optString("tags", "[]"))
                        put("memory_type", MemoryTypePolicy.normalize(item.optString("memoryType")) ?: MemoryTypePolicy.infer(item.optString("category", "general"), key, value))
                        put("entities", item.optString("entities", "[]")); put("last_confirmed_at", item.optLong("lastConfirmedAt", now))
                        put("confirmation_count", item.optInt("confirmationCount", 1).coerceIn(1, 100))
                        put("valid_from", item.optLong("validFrom", item.optLong("createdAt", now)))
                        put("valid_until", item.optLong("validUntil", 0L)); put("superseded_by", item.optString("supersededBy", ""))
                        put("supersedes_id", item.optString("supersedesId", ""))
                    })
                    db.insertOrThrow("memory_vectors", null, ContentValues().apply { put("stable_id", stable); put("vector", LocalVectorIndex.encode("$key $value ${item.optString("category")}")); put("dimensions", LocalVectorIndex.DIMENSIONS); put("updated_at", now) })
                    factCount++
                }
                for (i in 0 until messages.length()) {
                    val item = messages.getJSONObject(i); val content = item.optString("content")
                    if (content.isBlank() || MemoryStoragePolicy.appearsToContainSecret(content)) continue
                    val role = item.optString("role", "user").take(20); val timestamp = item.optLong("timestamp", System.currentTimeMillis())
                    val exists = db.rawQuery("SELECT 1 FROM messages WHERE role=? AND content=? AND timestamp=? LIMIT 1", arrayOf(role, content, timestamp.toString())).use { it.moveToFirst() }
                    if (!exists) db.insertOrThrow("messages", null, ContentValues().apply { put("role", role); put("content", content); put("timestamp", timestamp) })
                }
                for (i in 0 until reviews.length()) {
                    val item = reviews.getJSONObject(i); val id = item.optString("stableId"); val value = item.optString("value"); val key = item.optString("key")
                    if (id.isBlank() || key.isBlank() || value.isBlank() || MemoryStoragePolicy.appearsToContainSecret("$key\n$value")) continue
                    db.insertWithOnConflict("learning_review", null, ContentValues().apply {
                        put("stable_id", id); put("category", item.optString("category", "general")); put("mem_key", key); put("mem_value", value)
                        put("source_type", item.optString("sourceType", "assistant_extracted")); put("source_ref", safeExportReference(item.optString("sourceRef", ""))); put("confidence", item.optDouble("confidence", 0.5))
                        put("importance", item.optInt("importance", 5)); put("status", item.optString("status", "pending")); put("created_at", item.optLong("createdAt")); put("reviewed_at", item.optLong("reviewedAt"))
                        put("candidate_type", item.optString("candidateType", "fact")); put("verification_status", item.optString("verificationStatus", "user_review_required"))
                        put("dataset_id", item.optString("datasetId", "")); put("tags", item.optString("tags", "[]")); put("content_hash", item.optString("contentHash", ""))
                    }, SQLiteDatabase.CONFLICT_IGNORE)
                }
                for (i in 0 until datasets.length()) {
                    val item = datasets.getJSONObject(i)
                    val encoded = item.optString("contentBase64")
                    val content = if (encoded.isBlank()) byteArrayOf() else android.util.Base64.decode(encoded, android.util.Base64.DEFAULT)
                    if (content.isNotEmpty()) {
                        val textCandidate = runCatching { String(content, Charsets.UTF_8) }.getOrDefault("")
                        require(!MemoryStoragePolicy.appearsToContainSecret(textCandidate)) { "Backup dataset payload contains secret-shaped content" }
                        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }
                        require(digest.equals(item.optString("sha256"), true)) { "Dataset integrity check failed" }
                    }
                    val id = item.optString("id").ifBlank { UUID.randomUUID().toString() }
                    val status = MemoryLifecyclePolicy.normalizeRestoredDatasetStatus(item.optString("status", "uploading"), content.isEmpty())
                    val verifiedAt = item.optLong("verifiedAt", 0L)
                    val expiresAt = MemoryLifecyclePolicy.restoredDatasetExpiresAt(status, item.optLong("expiresAt", 0L))
                    val createdAt = item.optLong("createdAt")
                    val archiveAt = MemoryLifecyclePolicy.restoredDatasetArchiveAt(status, item.optLong("archiveAt", 0L), createdAt)
                    val encodedContent = if (content.isEmpty()) content else LosslessCompressionCodec.encode(content).bytes
                    val safeMetadataText = safeExportReference(item.optString("metadata", "{}")).let { if (it == "sensitive_reference_redacted") "{}" else it }
                    val restoredMetadata = runCatching { JSONObject(safeMetadataText.ifBlank { "{}" }) }.getOrDefault(JSONObject()).apply {
                        if (content.isNotEmpty()) {
                            val encoded = LosslessCompressionCodec.encode(content)
                            put("contentCodec", encoded.codec).put("contentFormatVersion", encoded.version)
                                .put("contentContainer", "syna-lossless-container").put("originalSize", encoded.originalSize)
                                .put("storedSize", encoded.bytes.size).put("contentSha256", encoded.sha256)
                        }
                    }
                    val inserted = db.insertWithOnConflict("working_datasets", null, ContentValues().apply {
                        put("stable_id", id); put("name", item.optString("name")); put("mime_type", item.optString("mimeType", "application/octet-stream")); put("content", encodedContent)
                        put("sha256", item.optString("sha256")); put("created_at", createdAt); put("archive_at", archiveAt); put("expires_at", expiresAt)
                        put("status", status)
                        put("destination", item.optString("destination", "google_drive")); put("remote_id", safeExportReference(item.optString("remoteId"))); put("attempts", item.optInt("attempts"))
                        put("last_error", safeExportReference(item.optString("lastError")))
                        put("metadata", restoredMetadata.toString())
                        put("verified_at", verifiedAt); put("local_deleted_at", item.optLong("localDeletedAt", 0L))
                    }, SQLiteDatabase.CONFLICT_IGNORE)
                    if (inserted != -1L && content.isNotEmpty()) indexDatasetChunks(db, id, content, item.optString("name"), item.optString("mimeType", "application/octet-stream"), createdAt)
                }
                val archives = snapshot.optJSONArray("archiveReferences") ?: JSONArray()
                for (i in 0 until archives.length()) {
                    val item = archives.optJSONObject(i) ?: continue
                    val id = item.optString("id"); val remote = item.optString("remoteId"); val hash = item.optString("sha256")
                    if (id.isBlank() || remote.isBlank() || hash.isBlank() || !item.optBoolean("verified")) continue
                    db.insertWithOnConflict("archive_history", null, ContentValues().apply {
                        put("stable_id", id); put("name", item.optString("name")); put("destination", item.optString("destination"))
                        put("remote_id", remote); put("content_sha256", hash); put("archived_at", item.optLong("archivedAt")); put("verified", 1)
                    }, SQLiteDatabase.CONFLICT_IGNORE)
                }
                for (i in 0 until temporary.length()) {
                    val item = temporary.optJSONObject(i) ?: continue
                    val id = item.optString("stableId"); val key = item.optString("key"); val value = item.optString("value")
                    if (id.isBlank() || key.isBlank() || value.isBlank() || MemoryStoragePolicy.appearsToContainSecret("$key\n$value")) continue
                    if (item.optLong("expiresAt") <= System.currentTimeMillis()) continue
                    db.insertWithOnConflict("temporary_memories", null, ContentValues().apply {
                        put("stable_id", id); put("mem_key", key); put("mem_value", value); put("source_ref", safeExportReference(item.optString("sourceRef")))
                        put("created_at", item.optLong("createdAt")); put("expires_at", item.optLong("expiresAt")); put("content_hash", item.optString("contentHash"))
                    }, SQLiteDatabase.CONFLICT_IGNORE)
                }
                for (i in 0 until history.length()) {
                    val item = history.optJSONObject(i) ?: continue
                    val operationId = item.optString("operationId"); if (operationId.isBlank()) continue
                    db.insertWithOnConflict("learning_history", null, ContentValues().apply {
                        put("operation_id", operationId); put("source_type", item.optString("sourceType")); put("source_ref", safeExportReference(item.optString("sourceRef")))
                        put("status", item.optString("status")); put("candidate_count", item.optInt("candidateCount")); put("skipped_count", item.optInt("skippedCount"))
                        put("updated_at", item.optLong("updatedAt")); put("detail_code", safeExportReference(item.optString("detailCode")))
                    }, SQLiteDatabase.CONFLICT_IGNORE)
                }
                for (i in 0 until relations.length()) {
                    val item = relations.optJSONObject(i) ?: continue
                    if (item.optString("stableId").isBlank() || item.optString("fromId").isBlank() || item.optString("toId").isBlank()) continue
                    db.insertWithOnConflict("knowledge_relationships", null, ContentValues().apply {
                        put("stable_id", item.optString("stableId")); put("from_id", item.optString("fromId")); put("to_id", item.optString("toId"))
                        put("relation_type", item.optString("relationType")); put("source_ref", safeExportReference(item.optString("sourceRef"))); put("created_at", item.optLong("createdAt"))
                    }, SQLiteDatabase.CONFLICT_IGNORE)
                }
                for (i in 0 until revisions.length()) {
                    val item = revisions.optJSONObject(i) ?: continue
                    db.insertWithOnConflict("memory_revisions", null, ContentValues().apply {
                        put("revision_id", item.optLong("revisionId")); put("stable_id", item.optString("stableId")); put("mem_key", item.optString("key"))
                        put("old_value", item.optString("oldValue")); put("old_source_type", item.optString("oldSourceType")); put("old_confidence", item.optDouble("oldConfidence")); put("changed_at", item.optLong("changedAt"))
                        put("old_stable_id", item.optString("stableId")); put("old_category", item.optString("oldCategory", "general"))
                        put("old_memory_type", item.optString("oldMemoryType", "semantic")); put("old_verification_status", item.optString("oldVerificationStatus", "unknown"))
                        put("superseded_by", item.optString("supersededBy")); put("revision_status", item.optString("revisionStatus", "superseded"))
                        put("reason", item.optString("reason", ""))
                    }, SQLiteDatabase.CONFLICT_IGNORE)
                }
                for (i in 0 until conflicts.length()) {
                    val item = conflicts.optJSONObject(i) ?: continue
                    val id = item.optString("conflictId"); val key = item.optString("key")
                    val existingVal = item.optString("existingValue"); val incomingVal = item.optString("incomingValue")
                    if (id.isBlank() || key.isBlank() || MemoryStoragePolicy.appearsToContainSecret("$key\n$existingVal\n$incomingVal")) continue
                    db.insertWithOnConflict("memory_conflicts", null, ContentValues().apply {
                        put("conflict_id", id); put("mem_key", key); put("existing_stable_id", item.optString("existingStableId"))
                        put("existing_value", existingVal.take(8_000)); put("existing_source", item.optString("existingSource", "general").take(40))
                        put("existing_confidence", item.optDouble("existingConfidence", 0.5).coerceIn(0.0, 1.0))
                        put("incoming_value", incomingVal.take(8_000)); put("incoming_source", item.optString("incomingSource", "unverified").take(40))
                        put("incoming_ref", safeExportReference(item.optString("incomingRef"))); put("incoming_confidence", item.optDouble("incomingConfidence", 0.5).coerceIn(0.0, 1.0))
                        put("status", item.optString("status", "needs_review")); put("created_at", item.optLong("createdAt", System.currentTimeMillis()))
                        put("resolved_at", item.optLong("resolvedAt", 0L)); put("resolution", item.optString("resolution", "").take(80))
                    }, SQLiteDatabase.CONFLICT_IGNORE)
                }
                for (i in 0 until feedback.length()) {
                    val item = feedback.optJSONObject(i) ?: continue
                    val id = item.optString("feedbackId"); val signal = item.optString("signal"); val correction = item.optString("correctionText")
                    val extractedValue = item.optString("extractedValue")
                    if (id.isBlank() || MemoryStoragePolicy.appearsToContainSecret("$signal\n$correction\n$extractedValue")) continue
                    db.insertWithOnConflict("correction_feedback", null, ContentValues().apply {
                        put("feedback_id", id); put("request_id", item.optString("requestId").take(120))
                        put("target_type", item.optString("targetType", "answer").take(40)); put("target_id", item.optString("targetId").take(160))
                        put("target_memory_id", item.optString("targetMemoryId").take(160)); put("query_hash", item.optString("queryHash").take(64))
                        put("signal", signal.take(240)); put("feedback_kind", item.optString("kind", "GENERAL_FEEDBACK"))
                        put("correction_text", correction.take(2_000)); put("extracted_key", item.optString("extractedKey").take(120))
                        put("extracted_value", extractedValue.take(4_000)); put("confidence", item.optDouble("confidence", 0.0).coerceIn(0.0, 1.0))
                        put("review_candidate_id", item.optString("reviewCandidateId").take(160)); put("status", item.optString("status", "recorded"))
                        put("created_at", item.optLong("createdAt", System.currentTimeMillis())); put("updated_at", item.optLong("updatedAt", System.currentTimeMillis()))
                        put("repeat_count", item.optInt("repeatCount", 1).coerceIn(1, 100))
                    }, SQLiteDatabase.CONFLICT_REPLACE)
                }
                for (i in 0 until config.length()) {
                    val key = config.names()?.optString(i).orEmpty(); if (key.isBlank()) continue
                    val value = config.optString(key)
                    if (Regex("(?i)(api.?key|token|password|secret|credential|authorization)").containsMatchIn(key) ||
                        MemoryStoragePolicy.appearsToContainSecret(value)) continue
                    db.insertWithOnConflict("learning_config", null, ContentValues().apply {
                        put("config_key", key); put("config_value", value); put("updated_at", System.currentTimeMillis())
                    }, SQLiteDatabase.CONFLICT_REPLACE)
                }
                // Merged facts must not stay hidden behind a pre-restore query cache.
                db.delete("retrieval_cache", null, null)
                require(durableStorageBytes() <= storageBudgetBytes) { "Restore exceeds configured memory storage budget" }
                db.setTransactionSuccessful()
                JSONObject().put("ok", true).put("factsRestored", factCount).put("messagesRestored", messages.length()).put("workingDatasets", datasets.length()).put("reviewRecords", reviews.length())
                    .put("learningHistory", history.length()).put("temporaryMemories", temporary.length()).put("relationships", relations.length())
                    .put("memoryConflicts", conflicts.length()).put("correctionFeedback", feedback.length())
                    .put("mode", if (replace) "replace" else "merge")
                    .put("snapshotScope", snapshotScope).put("targetScope", normalizedTarget)
                    .put("restoreAudit", JSONObject().put("scopeCompatible", true).put("originalsDeleted", false)
                        .put("credentialsIncluded", false).put("privateModeIncluded", false))
            } finally { db.endTransaction() }
        }
    }.getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "Restore failed").put("rolledBack", true) }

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
