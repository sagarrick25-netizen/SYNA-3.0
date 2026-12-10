# Memory and Data Ownership

Updated 2026-12-05.

## SQLite memory

`app/src/main/java/com/syna/assistant/memory/CentralMemory.kt` is an `SQLiteOpenHelper` for `syna_central_memory.db`, schema version 3. Upgrade is in place from v1/v2 and retains all existing rows. It owns:

- `memories(id, stable_id, category, mem_key UNIQUE, mem_value, importance, pinned, created_at, updated_at, last_accessed_at, source_type, source_ref, confidence)` for semantic facts.
- `memory_revisions` containing the previous value/evidence when a record with the same key changes; deletion through the memory controls deletes its revisions too.
- `messages(id, role, content, timestamp)` for chat history.
- `memories_fts` (FTS4) with insert/update/delete triggers when SQLite provides FTS4; search falls back to parameterized `LIKE` if it is unavailable or fails.

Version 1→2 adds `pinned`; v2→v3 adds stable IDs, provenance/confidence/access timestamps, indexes and FTS. Existing facts are marked `legacy_unknown` with confidence 0.5 rather than being misrepresented as explicit user facts. Tool-extracted memories are marked `assistant_extracted` with confidence 0.65; user-entered memories are marked explicit. Credential-shaped content is rejected from both facts and persisted chat messages.

The configurable default storage budget is 100 MiB (clamped from 10–512 MiB). Diagnostics measures the database plus `-wal`, `-shm`, and `-journal` files. Writes are refused when they would exceed the budget. After a successful response, a background deterministic extractor considers only explicit user statements in stable fact forms (name/address, preferences, likes/dislikes, long-term goals/interests, and project context); it never mines assistant text or stores every message. There is no LLM summarization call, so normal chat remains available offline and extraction favors precision over coverage. Same-key duplicate facts are idempotent; source precedence protects explicit user facts, and a correction marker plus matching user-provided value can be stored as `explicit_correction`.

When measured database usage reaches 90% of the configured budget, a bounded cleanup pass may archive then remove up to 20 old, unpinned, importance-1/2, confidence≤0.5 records whose provenance reference is empty and whose source is legacy/unverified/imported (or low-confidence extracted). Explicit user facts and corrections are never retention candidates. Same-category/value duplicates are coalesced only when source type/reference match, keeping the stronger/newer row and recording removed evidence in `memory_revisions`. Cleanup and optional VACUUM run on the IO dispatcher. This is conservative retention, not a guarantee that any particular database can be reduced below budget; unreferenced/important records are preserved. Transaction rollback is enforced by SQLite transaction boundaries but still requires device/instrumentation verification.

`MemoryManager` composes local storage with `CloudMemorySync`. Retrieval uses bounded FTS token matching when available, with indexed category/importance ordering. Retrieved facts update last-accessed metadata. Retrieval and private memory content are not returned by diagnostics. The health probe reports schema version, migration status, integrity, row counts, FTS availability and disk usage only.

## Settings and secrets

`SettingsStore` uses app-private SharedPreferences for non-secret preferences. LLM and memory credentials go through `SecureStorage` backed by Android Keystore AES-GCM. JavaScript receives only key-presence/masked status. Diagnostic metadata must never serialize settings JSON with credential values.

## Chat and timestamps

`WebAppBridge.sendMessage` rejects blank text and suppresses same-hash pending duplicate submissions. The normal assistant response is retained/displayed with Markdown intact. Speech normalization operates on a separate copy. Message timestamps are stored as epoch milliseconds and formatted in device locale/time zone.

## Backups and privacy

Do not put user memory contents, chat text, voice transcripts, API keys, signing credentials, or tokens in project architecture docs or diagnostics overview. Existing Android backup policy and secure preference handling remain separate from update-history data.
