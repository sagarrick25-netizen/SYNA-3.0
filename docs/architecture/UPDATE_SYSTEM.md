# App Version and Update History

Updated 2026-12-06.

## Identity and release version

- Package: `com.syna.assistant`.
- At the start of this release task: `3.1.2`, version code `4`. Target source version: `3.1.3`, version code `5`.
- Signing configuration remains the existing release config; no credentials or key material were changed.
- In-place upgrade compatibility requires the same package and signing certificate plus higher version code. Local environment does not have permission to claim a release-signed APK was built/verified; CI signing identity must be checked when the actual APK is produced.

## Detection

`app/src/main/java/com/syna/assistant/diagnostics/UpdateHistoryManager.kt` compares the installed package version code with the last version code it persisted. First launch establishes a baseline, not an update. For installations predating this feature, Android `lastUpdateTime > firstInstallTime` is used only to establish that the package was updated; if the prior version was not locally recorded, it is displayed as **not recorded**. The timestamp stored is when SYNA first verified the version change at startup, not an invented installer completion time.

History is bounded at 20 entries, stored in app-private preferences, and includes actual previous/new version when known, code, detection timestamp, and verification method. A one-time pending notice is consumed after the WebView loads. Ordinary launches do not show update messages.

## Diagnostics

Application Overview exposes current version/code, install timestamp, previous version where known, last detected change and history. `buildTimestamp` remains `UNKNOWN`; no reproducible build timestamp is supplied by Gradle today.

## Upgrade validation still required

Build signed APK from code 4 using the existing signing identity; verify package, version, certificate continuity and device in-place install/data retention. Do not advise uninstall as a workaround. Installer labels such as “Update” depend on Android installer UI and are not guaranteed by the app.
