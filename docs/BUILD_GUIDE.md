# SYNA Android Build Guide

## Prerequisites
- JDK 17
- Android SDK (compileSdk 35, minSdk 26, targetSdk 35)
- Gradle 8.9 (or Android Studio Ladybug+)

## Local Build & Tests
```bash
# Run JVM unit tests
./gradlew testDebugUnitTest --no-daemon

# Build Debug APK
./gradlew assembleDebug --no-daemon
```
Output APK: `app/build/outputs/apk/debug/app-debug.apk`

## CI / GitHub Actions
The workflow at `.github/workflows/build-apk.yml` sets up JDK 17 and Gradle 8.9, runs `testDebugUnitTest`, and on `main`/`master` builds a signed release APK, verifies its signature and fixed certificate fingerprint, then uploads `SYNA-3.0-release-apk`. Pull requests run unit tests but do not release-sign.

Current source version: `3.1.9` / version code `11`. Local AAPT2 may fail on non-x86 Android environments; a Kotlin-only compile that excludes `processDebugResources` is not a complete APK build. See `PHASE1_PROGRESS.md` for exact verification results for this checkout.
