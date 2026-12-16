# Phase 3 cloud authorization setup

Cloud features remain local and show **Not Connected** until the corresponding account is authorized. No credentials are bundled in the APK. The root `.env` is ignored by Git and should never be copied to a release artifact.

## Optional configuration values

The tracked `.env.example` contains empty placeholders:

- `PCLOUD_CLIENT_ID=` — OAuth application identifier from the pCloud developer console.

Import a locally completed `.env` from **Settings → AI Provider Credentials → Choose .env file**. SYNA imports recognized values into encrypted app-private storage. Do not commit or share the completed file. OAuth access and refresh tokens are stored separately in encrypted storage; they are never put in `models.json` or the APK.

## Google Drive

1. Create or select a Google Cloud project and enable Google Drive API.
2. Configure an Android OAuth client for package `com.syna.assistant` and the installed build's signing certificate SHA-1. Google Identity Services is used on Android; no Google client ID is imported through `.env`.
3. Authorize each of the two account slots separately from **Settings → Cloud Connections**. Android's authorization SDK refreshes access through the existing Google account grant when the app resumes. A background job keeps its current access token encrypted and retries later if it expires before a refresh.
4. The app requests `drive.file` for files it creates and read-only storage quota metadata. It checks the live account `storageQuota` and leaves a 50 MiB safety buffer. Upload is recorded as archived only after download and SHA-256 verification.

Drive storage is shared with the user's other Google services and is not treated as a separate fixed quota. Missing authorization or exhausted quota leaves the local dataset intact for a later retry.

## pCloud

1. Create an OAuth application in the pCloud developer console and configure the redirect URI `syna://cloud-oauth` if the provider console requires one.
2. Import its client ID as `PCLOUD_CLIENT_ID`.
3. Authorize from **Settings → Cloud Connections → Connect pCloud**.
4. Private records are encrypted locally before upload. The remote bytes are downloaded and hash-checked before the app removes the local ciphertext payload. The local vault retains only a remote reference and ciphertext hash; retrieval occurs only while Private Mode is active and decrypts on-device after device authentication.

## Operational limits

Cloud account authorization and real remote upload/retrieval require user configuration, network access, and consent. They are not simulated or considered verified by a successful APK build. Google Drive uses the supported Google Identity Services Android authorization flow; Google documents that obtaining a server refresh token for fully offline access requires a backend, which this project does not add. Jobs therefore retry on app resume after Android can refresh the granted access. A missing credential or failed verification preserves the only local copy. Private Mode is a separate encrypted note/chat area, not a password manager. Private vault data is excluded from Android backup and from `.syna` memory backups.
