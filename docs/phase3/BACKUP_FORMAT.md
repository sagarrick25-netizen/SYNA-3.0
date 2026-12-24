# SYNA `.syna` local knowledge backup format

## Version 1 envelope

The portable file starts with the ASCII magic `SYNA-MEMORY-V1\n`, followed by a one-byte encryption flag.

- `0`: ZIP archive follows directly.
- `1`: 16-byte random salt, 12-byte random AES-GCM nonce, a 32-bit PBKDF2 round count, then an AES-256-GCM-encrypted ZIP archive.

Version 1 uses PBKDF2-HMAC-SHA256 with a bounded round count (normally 210,000) to derive the encryption key. AES-GCM authentication failure, an invalid header, unsupported schema, malformed archive or payload hash mismatch rejects the restore before database mutation. Keep an encrypted backup's passphrase somewhere safe; it is not stored by SYNA.

The ZIP contains `manifest.json` and `memory.json`. The manifest records format/version, creation time, application/database/learning-engine schema versions, record counts, payload byte count, SHA-256 integrity digest and explicit flags that credentials, model weights and Private Mode content are excluded. `memory.json` contains local permanent facts with stable IDs and provenance, chat history, every retained learning-review state, temporary memories with their original expiry timestamps, working dataset manifests and content when selected, verified Google Drive archive references, memory revisions, contradiction ledger entries, correction feedback linked to review candidates, knowledge relationships, non-secret learning configuration/preferences and operation history/checkpoints. Retrieval/vector indexes are rebuildable from source records and are regenerated for restored facts; ephemeral retrieval cache payloads are deliberately not copied. Cloud archive contents are referenced, not duplicated. The uncompressed payload is bounded to 192 MiB to allow Base64 expansion of a dataset collection within the default 100 MiB local storage budget.

### Export scopes

Every snapshot records `exportScope` (`personal` or `public`), `portable`, `containsPersonalOnlyData` and a `sanitizationAudit` block. `personal` snapshots preserve full non-private local continuity data with secrets/identifiers sanitized. `public` snapshots are portable and exclude chat history, working datasets, archive references, review/temporary/conflict/correction records, relationships, history, user preferences and private metadata; personal-only fact categories are omitted and account/cloud/phone/email identifiers are redacted. Originals are never deleted by export. Restore compatibility rejects restoring a Personal-only snapshot into a Public target, while a Public snapshot may be restored into Personal storage.

## Integrity and privacy

SHA-256 detects accidental corruption; it is not a digital signature and does not prove who created a file. Optional passphrase encryption protects confidentiality and authenticity of the archive contents with AES-GCM. Secret-shaped records and source references are omitted or redacted. API keys, OAuth tokens, passwords and Android Keystore keys are never included. Private vault payloads and pCloud private references are not included. Third-party model weights/tokenizers are not included; provider/model identifiers and non-secret configuration are all that can be restored. The device Keystore key does not migrate across reinstall; reinstallation recovery for the separate private archive requires a future user-controlled recovery-key design.

## Restore

The app validates the complete envelope, manifest, schema and payload hash before showing a preview. Merge is idempotent using stable record IDs/content hashes and chat duplicate checks. Replacement and merge are applied in a SQLite transaction, with storage-budget validation before commit. Any database, dataset-integrity or budget error rolls back the data transaction. Restore rebuilds vector indexes from source facts, preserves temporary expiry timestamps and remote archive references, and does not copy cloud contents. Reauthorization with cloud accounts is separate. A successful restore is data/index continuity, not model training or model-weight restoration.
