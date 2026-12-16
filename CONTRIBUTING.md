# Contributing to SYNA

Thank you for your interest in improving SYNA.

## Before you start

- Read the [README](README.md), [Architecture](docs/ARCHITECTURE.md), and [Security](docs/SECURITY.md) documentation.
- Check existing Issues and Pull Requests before starting duplicate work.
- For substantial changes, open an Issue first to discuss scope and design.

## Development workflow

1. Fork the repository or create a focused branch.
2. Use a descriptive branch name, such as `fix/notification-permission` or `feature/memory-search`.
3. Keep each change focused and avoid unrelated formatting changes.
4. Add or update tests when behavior changes.
5. Run:

   ```bash
   ./gradlew testDebugUnitTest --no-daemon
   ./gradlew assembleDebug --no-daemon
   ```

6. Open a Pull Request against `main`.

## Pull Request checklist

- [ ] The purpose and user impact are explained.
- [ ] Relevant tests have been added or updated.
- [ ] Tests and build checks have been run, or limitations are stated.
- [ ] Documentation is updated where needed.
- [ ] No API keys, passwords, populated environment files, or signing files are included.
- [ ] Permission and privacy implications are explained.

## Security issues

Do not disclose exploitable vulnerabilities in public Issues. Use the repository's private vulnerability-reporting options if enabled by the owner.

## Scope and expectations

Contributions should be technically justified, respectful, testable, and consistent with SYNA's privacy and security goals.
