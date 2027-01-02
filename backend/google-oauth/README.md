# SYNA Google OAuth broker (Gmail + YouTube)

This reference service keeps the confidential Google **Web OAuth client secret** off the Android device. The APK stores only public identifiers (`GOOGLE_GMAIL_WEB_CLIENT_ID`, HTTPS redirect/broker URL) and encrypted access/refresh tokens obtained through this broker.

## Why a broker is required

Gmail's Web OAuth client issues a `client_secret` that must never be packaged in an APK, exposed to WebView JavaScript, logged, or committed to Git. Android OAuth clients cannot obtain a server refresh token for offline Gmail/YouTube use. The broker performs the authorization-code exchange and refresh using its server-side environment, while the Android app uses PKCE (`S256`) and OAuth `state` validation.

## Google Cloud Console setup

1. Enable **Gmail API**, **YouTube Data API v3**, **YouTube Analytics API** and **YouTube Reporting API** in the project.
2. Configure the Google OAuth consent screen with only the scopes you intend to use:
   - `openid` and `email` (automatically requested by the app to identify the connected account for separate account slots).
   - Gmail: `gmail.readonly` initially; `gmail.compose` / `gmail.send` when sending is activated; `gmail.modify` when archive/read/star/trash is activated.
   - YouTube: `youtube.readonly`; `yt-analytics.readonly` when channel-owner Analytics/Reporting is activated.
3. Create a **Web application** OAuth client. Add the HTTPS authorized redirect URI:
   `https://<your-broker-host>/oauth/google/callback`
4. Keep the Web client **ID** and **redirect URI** in the app's imported `.env`; keep the Web client **secret** only in the broker's server environment. The app deliberately ignores and never stores `GOOGLE_GMAIL_WEB_CLIENT_SECRET` if it appears in an imported `.env`.

## Server environment

```sh
PORT=8080
GOOGLE_GMAIL_WEB_CLIENT_ID=...apps.googleusercontent.com
GOOGLE_GMAIL_WEB_CLIENT_SECRET=...            # server only — never in APK or .env imported to device
GOOGLE_GMAIL_REDIRECT_URI=https://<your-broker-host>/oauth/google/callback
```

Run `node backend/google-oauth/server.js` behind an HTTPS reverse proxy. Do not expose plain HTTP. The service validates client ID, HTTPS redirect, allowlisted scopes, PKCE verifier/challenge, state, and one-time handshake TTL, and bounds request bodies. Tokens are returned only over TLS to the app and are never logged.

## Device-side `.env` (public values only)

```sh
GOOGLE_ANDROID_CLIENT_ID=...apps.googleusercontent.com
GOOGLE_GMAIL_WEB_CLIENT_ID=...apps.googleusercontent.com
GOOGLE_GMAIL_REDIRECT_URI=https://<your-broker-host>/oauth/google/callback
GOOGLE_GMAIL_OAUTH_BROKER_URL=https://<your-broker-host>
```

Import this file from **Settings → AI Provider Credentials → Choose .env file**. Import stores these public configuration values in Keystore-backed app storage (so they are not exposed to JavaScript); the Web client secret is never imported or stored. If the broker URL is omitted, the origin of the HTTPS redirect URI is used only when it is a bare HTTPS origin.

## OAuth flow

1. App creates random `state` and PKCE verifier, stores them securely, and opens `GET /oauth/google/start`.
2. Broker redirects to Google; Google returns to `GOOGLE_GMAIL_REDIRECT_URI` with `code` and `state`.
3. Broker stores the code server-side and redirects to `syna://cloud-oauth?provider=<gmail|youtube>&state=...&handshake=...`.
4. App validates `state`, consumes its pending handshake, and calls `POST /oauth/google/exchange` over TLS with the handshake, state, and PKCE verifier.
5. Broker validates the one-time handshake, state, and `sha256(verifier) == challenge`, exchanges the code with Google using the server secret, resolves the account email, and returns access/refresh tokens.
6. App stores tokens in Android Keystore-backed secure storage per service and account slot. Refresh and disconnect (`POST /oauth/google/refresh`, `/oauth/google/revoke`) also go through the broker, so the client secret never reaches the device.

## Isolation and limitations

- Gmail account slots 1–2 and YouTube account slots 1–2 are separate from each other and from Google Drive's existing tokens.
- Disconnecting one slot/service revokes and deletes only that slot; other slots/services remain authorized.
- Live Gmail/YouTube OAuth, broker deployment, token refresh/revocation and API calls were **not executed** in this environment; they require your Google Cloud project, deployed HTTPS broker and real test accounts. See `docs/phase4/A1_GOOGLE_INTEGRATION.md`.
