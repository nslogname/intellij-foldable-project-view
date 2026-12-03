# Contributing to Foldable Project View Fix

Thank you for your interest in contributing!

## Prerequisites

- **JDK 21**
- Git

## Workflow

1. Fork the repository and create a feature or fix branch from `main`.
2. Make your changes and add/update unit tests under `src/test/kotlin/`.
3. Verify code formatting and tests locally:
   ```bash
   ./gradlew ktlintCheck test buildPlugin
   ```
   To auto-fix formatting issues:
   ```bash
   ./gradlew ktlintFormat
   ```
4. Commit using clear, concise commit messages (Conventional Commits preferred: `feat:`, `fix:`, `perf:`, `docs:`, `test:`, `refactor:`).
5. Open a Pull Request describing the motivation and verification steps.
