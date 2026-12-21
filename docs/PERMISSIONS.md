# SYNA 3.2 Permissions

| Permission / Service | Purpose | User Control |
|---|---|---|
| `INTERNET` & `ACCESS_NETWORK_STATE` | AI provider requests & connectivity checks | Required for cloud AI |
| `RECORD_AUDIO` | Voice input (`SpeechRecognizer`) | Runtime prompt |
| `USE_BIOMETRIC` | Private Mode local device authentication | Runtime prompt / device settings |
| `POST_NOTIFICATIONS` | Foreground assistant notification | Runtime prompt (Android 13+) |
| `CALL_PHONE` | Direct calling (`ACTION_CALL`), falls back to dialer if denied | Runtime + Action Approval |
| `SET_ALARM` | Setting alarms via Android Clock | On-demand |
| `QUERY_ALL_PACKAGES` | Launching installed apps by name | Manifest |
| `BIND_ACCESSIBILITY_SERVICE` | Screen inspection & UI automation | Explicit Android Settings toggle |
| `BIND_NOTIFICATION_LISTENER_SERVICE` | Local notification grouping & summaries | Explicit Android Settings toggle |
