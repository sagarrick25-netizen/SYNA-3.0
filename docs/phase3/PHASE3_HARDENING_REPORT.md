# SYNA Phase 3 Hardening — Implementation and Verification Report

> Date: 2026-12-24
> Repository: `SYNA-3.0` (branch `main`, base commit `fc53c114eae6927926dc9cff3354a194ebdfdbfd`)
> App version: `3.2.3` / versionCode `15` (intentionally unchanged)
> Status: **implementation complete for review; Phase 3 is NOT marked fully complete** because on-device SQLite migrations, live Google Drive/pCloud/OAuth, Android Keystore/biometric flows, full suite/lint/APK builds, and release-signed APK verification were not run in this environment.
> No commit or push was performed.

## 1. Objective, scope and deliverable status

This hardening pass targeted SYNA's Personal AI Memory, Learning, Retrieval and Knowledge Management pipeline: capture, validation, storage, indexing, retrieval, reasoning, correction, cloud recovery, privacy and long-term continuity. Work extended existing modules incrementally and added one shared policy module instead of duplicating engines.

The repository already contained committed v3.2.3 Drive archive rediscovery and Safe Reset work. Phase 3 changes are uncommitted working-tree modifications. No Phase 4/5 work was started and app version metadata was not changed.

## 2. Baseline inspection and repository state

- Inspected actual `CentralMemory`, `AutomaticMemoryRetriever`, `UnifiedLearningEngine`, `MemoryManager`, `MemoryBackupManager`, `CloudMemorySync`, `PrivateModeManager`, `PromptBuilder`, `WebAppBridge`, `MainActivity`, `MemoryConsolidationPolicy`, `MemoryConsolidator`, `MemoryContentOptimization` and `MemoryLifecyclePolicy` before editing.
- Verified base commit and app version (`3.2.3` / `15`) remained unchanged.
- Confirmed existing JVM test style uses pure JUnit + `org.json` (no Robolectric), so database integration behavior was statically reviewed and FTS JOIN syntax was checked separately; it is not claimed as an on-device database test.

## 3. End-to-end architecture trace

1. **User input** in Normal Mode enters `WebAppBridge.submitMessage`.
2. **Candidate detection**: `AutomaticMemoryRetriever` runs bounded local retrieval; after the visible reply, `UnifiedLearningEngine.processConversation` extracts explicit user facts and attributed assistant claims into `learning_review`.
3. **Review/approval**: `CentralMemory.reviewLearningCandidate` approves/rejects/edits candidates; approvals are persisted via `saveFact` with authoritative review provenance.
4. **Permanent storage**: `CentralMemory.saveFact` writes structured fields, revisions, conflict/review linkage and vector rows transactionally.
5. **Indexing**: SQLite FTS triggers, local feature-hash vectors (`memory_vectors`), dataset chunk indexes and rebuildable retrieval caches.
6. **Retrieval/ranking**: `CentralMemory.searchFacts` performs bounded hybrid search; `AutomaticMemoryRetriever` scores local evidence, decides whether local evidence is sufficient, and may call the Drive fallback.
7. **Prompt**: `AutomaticMemoryRetriever.formatPromptContext` emits evidence-tagged local facts and wrapped untrusted archive excerpts; `PromptBuilder` adds bounded continuity records and unresolved conflict notices.
8. **Response**: `CognitiveBrain` uses the assembled prompt/provider route; Private Mode uses the isolated private path.
9. **Correction learning**: `WebAppBridge.submitMessageFeedback` / `UnifiedLearningEngine.processFeedback` classify negative reactions versus explicit corrections; explicit corrections queue review candidates linked to affected memories/queries.
10. **Reset/Drive rediscovery**: previously committed Safe Reset and versioned Drive manifest/archive rediscovery remain in place; this pass added sanitized export boundaries and diagnostics.
11. **Private Mode**: `/private` commands, sensitive storage requests and active Private Mode return before Normal Mode retrieval/learning; private excerpts are wrapped untrusted; local encryption/expiry remain unchanged.
12. **Backup/export**: `exportCompleteSnapshot(..., scope)` and `MemoryBackupManager` mark scopes, sanitize public exports, exclude Private Mode/credentials, and validate restore scope compatibility.

## 4. Root causes found in the audit

- Legacy retrieval short-circuited Drive fallback whenever any local fact existed, regardless of relevance, entity match, confidence or conflicts.
- Query understanding was English-centric and did not canonicalize Hindi/Hinglish synonyms, intents or dates.
- Memory rows lacked explicit structured families, entities, confirmation/decay fields and supersession/validity metadata.
- Conflicting evidence could overwrite or be silently resolved; uncertain unverified conflicts had no ledger or review linkage.
- Negative user feedback could be conflated with factual corrections; repeated corrections and rejected low-confidence suggestions were not tracked.
- Prompt context duplicated raw `memory.searchFacts` results and lacked transparent evidence/conflict/continuity framing.
- Drive/archive and private excerpts were not uniformly wrapped as untrusted, timestamped external data.
- Exports lacked Personal/Public scope markers, public sanitization audit and restore scope compatibility checks; backup scope was not plumbed to the file picker flow.
- Devanagari vowel signs were not matched by `\p{L}`-only token regexes, splitting Hindi words into consonants.
- FTS JOIN query used a virtual-table alias that was corrected to reference `memories_fts` directly after SQLite syntax verification.

## 5. Structured memory model and migration

`CentralMemory` schema was upgraded from v7 to v8 with additive `upgradeStructuredMemory(db)` migration:

- `memories`: `memory_type`, `entities`, `last_confirmed_at`, `confirmation_count`, `valid_from`, `valid_until`, `superseded_by`, `supersedes_id`.
- `memory_revisions`: `old_stable_id`, `old_category`, `old_memory_type`, `old_verification_status`, `superseded_by`, `revision_status`, `reason`.
- `learning_review`: `repeat_count`, `last_seen_at`, `linked_memory_id`.
- New tables: `memory_conflicts` and `correction_feedback`, with status/signature indexes.
- Backfill updates existing rows to inferred memory types and baseline timestamps.
- `MemoryTypePolicy` defines `episodic`, `semantic`, `procedural` and `negative`; `MemoryTypePolicy.infer` supports category/key/candidate heuristics.

## 6. Capture, validation, approval and provenance

- `MemoryConsolidator` extracts explicit English, Hindi and Hinglish facts including project purpose, development status, decisions, recurring instructions/procedures, assistant identity, episodic events and negative/exclusion memories. Assistant output is never extracted as a verified user fact.
- `ConsolidatedMemoryFact` carries `memoryType`; confidence is 0.97 for explicit corrections, 0.82 for explicit user statements.
- `saveFact` preserves stable ID, category, key/value, source type/reference, created/updated/last-confirmed timestamps, confidence, verification, tags/entities, dataset ID, validity and supersession fields.
- Duplicate pending review candidates collapse into one card with repeat tracking; rejected low-confidence suggestions (`< 0.85`) are not re-queued.
- Duplicate confirmation only updates confirmation count/confidence when incoming provenance is authoritative; repeated unverified candidates never bypass approval.
- Review approvals force user-verified provenance; existing conflicts are approved as `explicit_correction` at full confidence and verified by readback before success.

## 7. Contradiction, revision and validity history

- `MemoryConsolidatorPolicy` / `MemoryConsolidationPolicy` never auto-resolve uncertain/unverified conflicts.
- Lower-priority or uncertain conflicting writes are preserved in `memory_conflicts` with existing/incoming values, provenance, confidence, timestamps and status, and routed to `learning_review` as `conflict_review`.
- Authoritative replacements write a `memory_revisions` row preserving old value/source/confidence/category/type/verification, supersession link and reason; new rows retain `supersedes_id`, `valid_from` and `valid_until`.
- `openConflictsForQuery` exposes relevant open conflicts to retrieval diagnostics and prompts; `getMemoryHistory` returns current, revisions and conflict records while retaining old facts.
- `resolveConflict` updates the conflict ledger, review card and linked correction feedback without deleting historical revisions.
- Conflict and correction-feedback records are included in Personal snapshots and cleared on replacement restore; Public snapshots report/omit them.

## 8. Confidence, confirmation and decay

- `RetrievalEvidencePolicy.decayedConfidence` applies bounded half-life decay (longer for explicit sources, shorter for unverified), confirmation-count boosts and source boosts; explicit facts keep a usable floor and are never deleted by age.
- `confirmation_count`/`last_confirmed_at` update only on authoritative duplicate confirmation (capped at 100).
- Retrieval scores combine coverage, entity coverage, exact match, decayed confidence, importance, source trust, confirmation boost, pinning and type/intent alignment.
- `MemoryRetentionPolicy` refuses cleanup for explicit user/correction sources; SQL cleanup only targets old, low-confidence, unpinned, unreferenced legacy/unverified rows and archives values into revisions first. Cloud originals are never touched by retention/cache cleanup.

## 9. Retrieval upgrades and multilingual support

- `QueryUnderstanding` normalizes Unicode NFKC, handles Devanagari combining marks (`\p{M}`), stop words, date expressions, entities, Hinglish/Hindi replacements and synonym groups, producing canonical terms/intents/entities.
- `LocalVectorIndex.encode` canonicalizes tokens, deduplicates, bounds features (256 tokens) and adds bounded synonym features.
- `CentralMemory.searchFacts` combines:
  - exact/lexical and FTS4 match (bounded),
  - LIKE probes for inflected/Hindi/Hinglish terms outside recent rows (bounded),
  - entity/tag matching,
  - vector cosine similarity,
  - semantic/episodic/procedural/negative type signals and intent/type boosts,
  - date evidence,
  - multi-hop related expansion through `knowledge_relationships` with `related`/`multi_hop` evidence tags.
- Results expose transparent fields (`retrievalScore`, `relevanceScore`, `decayedConfidence`, `vectorSimilarity`, `matchedTerms`, `termCoverage`, `entityCoverage`, `evidenceTags`) and update last-accessed timestamps.
- `MemoryContentOptimization` chunk selection uses canonical multilingual matching and date bonus.

## 10. Drive fallback, ranking, synthesis and uncertainty handling

- `AutomaticMemoryRetriever` no longer treats non-empty local results as automatic suppression. `RetrievalEvidencePolicy.evaluateLocal` reports explicit reasons such as `local_empty`, `local_contradiction`, `weak_term_coverage`, `weak_relevance`, `missing_requested_entity`, `missing_requested_date`, `missing_procedure`, `missing_exclusion_evidence` and `low_decayed_confidence`.
- Verified Drive fallback runs when local evidence is insufficient, bounded to 8 chunks and respecting coroutine cancellation; failures degrade to local context with safe diagnostics.
- Local facts are ranked by the same transparent evidence policy and formatted with source/type/verification/confidence/decayed-confidence/confirmation counts and evidence tags.
- Archive excerpts are wrapped by `ExternalContentBoundary.wrapUntrusted` with source, retrieval timestamp, age, `ephemeral=true` and injection-resistant sanitization/instruction stripping.
- Prompt context explicitly requires honesty about absent answers, conflicts and untrusted external content; `PromptBuilder` stopped raw per-query `memory.searchFacts` duplication and contributes bounded continuity records plus open conflict notices.

## 11. Correction and mistake learning

- `CorrectionLearningPolicy` classifies feedback into explicit factual correction, preference correction, negative reaction or general feedback. Negative reactions alone (`no`, `wrong`, `galat hai`, etc.) are recorded as `needs_context` and never converted into factual claims or auto-promoted.
- `recordCorrectionFeedback` stores query hash (not raw query), target type/ID, linked memory ID, signal/kind, extracted key/value, confidence, review candidate ID, status and repeat count.
- Explicit corrections queue `learning_review` candidates with `explicit_correction` source and linked memory relationships; repeated identical feedback increments `repeat_count` while preserving first creation time.
- `WebAppBridge.submitMessageFeedback`, `getCorrectionFeedback`, `getMemoryHistory` and `getOpenMemoryConflicts` expose the flow. Query text is retained only for Normal Mode feedback linkage (Private Mode/sensitive/`/private` paths never store query text in normal memory).

## 12. Personal knowledge continuity

- `RetrievalEvidencePolicy.isContinuityFact` prioritizes project identity/purpose, goals, decisions, preferences, recurring instructions/procedures, assistant identity, development status and negative instructions.
- `PromptBuilder` injects bounded, evidence-tagged stored continuity records on every Normal Mode prompt, prioritizing them and including unresolved conflict notices. Actual stored records are used; no continuity values are hard-coded.
- `MemoryConsolidator` extracts the associated structured categories (project purpose/context, development status, decision, procedure, recurring instruction, assistant identity, goal, preference, episode, negative exclusion).

## 13. Privacy, Private Mode and external API trust boundary

- Normal Mode retrieval/learning exits before any private handling; `/private` commands and sensitive storage requests return locally before provider routing.
- Private archive excerpts pass through `PrivateSecretRedactor` and `ExternalContentBoundary.wrapUntrusted`; retrieval uses canonical multilingual terms.
- Private Mode system prompt honestly discloses that ordinary private messages are processed by the configured external AI provider under its policy; local AES-GCM/Keystore storage and 12-hour context expiry are unchanged.
- Assistant/provider output is only queued as unverified review candidates (`ai_response_unverified`), cannot overwrite permanent memory silently, and does not become continuity truth without approval.
- `CloudMemorySync` now uploads a scoped, sanitized Personal snapshot instead of raw facts and records content-free metadata.

## 14. Export, backup, restore sanitization and cloud continuity

- `DataExportPolicy` defines `personal` and `public` scopes; snapshots include `exportScope`, `portable`, `containsPersonalOnlyData`, per-fact `portable` and `sanitizationAudit` (excluded secrets/identifiers/personal records, originalsDeleted=false, privateModeIncluded=false, credentialsIncluded=false, audit timestamp).
- Public exports exclude messages, working datasets, archive references, learning review, temporary memories, conflicts, correction feedback, relationships and history; filter disallowed personal categories; redact email/phone/cloud/account identifiers/secrets in values, tags, entities and source references; never delete originals.
- Personal backups preserve memory conflicts, correction feedback, revisions, relationships and safe preferences; Public backups omit user-specific preferences/privacy metadata.
- Restore validates `DataExportPolicy.isCompatibleRestore`: Personal-only snapshots cannot be restored into a Public target; Public portable snapshots may restore into Personal. Backup preview and restore enforce this, and the bridge/file-picker flow now carries scope (`requestMemoryBackupExportWithScope`, `requestMemoryBackupImportWithScope`, `confirmRestoreMemoryBackupWithScope`; `MainActivity` stores pending scopes).
- Restore runs transactionally with schema/budget/integrity checks, rebuilds vectors for restored facts, clears query caches, and reports restore audit metadata. `replace=true` clears all new structured tables including conflicts and correction feedback.

## 15. Performance, boundedness, diagnostics and cancellation

- Retrieval queries are bounded (recent 1,200 scan, FTS limit 200, LIKE probes 6 × 80, vector/chunk limits, related anchors 3 × 2, Drive fallback 8 chunks, prompt cap 4,000 chars).
- Vector index rebuild is bounded to 5,000 rows and incremental for missing/dimension-mismatched rows.
- Drive manifest downloads/cache reuse and 3-day expiry cleanup from the existing architecture were preserved; expired cache rows are purged; cloud originals are never deleted.
- `RetrievalDiagnosticsPolicy.safeMetadata` logs counts, scores, reason codes, intents and a truncated SHA-256 query hash only — no private values, secrets or conversation content. `AutomaticMemoryRetriever` rethrows `CancellationException` and re-checks cancellation in `WebAppBridge`.

## 16. Verification results and blocked live checks

### Test execution (grouped, focused; no full suite)

Command used (with `JAVA_HOME`, `ANDROID_HOME` and `-Pandroid.aapt2FromMavenOverride`):

```text
./gradlew testDebugUnitTest --tests '<group classes>' --console=plain --no-daemon
```

| Test class | Tests | Result |
|---|---:|---|
| `Phase3HardeningTest` | 13 | PASS |
| `AutomaticMemoryRetrieverTest` | 6 | PASS |
| `UnifiedLearningEngineTest` | 4 | PASS |
| `MemoryConsolidationTest` | 8 | PASS |
| `MemoryConsolidationPolicyTest` | 4 | PASS |
| `MemoryLifecyclePolicyTest` | 9 | PASS |
| `MemoryContentOptimizationTest` | 6 | PASS |
| `SensitiveStorageDetectorTest` | 5 | PASS |
| `PrivateCommandParserTest` | 6 | PASS |
| `DriveManifestTest` | 8 | PASS |
| `DriveArchiveDiscoveryTest` | 3 | PASS |
| `CloudAccountSecurityTest` | 2 | PASS |
| `SafeResetPolicyTest` | 4 | PASS |
| **Total focused** | **78** | **PASS (0 failures/errors/skipped)** |

- Kotlin debug compilation: **PASS** (via successful gradle compile/test tasks).
- `Phase3HardeningTest` covers Hindi/Hinglish canonicalization, decay floors, weak/irrelevant/contradictory local fallback, evidence-tagged bounded prompt context, negative reaction vs correction classification, untrusted external wrapping/injection stripping, type/intent score boost, partial-evidence fallback, Public/Personal export sanitization and restore compatibility, structured extraction families, uncertain conflicts, and explicit-fact retention safety.
- FTS JOIN SQL syntax was additionally checked with a standalone SQLite in-memory probe (not a replacement for Android SQLite migration testing).

### NOT RUN / blocked

- Full 236+ JVM test suite, Android lint and APK/debug/release-signed builds were not run in this focused pass (per task testing discipline).
- Physical device/emulator: SQLite v7→v8 migration, FTS triggers, dataset compression/indexing, Android Keystore encryption/readback, `BiometricPrompt`/device credential, TTS and UI flows were not executed.
- Live Google Drive/pCloud OAuth, manifest update/download, SHA-256 archive verification, quota rotation and provider API calls were not verified; no accounts/network were used.
- Release-signed APK verification remains blocked by unset `SYNA_RELEASE_STORE_FILE`, `SYNA_RELEASE_STORE_PASSWORD`, `SYNA_RELEASE_KEY_ALIAS`, `SYNA_RELEASE_KEY_PASSWORD`.
- Phase 3 is therefore **not marked fully complete** merely from compilation/unit tests. Recommended next validation: run focused Android/Robolectric or on-device database migration tests, then full JVM suite/lint, then signed build and live cloud/device smoke tests.
