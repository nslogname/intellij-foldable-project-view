<div align="center">

# Foldable Project View Fix

**Declutter your IntelliJ Project View — fold config cruft, build artifacts, VCS-ignored & untracked files into clean expandable groups.**

[![JetBrains Marketplace](https://img.shields.io/jetbrains/plugin/v/29930.svg?style=flat-square&label=Marketplace&logo=jetbrains)](https://plugins.jetbrains.com/plugin/29930-foldable-project-view-fix)
[![Downloads](https://img.shields.io/jetbrains/plugin/d/29930.svg?style=flat-square&label=Downloads)](https://plugins.jetbrains.com/plugin/29930-foldable-project-view-fix)
[![IntelliJ Platform](https://img.shields.io/badge/IntelliJ%20Platform-2024.3%20--%202026.3-000000?style=flat-square&logo=intellijidea)](https://plugins.jetbrains.com/plugin/29930-foldable-project-view-fix)
[![Kotlin](https://img.shields.io/badge/Kotlin-JVM%2021-7F52FF?style=flat-square&logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![CI](https://github.com/nslogname/intellij-foldable-project-view/actions/workflows/ci.yml/badge.svg)](https://github.com/nslogname/intellij-foldable-project-view/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue?style=flat-square)](LICENSE)

**English** | [简体中文](README.zh-CN.md)

</div>

---

## Overview

**Foldable Project View Fix** is a maintained, enhanced derivative of the classic [Foldable Project View](https://github.com/hsz/intellij-foldable-projectview) plugin for IntelliJ-based IDEs (`2024.3` – `2026.3`).

It collapses noisy root or nested files (build artifacts, config files, VCS-ignored files, and untracked files) into clean expandable groups inside the Project View so your source code stays front and center.

---

## Features & Enhancements

- **Custom Glob Folding** — Fold files and directories matching flexible glob patterns (`*.md`, `LICENSE*`, `[Tt]est`, `*.[oa]`, POSIX negation `[!abc]`, recursive patterns).
- **Multi-VCS Ignore Support** — Native ignore rule parsing and caching for:
  - **Git** (`.gitignore` + global `core.excludesfile`, cached to avoid repeated `git` invocations)
  - **Mercurial** (`.hgignore` with both `glob` and `regexp` syntaxes)
  - **Subversion** (`svn:ignore` with dedicated caching layer)
  - Universal `ChangeListManager` fallback for other VCS providers
- **Fold Untracked Files** — Optionally fold files not yet added to version control.
- **Nested Directory Folding** — Toggle **"Fold in all directories"** to apply rules recursively beyond project roots.
- **Zero-Flicker Project View Refresh** — Only triggers a tree refresh when the set of folded files actually changes, eliminating tree collapse/expand flicker on file save.
- **High-Performance Scanning** — Iterative directory traversal (stack-overflow safe), cached module roots, and short-circuit VCS checks for large multi-module repositories.
- **Live Settings Preview & Bilingual UI** — Preview folding rules live in IDE Settings, with English & Simplified Chinese localization.

---

## Screenshots

| Root folding | Fold in all directories |
| :---: | :---: |
| <img src=".github/images/project-view.png" width="380" alt="Root files and VCS-ignored directories folded into one group"> | <img src=".github/images/fold-in-all-directories.png" width="380" alt="Matching files in nested directories folded with their path preserved"> |
| Matching root files and VCS-ignored directories are folded into a single group. | Matches from nested directories are folded too, with their directory path preserved. |

**Settings with live preview** — *Settings → Tools → Foldable Project View*

<img src=".github/images/settings.png" width="820" alt="Settings page with live Project View preview">

---

## Installation

### Option 1: Install from JetBrains Marketplace (Recommended)

- **Inside your IDE**: Open **Settings / Preferences → Plugins → Marketplace**, search for **`Foldable Project View Fix`**, and click **Install**.
- **Web page**: Visit [**JetBrains Marketplace — Foldable Project View Fix**](https://plugins.jetbrains.com/plugin/29930-foldable-project-view-fix).

### Option 2: Install from GitHub Releases

1. Download the latest `Foldable Project View Fix-*.zip` from [**GitHub Releases**](https://github.com/nslogname/intellij-foldable-project-view/releases/latest).
2. In your IntelliJ-based IDE, open **Settings / Preferences → Plugins → ⚙️ → Install Plugin from Disk...**.
3. Select the downloaded `.zip` archive and restart the IDE.

### Option 3: Build from Source

Requires **JDK 21**.

```bash
git clone https://github.com/nslogname/intellij-foldable-project-view.git
cd intellij-foldable-project-view

# Build plugin distribution zip (output in build/distributions/)
./gradlew buildPlugin
```

---

## Development & Code Quality

This repository enforces Kotlin code style via **ktlint** and runs automated tests on every push and pull request.

```bash
# Run Kotlin style checks
./gradlew ktlintCheck

# Auto-format Kotlin files
./gradlew ktlintFormat

# Run unit tests
./gradlew test

# Launch a sandbox IntelliJ IDEA instance with the plugin loaded
./gradlew runIde
```

See [CONTRIBUTING.md](CONTRIBUTING.md) for guidelines.

---

## Acknowledgements & Credits

This project is deeply inspired by and derived from [**intellij-foldable-projectview**](https://github.com/hsz/intellij-foldable-projectview) by [**Jakub Chrzanowski (`hsz`)**](https://github.com/hsz).

Sincere thanks to Jakub Chrzanowski and all contributors of the original plugin for creating the idea, architecture, and foundation of Foldable Project View. This fork/fix edition builds upon that work to maintain compatibility with modern IntelliJ Platform releases (`2024.3`–`2026.3`), add multi-VCS ignore engines (Git / Mercurial / SVN), fix glob edge cases, and eliminate Project View refresh flicker.

Also built using the [IntelliJ Platform Gradle Plugin](https://github.com/JetBrains/intellij-platform-gradle-plugin).

Thanks to the [**LINUX DO**](https://linux.do) community for the feedback, suggestions, and support.

---

## License

Released under the [MIT License](LICENSE), retaining original attribution to Jakub Chrzanowski.
