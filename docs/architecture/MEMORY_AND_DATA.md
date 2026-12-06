# Memory and Data Ownership

Updated 2026-12-05.

## SQLite memory

`app/src/main/java/com/syna/assistant/memory/CentralMemory.kt` is an `SQLiteOpenHelper` for `syna_central_memory.db`, schema version 2. It owns two tables:

- `memories(id, category, mem_key UNIQUE, mem_value, importance, pinned, updated_at)` for semantic facts.
- `messages(id, role, content, timestamp)` for chat history.

Version 1→2 migration adds the `pinned` field with a guarded `ALTER TABLE`. Corruption encountered in the timestamped message read path copies the DB to a timestamped private backup before removing/recreating it; other database operations should still be tested for corruption handling.

`MemoryManager` composes local storage with `CloudMemorySync`. Retrieval and private memory content are not returned by diagnostics. The health probe reports schema version, migration status, integrity, table row counts and read/write test status only.

## Settings and secrets

`SettingsStore` uses app-private SharedPreferences for non-secret preferences. LLM and memory credentials go through `SecureStorage` backed by Android Keystore AES-GCM. JavaScript receives only key-presence/masked status. Diagnostic metadata must never serialize settings JSON with credential values.

## Chat and timestamps

`WebAppBridge.sendMessage` rejects blank text and suppresses same-hash pending duplicate submissions. The normal assistant response is retained/displayed with Markdown intact. Speech normalization operates on a separate copy. Message timestamps are stored as epoch milliseconds and formatted in device locale/time zone.

## Backups and privacy

Do not put user memory contents, chat text, voice transcripts, API keys, signing credentials, or tokens in project architecture docs or diagnostics overview. Existing Android backup policy and secure preference handling remain separate from update-history data.
