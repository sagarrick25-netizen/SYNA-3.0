# Phase 4A / A1 — Unified Google integration setup and implementation notes

This document covers the Phase 4A/A1 Google integration: separate Gmail accounts, Gmail management, YouTube Data/Analytics/Reporting, the extensible service registry, AI tool routing, diagnostics, and the three-section **Cloud Connections** settings UI.

No live Google Cloud project, OAuth broker deployment, or real Gmail/YouTube account was used while implementing A1. Live OAuth/API checks remain **NOT RUN — DEFERRED** until the configuration below is completed.

## 1. Configuration names

### Device-side `.env` (public values only)

Import from **Settings → AI Provider Credentials → Choose .env file**. Recognized public keys:

| Logical name | `.env` key | Notes |
|---|---|---|
| `GOOGLE_ANDROID_CLIENT_ID` | `GOOGLE_ANDROID_CLIENT_ID` | Public Android OAuth client ID (used by the existing Drive flow). |
| `GOOGLE_GMAIL_WEB_CLIENT_ID` | `GOOGLE_GMAIL_WEB_CLIENT_ID` | Public Web OAuth client ID for Gmail/YouTube broker flow. |
| `GOOGLE_GMAIL_REDIRECT_URI` | `GOOGLE_GMAIL_REDIRECT_URI` | Must be an **HTTPS** redirect URI registered on the Web client, e.g. `https://broker.example.com/oauth/google/callback`. No query/fragment/userinfo. |
| `GOOGLE_GMAIL_OAUTH_BROKER_URL` | `GOOGLE_GMAIL_OAUTH_BROKER_URL` | Optional HTTPS origin of the broker. If omitted, the origin of the HTTPS redirect URI is used. |
| `GOOGLE_GMAIL_WEB_CLIENT_SECRET` | **not imported** | **Never** put the Web client secret in the device `.env`, APK, SharedPreferences, or WebView. It belongs only in the broker's server environment. If it appears in an imported file, SYNA reports that a secret was ignored and does not store it. |

Values are stored in the app's Keystore-backed secure storage (not in `models.json` or JavaScript-readable settings) and status APIs expose only configured/not-configured booleans.

### Broker-side environment (server only)

```sh
PORT=8080
GOOGLE_GMAIL_WEB_CLIENT_ID=...apps.googleusercontent.com
GOOGLE_GMAIL_WEB_CLIENT_SECRET=...   # server only; never committed, never in APK
GOOGLE_GMAIL_REDIRECT_URI=https://<your-broker-host>/oauth/google/callback
```

Deploy `backend/google-oauth/server.js` behind an HTTPS reverse proxy. See `backend/google-oauth/README.md` for the flow and endpoints.

### Google Cloud Console

1. Enable Gmail API, YouTube Data API v3, YouTube Analytics API, and YouTube Reporting API.
2. Create an OAuth consent screen with only the scopes needed:
   - `openid`, `email` — identify the connected account for separate account slots.
   - `https://www.googleapis.com/auth/gmail.readonly` — search/read messages, threads, labels, attachments.
   - `https://www.googleapis.com/auth/gmail.compose` — create/update/reply drafts (requested when composing is activated).
   - `https://www.googleapis.com/auth/gmail.send` — send a draft after explicit confirmation (requested only when sending is activated).
   - `https://www.googleapis.com/auth/gmail.modify` — archive/read-unread/star/trash (requested only when organize is activated).
   - `https://www.googleapis.com/auth/youtube.readonly` — YouTube Data API read operations.
   - `https://www.googleapis.com/auth/yt-analytics.readonly` — channel-owner YouTube Analytics and Reporting (requested only when analytics/reporting is activated).
3. Create a **Web application** OAuth client, add the HTTPS redirect URI `https://<your-broker-host>/oauth/google/callback`, and copy the client ID into the device `.env` (public) and the client secret into the broker environment (server only).
4. For the existing Drive flow, keep the Android OAuth client registered for package `com.syna.assistant` and the signing certificate SHA-1.

## 2. Account separation

- **A. Google Drive** — existing Phase 3 Drive accounts (`CloudAccountManager`, slots 1–2, `cloud_google_drive_*` keys) are unchanged. Drive authorization uses the Android Google Identity flow.
- **B. Email Connections** — Gmail account slots A and B are stored under separate `google_gmail_<slot>_access|refresh|expires` secrets and metadata. They are independent of Drive and from each other. Account A can be the existing personal Gmail; Account B can be the separate Google account used for Drive/datasets/archives. Never mix tokens; disconnecting one slot revokes/deletes only that slot.
- **C. Google Services** — YouTube uses its own slots (`google_youtube_<slot>_*`), separate from Gmail and Drive. The service registry shows actual implementation and authorization state for Drive, Gmail, YouTube Data, YouTube Analytics, YouTube Reporting, and capability-only registrations for Calendar, Sheets, Docs, People, and Tasks (clearly marked not implemented, no scopes requested).

## 3. OAuth flow

1. App creates random state + PKCE verifier (`S256`) and stores the verifier in Keystore-backed storage.
2. App opens `https://<broker>/oauth/google/start?...` in the browser with `client_id`, HTTPS `redirect_uri`, minimal scopes (existing + newly activated + `openid email`), `state`, and PKCE challenge.
3. Broker validates the request/scope allowlist, redirects to Google; Google redirects back to the broker HTTPS callback.
4. Broker stores the authorization code server-side and redirects to `syna://cloud-oauth?provider=<gmail|youtube>&state=...&handshake=...`.
5. App validates `state`/provider, consumes the pending handshake once, and POSTs `/oauth/google/exchange` over TLS with the handshake, state, and PKCE verifier.
6. Broker consumes the one-time handshake, checks PKCE, performs the code exchange with the server-side client secret, resolves the account email via OpenID userinfo, and returns tokens over TLS.
7. App stores tokens per service+slot, verified by readback, with rollback on failure.
8. Token refresh (`POST /oauth/google/refresh`) and disconnect revocation (`POST /oauth/google/revoke`) also go through the broker. Disconnect only affects the chosen service+slot.

All HTTP clients disable redirects for API calls; API/download hosts are fixed allowlists or hard-coded Google endpoints. Diagnostics never contain tokens, client secrets, auth codes, request bodies, or full email content.

## 4. Gmail operations (allowlisted tools)

- `gmail_search` — query keyword, from, to, subject, after/before (`YYYY/MM/DD`, strict calendar validation), unread, has_attachment, label, mailbox; bounded results and metadata summaries.
- `gmail_read_message`, `gmail_read_thread` — headers, labels, plain-text body, HTML safely converted to text (scripts/styles removed), attachment metadata; bounded body sizes.
- `gmail_list_labels`, `gmail_list_drafts`, `gmail_get_draft`.
- `gmail_create_draft`, `gmail_update_draft` — To/Cc/Bcc/Subject/plain-text body with RFC 2822 MIME and header-injection prevention.
- `gmail_reply_draft` — reply / reply_all / forward with correct `In-Reply-To`, `References`, `threadId`, and quoted/forwarded body.
- `gmail_send_draft` — **mandatory explicit native confirmation** with recipient/subject/preview; only sends an existing draft; persisted send guard blocks duplicate sends; ambiguous failures (timeout/network/5xx) return `send_outcome_unknown` and are never retried automatically.
- `gmail_modify_message` — archive, mark_read, mark_unread, star, unstar.
- `gmail_trash_message` — **mandatory explicit native confirmation**; move to Trash only (no permanent delete tool).
- `gmail_list_attachments`, `gmail_download_attachment` — filename/path traversal validation, MIME allowlist, blocked executable/script extensions, 10 MiB size cap, metadata-vs-download size check, app-private canonical storage path, bounded text preview only for plain-text types; no execution.

Account selection: if more than one Gmail account is connected and the user has not clearly named one, the tool returns `state: account_selection_required` with `question: "Which Gmail account should I use?"` and the connected emails. No silent fallback or account switching.

## 5. YouTube operations (allowlisted tools)

- Data API v3: `youtube_search` (videos/channels/playlists, filters, recency via `published_after`/`order=date`, pagination, quota-limited page size), `youtube_video_info`, `youtube_channel_info` (id/handle/mine), `youtube_comments` (public comment threads; no comment posting tool). Results contain canonical links and real metadata/statistics only; missing stats are marked unavailable, not fabricated.
- Analytics API v2: `youtube_analytics_report` — authenticated channel-owner (`channel==MINE`) metrics: views, watch time (`estimatedMinutesWatched`, `averageViewDuration`, `averageViewPercentage`), subscribers gained/lost, engagement (likes, dislikes, comments, shares), dimensions (day/video/country/deviceType/insightTrafficSourceType), sort, bounded rows; optional `compare_start_date`/`compare_end_date` returns previous period and metric deltas/percent changes; unavailable metrics are explicitly `unavailableMetrics` / null, never zero-filled. Requires analytics permission (`yt-analytics.readonly`).
- Reporting API v1: `youtube_reporting_types` (discovery), `youtube_reporting_jobs`, `youtube_reporting_job` (single job status/metadata), `youtube_reporting_create` (create job; confirmed), `youtube_reporting_reports`, `youtube_reporting_download` (metadata + allowlisted HTTPS download; CSV-only preview with bounded rows and spreadsheet-formula sanitization; optional save to app-private folder; binary report types are refused). Reporting is asynchronous bulk reporting, distinct from Analytics.

## 6. AI tool routing and safety

- Google tools are registered in `ToolRegistry` via `GoogleToolSchemas`; `ToolCallValidator` enforces allowlisted tool names, argument types, enum values, integer ranges, and rejects unknown fields (including arbitrary URLs/methods).
- `PromptBuilder` includes routing/safety guidance: tool-only Gmail/YouTube operations, exact account clarification question, no invented links/stats, no full-mailbox dumps, no email content automatically saved to memory/Drive, no claims of send unless `ok=true`, no retry after unknown send outcome, and honest reporting of permission/configuration errors.
- Send and trash are in `ActionApprovalManager.ALWAYS_SENSITIVE` and additionally force confirmation even if privacy sensitive-action confirmation is disabled. YouTube Reporting job creation is also confirmed.
- Existing Phase 3 security policies and Private Mode behavior are preserved; Gmail content is only returned to the current tool response (bounded) and is not ingested into Permanent Memory or Drive archives automatically.
- Diagnostics: API calls record service, operation, masked account identifier, HTTP status, error category, timestamp, duration, retry count, and correlation ID. Token/OAuth events record only service, slot, and status. Retry policy allows up to 2 bounded retries with short backoff only for idempotent GET/HEAD on 429/5xx/timeouts; non-idempotent requests are never retried. Single 401 refresh is attempted through the broker and the request is replayed once.

## 7. What remains to be verified live (NOT RUN — DEFERRED)

Full JVM/Android instrumentation builds, device installation, live Google OAuth/consent, broker deployment, Gmail API calls, YouTube Data/Analytics/Reporting API calls, Drive/pCloud regression, token refresh/revocation against Google, diagnostics on a real device, large database/backup tests, lint, and release APK verification were **not run** for A1 and must not be treated as passed. Lightweight unit/static checks cover only the pure logic described in the A1 report.
