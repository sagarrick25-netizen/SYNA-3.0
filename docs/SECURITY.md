# SYNA 3.1 Security Model

1. **Keystore-Backed Secrets**: `SecureStorage` encrypts API keys (`llm_api_key`, `memory_api_key`, `voice_api_key`) using AES-256-GCM keys stored in `AndroidKeyStore`.
2. **Zero Plaintext Key Exposure**: `SettingsStore.toJson()` only sends `has*ApiKey` booleans and masked previews (`sk-••••1234`) to the WebView.
3. **Origin Isolation**: `MainActivity` uses `WebViewAssetLoader` on `https://appassets.androidplatform.net` and blocks navigation to external hosts inside the privileged WebView.
4. **Network Security**: `android:usesCleartextTraffic="false"` and `network_security_config.xml` block unencrypted HTTP.
5. **Backup Exclusion**: `backup_rules.xml` and `data_extraction_rules.xml` exclude `syna_secure_prefs.xml` and `syna_3_settings.xml`.
6. **Sensitive Action Approval**: `ActionApprovalManager` requires explicit user confirmation before executing calls, SMS, or UI taps/typing.
7. **Log Redaction**: `PrivacyController.sanitizeForLogs` strips API keys and Bearer tokens before storing diagnostic records.
