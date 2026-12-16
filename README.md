<div align="center">

<img src="assets/branding/syna-mark.svg" alt="SYNA logo" width="112" />

# SYNA

### INTELLIGENCE. MEMORY. AUTOMATION.

**A modular Android AI assistant built to connect personal intelligence with your device.**

[Architecture](docs/ARCHITECTURE.md) · [Build Guide](docs/BUILD_GUIDE.md) · [Security](docs/SECURITY.md) · [Permissions](docs/PERMISSIONS.md) · [Roadmap](docs/ROADMAP.md)

![Platform](https://img.shields.io/badge/Platform-Android-35DDF5?style=flat-square)
![Language](https://img.shields.io/badge/Language-Kotlin-7F52FF?style=flat-square)
![UI](https://img.shields.io/badge/Interface-WebView%20%2B%20WebGL-00B8D9?style=flat-square)
![Status](https://img.shields.io/badge/Project-In%20Development-2EA043?style=flat-square)

</div>

---

## Overview

SYNA is a modular Android assistant project combining native Android capabilities, a web-based interface, AI provider routing, persistent memory, device intelligence, and user-approved actions.

The Android layer provides device integration and security boundaries, while the frontend presents the assistant experience and the intelligence modules coordinate context, memory, and supported actions.

> **Project naming:** SYNA is the public product name. The GitHub repository remains `SYNA-3.0` for compatibility with existing links.

## Core capabilities

| Area | Implementation documented in this repository |
|---|---|
| AI orchestration | AI Provider Router, Token Manager, Prompt Builder, Tool Registry |
| Context & intelligence | Context Engine, Device Intelligence, Routine Engine, Recommendation Engine |
| Memory | SQLite-based Central Memory and memory management |
| Android integration | Battery, storage, network, notification and supported device controls |
| Voice | Foreground-gated speech recognition flow |
| Security | Android Keystore-backed encryption, origin isolation and action approval |
| Diagnostics | Structured diagnostics and error records |
| Interface | Android WebView frontend, WebGL orb and modular settings |

Capabilities depend on Android version, granted permissions, configured providers, and the implementation state of each module. See the documentation before enabling device-level permissions.

## Architecture at a glance

```mermaid
flowchart TD
    U[User] --> UI[SYNA Interface]
    UI --> BR[WebApp Bridge]
    BR --> CORE[Assistant Core]
    CORE --> AI[AI Provider Router]
    CORE --> CTX[Context & Intelligence]
    CORE --> MEM[Central Memory]
    CORE --> TOOLS[Tool Registry]
    TOOLS --> APPROVAL[Action Approval]
    APPROVAL --> ANDROID[Android Services]
    CORE --> DIAG[Diagnostics]
    SEC[Secure Storage & Privacy] --- CORE
```

For the detailed module map, see [Architecture](docs/ARCHITECTURE.md).

## Interface

Add genuine application screenshots to `assets/screenshots/` as the UI stabilizes. Suggested captures:

- Main assistant conversation
- AI provider and model settings
- Memory and context view
- Device intelligence dashboard
- Diagnostics and permissions screens

Do not use concept art as a substitute for real application screenshots.

## Getting started

### Requirements

- JDK 17
- Android SDK with API 35 platform and build tools
- Gradle 8.9 (or Android Studio with a compatible Gradle setup)

### Build and test

```bash
# Run unit tests
./gradlew testDebugUnitTest --no-daemon

# Build a debug APK
./gradlew assembleDebug --no-daemon
```

The debug APK is generated at:

```text
app/build/outputs/apk/debug/app-debug.apk
```

See the [Build Guide](docs/BUILD_GUIDE.md) for CI and release-signing details.

## Security and privacy

- Keep provider credentials out of source control.
- Store supported secrets using the Android Keystore-backed storage implementation.
- Review requested Android permissions before granting them.
- Sensitive device actions use explicit approval gates where implemented.
- Do not publish signing keystores, passwords, access tokens, or populated environment files.

Read the [Security Model](docs/SECURITY.md) and [Permission Guide](docs/PERMISSIONS.md).

## Documentation

| Document | Description |
|---|---|
| [Architecture](docs/ARCHITECTURE.md) | Native, frontend and intelligence module structure |
| [Build Guide](docs/BUILD_GUIDE.md) | Local build, tests and CI workflow |
| [Security](docs/SECURITY.md) | Credential handling and security boundaries |
| [Permissions](docs/PERMISSIONS.md) | Android permissions and user controls |
| [Roadmap](docs/ROADMAP.md) | Planned project organization and priorities |

## Development workflow

1. Create a focused feature or fix branch.
2. Keep changes scoped and document behavior changes.
3. Run the relevant unit tests and build checks.
4. Open a Pull Request with a clear summary and test evidence.
5. Never include credentials or private signing material in commits.

See [Contributing](CONTRIBUTING.md).

## Project status

SYNA is actively being developed. Features, compatibility, and implementation details may change between builds. The repository's build workflow currently documents a source version of **3.1.9** (version code **11**); the public product identity remains **SYNA**.

## License

No license file was found during the repository review. Until a license is added by the project owner, do not assume that the source is licensed for reuse, redistribution, or modification.
