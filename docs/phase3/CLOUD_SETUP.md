# Phase 3 cloud authorization setup

Cloud features remain local and show **Not Connected** until the corresponding account is authorized. No credentials are bundled in the APK. The root `.env` is ignored by Git and should never be copied to a release artifact.

## Optional configuration values

The tracked `.env.example` contains empty placeholders:

- `PCLOUD_CLIENT_ID=` — OAuth application identifier from the pCloud developer console.

Import a locally completed `.env` from **Settings → AI Provider Credentials → Choose .env file**. SYNA imports recognized values into encrypted app-private storage. Do not commit or share the completed file. OAuth access tokens are stored separately in encrypted storage; they are never put in `models.json` or the APK.

## Google Drive

1. Create or select a Google Cloud project and enable Google Drive API.
2. Configure an Android OAuth client for package `com.syna.assistant` and the installed build's signing certificate SHA-1. Google Identity Services is used on Android; no Google client ID is imported through `.env`.
3. Authorize each of the two account slots separately from **Settings → Cloud Connections**. Android's authorization SDK refreshes access through the existing Google account grant when the app resumes; expired tokens are refreshed silently for existing accounts, and interactive failures/cancellation show explicit loading, cancelled or error states.
4. The app requests `drive.file` for files it creates and read-only storage quota metadata. It checks the live account `storageQuota` and leaves a 50 MiB safety buffer. Datasets enter the immediate upload queue; a dataset is recorded as archived only after remote download and SHA-256 verification. The 7-day local staging-copy window starts only after that verification; an unverified or failed upload keeps the local staging copy for retry. Users may delete the local staging copy earlier with **Delete Local Copy** once the upload is verified.
5. Downloaded Drive archives are cached locally only after metadata, versioned-manifest and SHA-256 checks succeed. That temporary Drive retrieval cache is separate from permanent memory and from local dataset staging copies, expires after 3 days, and is cleaned independently; Drive originals are never deleted by cache cleanup.

Drive storage is shared with the user's other Google services and is not treated as a separate fixed quota. Missing authorization or exhausted quota leaves the local dataset intact for a later retry.

## pCloud

1. Create an OAuth application in the pCloud developer console and configure the redirect URI `syna://cloud-oauth` if the provider console requires one.
2. Import its client ID as `PCLOUD_CLIENT_ID`.
3. Authorize from **Settings → Cloud Connections → Connect pCloud**. Callbacks are accepted only while a persisted pending authorization handshake exists; state is validated, the returned pCloud host is restricted to `https://pcloud.com` / `https://*.pcloud.com`, and the token is validated with pCloud before it is stored and read back from secure storage. Cancellation, timeout and failure clear the pending handshake and return the UI to a non-loading state.
4. Private records are encrypted locally before upload. The remote bytes are downloaded and hash-checked before the app removes the local ciphertext payload. The local vault retains only a remote reference and ciphertext hash; retrieval occurs only while Private Mode is active and decrypts on-device after device authentication.

## Operational limits

Cloud account authorization and real remote upload/retrieval require user configuration, network access, and consent. They are not simulated or considered verified by a successful APK build; no real Google Drive/pCloud accounts were available in the 2026-12-22 QA environment, so live OAuth, quota rotation, upload/readback and retrieval remain user/hardware tests. Google Drive uses the supported Google Identity Services Android authorization flow; Google documents that obtaining a server refresh token for fully offline access requires a backend, which this project does not add. Jobs therefore retry on app resume after Android can refresh the granted access. A missing credential or failed verification preserves the only local copy. Private Mode is a separate encrypted note/chat area, not a password manager. Private vault data is excluded from Android backup and from `.syna` memory backups.
