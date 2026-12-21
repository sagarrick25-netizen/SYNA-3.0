# SYNA 3.2 Security Model

1. **Keystore-Backed Legacy Secrets**: `SecureStorage` encrypts keys saved inside the app (`llm_api_key`, `memory_api_key`, `voice_api_key`) using AES-256-GCM keys stored in `AndroidKeyStore`.
2. **Provider Credentials**: the Gradle config task packages only `models.json`; it removes the obsolete generated `syna.env` asset from earlier builds. A user-selected `.env` is parsed for configured provider slots and stored in Android Keystore-backed app-private storage. Credential values are never returned to the WebView.
3. **Zero Plaintext Key Exposure to WebView**: `SettingsStore.toJson()` sends key-presence flags and masked legacy previews, never plaintext credentials.
4. **Origin Isolation**: `MainActivity` uses `WebViewAssetLoader` on `https://appassets.androidplatform.net` and blocks navigation to external hosts inside the privileged WebView.
5. **Network Security**: `android:usesCleartextTraffic="false"` and `network_security_config.xml` block unencrypted HTTP.
6. **Backup Exclusion**: `backup_rules.xml` and `data_extraction_rules.xml` exclude `syna_secure_prefs.xml` and `syna_3_settings.xml`. `.syna` local backups exclude credentials, tokens, model weights, Private Mode content and pCloud private references; optional passphrase encryption uses PBKDF2-HMAC-SHA256 plus AES-256-GCM.
7. **Sensitive Action Approval**: `ActionApprovalManager` requires explicit user confirmation before executing calls, SMS, or UI taps/typing.
8. **Log Redaction**: `PrivacyController.sanitizeForLogs` strips API keys and Bearer tokens before storing diagnostic records.
9. **Private Vault Isolation**: Private Mode requires device authentication, uses a separate encrypted SQLite vault, never sends `/private` commands or vault content to AI providers, clears private chat on exit/expiry, and never falls through to Normal Mode after session expiry.
10. **Cloud Archive Verification**: Normal Mode datasets and Private Mode ciphertext are retained locally until remote readback and SHA-256 verification succeed. Google Drive uploads use only the dedicated `SYNA` folder; dataset archive retries are idempotent by UUID.
