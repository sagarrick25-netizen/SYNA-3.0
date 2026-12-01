# SYNA 3.1 Build Guide

## Prerequisites
- JDK 17
- Android SDK (compileSdk 35, minSdk 26, targetSdk 35)
- Gradle 8.9 (or Android Studio Ladybug+)

## Local Build & Tests
```bash
# Run JVM unit tests
gradle testDebugUnitTest --no-daemon

# Build Debug APK
gradle assembleDebug --no-daemon
```
Output APK: `app/build/outputs/apk/debug/app-debug.apk`

## CI / GitHub Actions
The workflow at `.github/workflows/build-apk.yml` automatically sets up JDK 17 and Gradle 8.9, runs `testDebugUnitTest`, builds `assembleDebug`, and uploads `SYNA-3.1-debug-apk`.
