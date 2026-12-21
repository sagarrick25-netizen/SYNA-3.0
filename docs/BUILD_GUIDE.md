# SYNA Android Build Guide

## Prerequisites
- JDK 17
- Android SDK (compileSdk 35, minSdk 26, targetSdk 35)
- Gradle 8.9 (or Android Studio Ladybug+)

## Local Build & Tests
```bash
# Run JVM unit tests
./gradlew testDebugUnitTest --no-daemon

# Compile Kotlin sources
./gradlew compileDebugKotlin --no-daemon

# Run Android lint
./gradlew lintDebug --no-daemon

# Build Debug APK
./gradlew assembleDebug --no-daemon
```
Output APK: `app/build/outputs/apk/debug/app-debug.apk`

On ARM64/Termux hosts, use a matching native `aapt2` with `-Pandroid.aapt2FromMavenOverride=/path/to/aapt2`. The Gradle resource task may print non-fatal `No package ID 7f found` diagnostics; always validate the generated APK with `aapt2 dump badging`, `aapt2 dump resources`, `unzip -t`, and `apksigner verify`.

## Release Build
`assembleRelease` uses R8 shrinking/resource shrinking and requires release signing credentials supplied outside source control:

- `SYNA_RELEASE_STORE_FILE`
- `SYNA_RELEASE_STORE_PASSWORD`
- `SYNA_RELEASE_KEY_ALIAS`
- `SYNA_RELEASE_KEY_PASSWORD`

The build fails closed when the release keystore or passwords are absent. Never place signing material in the repository or generated assets.

## CI / GitHub Actions
The workflow at `.github/workflows/build-apk.yml` sets up JDK 17 and Gradle 8.9, runs `testDebugUnitTest`, and on `main`/`master` builds a signed release APK, verifies its signature and fixed certificate fingerprint, then uploads `SYNA-3.0-release-apk`. Pull requests run unit tests and the debug verification job but do not release-sign. The `verify` job checks debug APK package ID, Gradle-derived version metadata, and scans the APK for packaged `.env` values or API-key patterns.

Current source version: `3.2.0` / version code `12`. Local AAPT2 may fail on non-x86 Android environments; a Kotlin-only compile that excludes `processDebugResources` is not a complete APK build. See [`docs/phase3/IMPLEMENTATION_PROGRESS.md`](phase3/IMPLEMENTATION_PROGRESS.md) for the Phase 3 completion record and verification results, and `PHASE1_PROGRESS.md` for earlier historical checkpoints.
