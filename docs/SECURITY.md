# SYNA 3.1 Security Model

1. **Keystore-Backed Legacy Secrets**: `SecureStorage` encrypts keys saved inside the app (`llm_api_key`, `memory_api_key`, `voice_api_key`) using AES-256-GCM keys stored in `AndroidKeyStore`.
2. **Provider Credentials**: the Gradle config task packages only `models.json`; it removes the obsolete generated `syna.env` asset from earlier builds. A user-selected `.env` is parsed for configured provider slots and stored in Android Keystore-backed app-private storage. Credential values are never returned to the WebView.
3. **Zero Plaintext Key Exposure to WebView**: `SettingsStore.toJson()` sends key-presence flags and masked legacy previews, never plaintext credentials.
4. **Origin Isolation**: `MainActivity` uses `WebViewAssetLoader` on `https://appassets.androidplatform.net` and blocks navigation to external hosts inside the privileged WebView.
5. **Network Security**: `android:usesCleartextTraffic="false"` and `network_security_config.xml` block unencrypted HTTP.
6. **Backup Exclusion**: `backup_rules.xml` and `data_extraction_rules.xml` exclude `syna_secure_prefs.xml` and `syna_3_settings.xml`.
7. **Sensitive Action Approval**: `ActionApprovalManager` requires explicit user confirmation before executing calls, SMS, or UI taps/typing.
8. **Log Redaction**: `PrivacyController.sanitizeForLogs` strips API keys and Bearer tokens before storing diagnostic records.
