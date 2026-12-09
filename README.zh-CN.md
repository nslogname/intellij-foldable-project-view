<div align="center">

# Foldable Project View Fix

**让 IntelliJ 项目视图保持清爽 — 将配置文件、构建产物、VCS 忽略文件与未追踪文件折叠为可展开分组。**

[![JetBrains Marketplace](https://img.shields.io/jetbrains/plugin/v/29930.svg?style=flat-square&label=Marketplace&logo=jetbrains)](https://plugins.jetbrains.com/plugin/29930-foldable-project-view-fix)
[![Downloads](https://img.shields.io/jetbrains/plugin/d/29930.svg?style=flat-square&label=Downloads)](https://plugins.jetbrains.com/plugin/29930-foldable-project-view-fix)
[![IntelliJ Platform](https://img.shields.io/badge/IntelliJ%20Platform-2024.3%20--%202026.3-000000?style=flat-square&logo=intellijidea)](https://plugins.jetbrains.com/plugin/29930-foldable-project-view-fix)
[![Kotlin](https://img.shields.io/badge/Kotlin-JVM%2021-7F52FF?style=flat-square&logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![CI](https://github.com/nslogname/intellij-foldable-project-view/actions/workflows/ci.yml/badge.svg)](https://github.com/nslogname/intellij-foldable-project-view/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue?style=flat-square)](LICENSE)

[English](README.md) | **简体中文**

</div>

---

## 项目简介

**Foldable Project View Fix** 是基于经典 IntelliJ 插件 [Foldable Project View](https://github.com/hsz/intellij-foldable-projectview) 持续维护与增强的版本，支持 **IntelliJ 2024.3 – 2026.3** 全系列 IDE。

它可以将项目根目录或子目录中的噪声文件（构建产物、配置文件、VCS 忽略文件、未追踪文件等）自动折叠进独立的可展开分组，让你的核心源码目录始终清晰聚焦。

---

## 核心特性与增强

- **自定义 Glob 规则折叠**：支持 `*.md`、`LICENSE*`、`[Tt]est`、`*.[oa]`、POSIX 取反 `[!abc]` 以及递归匹配等灵活模式。
- **多 VCS 忽略文件原生支持**：
  - **Git**：原生解析 `.gitignore` 与全局 `core.excludesfile`（缓存路径，避免重复拉起 `git` 子进程）
  - **Mercurial**：原生解析 `.hgignore`（同时支持 `glob` 与 `regexp` 语法）
  - **Subversion**：支持 `svn:ignore` 并配备专属缓存层
  - 其余 VCS 自动回退至 `ChangeListManager` 通用忽略检测
- **隐藏未追踪文件**：支持一键折叠尚未纳入版本控制的新增文件。
- **嵌套目录折叠**：可选开启「在所有目录中折叠」，不仅限于项目根目录。
- **零闪动刷新**：仅在折叠文件集合真正变化时才刷新项目树，彻底解决编辑保存文件时项目视图反复收起/展开闪动的问题。
- **大仓库性能优化**：迭代遍历目录（杜绝深层目录栈溢出）、缓存模块根扫描、短路 VCS 查询，显著降低大项目与多模块工程的 CPU 开销。
- **实时预览与中英双语设置页**：配置规则时在设置页即时预览折叠效果，规则变更热生效。

---

## 界面截图

| 根目录折叠 | 在所有目录中折叠 |
| :---: | :---: |
| <img src=".github/images/zh/project-view.png" width="380" alt="根目录匹配文件与 VCS 忽略目录折叠进同一分组"> | <img src=".github/images/zh/fold-in-all-directories.png" width="380" alt="嵌套目录中的匹配文件按原路径折叠"> |
| 根目录下匹配规则的文件与被 VCS 忽略的目录统一折叠进一个分组。 | 子目录中的匹配文件同样折叠，并保留原有目录层级。 |

**设置页与实时预览**：*设置 → 工具 → 可折叠项目视图*

<img src=".github/images/zh/settings.png" width="820" alt="带项目视图实时预览的设置页">

---

## 安装方式

### 方式一：从 JetBrains 插件市场安装（推荐）

- **IDE 内安装**：打开 **Settings / Preferences → Plugins → Marketplace**，搜索 **`Foldable Project View Fix`** 并点击 **Install**；
- **网页直达**：访问 [**JetBrains Marketplace — Foldable Project View Fix**](https://plugins.jetbrains.com/plugin/29930-foldable-project-view-fix)。

### 方式二：从 GitHub Releases 手动安装

1. 前往 [**GitHub Releases**](https://github.com/nslogname/intellij-foldable-project-view/releases/latest) 下载最新的 `Foldable Project View Fix-*.zip`。
2. 在 IntelliJ 系列 IDE 中打开 **Settings / Preferences → Plugins → ⚙️ → Install Plugin from Disk...**。
3. 选择下载的 `.zip` 安装包并重启 IDE。

### 方式三：源码构建

需提前安装 **JDK 21**。

```bash
git clone https://github.com/nslogname/intellij-foldable-project-view.git
cd intellij-foldable-project-view

# 构建插件安装包（产物位于 build/distributions/）
./gradlew buildPlugin
```

---

## 开发与代码规范

本项目采用 **ktlint** 统一 Kotlin 代码风格，并在 GitHub Actions 中自动执行规范检查与单元测试：

```bash
# 代码规范检查
./gradlew ktlintCheck

# 自动格式化代码
./gradlew ktlintFormat

# 运行单元测试
./gradlew test

# 启动沙盒 IDE 调试插件
./gradlew runIde
```

更多协作细节请参考 [CONTRIBUTING.md](CONTRIBUTING.md)。

---

## 致谢与声明

本项目借鉴并衍生自 [**Jakub Chrzanowski (`hsz`)**](https://github.com/hsz) 创作的优秀开源插件 [**intellij-foldable-projectview**](https://github.com/hsz/intellij-foldable-projectview)。

谨向原项目作者 Jakub Chrzanowski 及所有社区贡献者致以诚挚谢意！本修复增强版在原项目的设计理念与架构基础上，持续适配新版 IntelliJ 平台（`2024.3`–`2026.3`），重构并扩展了多 VCS 忽略引擎（Git / Mercurial / SVN）、修复了 glob 边界问题，并消除了编辑文件时的视图闪烁。

同时感谢 [IntelliJ Platform Gradle Plugin](https://github.com/JetBrains/intellij-platform-gradle-plugin) 提供的构建工具链。

感谢 [**LINUX DO**](https://linux.do) 社区佬友们的反馈、建议与支持。

---

## 开源协议

基于 [MIT License](LICENSE) 开源，保留对原项目作者 Jakub Chrzanowski 的版权声明。
