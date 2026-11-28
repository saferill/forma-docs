<div align="center">

<h1>
  <img src="docs/forma-docs-icon.svg" width="52" height="52" align="absmiddle" alt="Forma Docs Icon"/>
  <span>&nbsp;Forma Docs</span>
</h1>

**A modern, offline-first, open-source Android document reader & editor.**

[![Android CI](https://img.shields.io/github/actions/workflow/status/saferill/forma-docs/build.yml?style=for-the-badge&label=Build)](https://github.com/saferill/forma-docs/actions/workflows/build.yml)
[![Latest Release](https://img.shields.io/github/v/release/saferill/forma-docs?style=for-the-badge&color=354B9C)](https://github.com/saferill/forma-docs/releases/latest)
[![License: MPL-2.0](https://img.shields.io/badge/License-MPL--2.0-2E6A60?style=for-the-badge)](LICENSE)
[![Android](https://img.shields.io/badge/Android-8.0%2B%20(API%2026)-3DDC84?style=for-the-badge&logo=android&logoColor=white)](https://github.com/saferill/forma-docs/releases)
[![FOSS](https://img.shields.io/badge/100%25%20FOSS-No%20Ads%20%7C%20No%20Trackers-545E78?style=for-the-badge)](https://github.com/saferill/forma-docs)

[Download APK](https://github.com/saferill/forma-docs/releases/latest) · [Report a Bug](https://github.com/saferill/forma-docs/issues/new) · [Request a Feature](https://github.com/saferill/forma-docs/issues/new)

</div>

---

## Overview

**Forma Docs** is a lightweight, privacy-respecting document reader and quick editor for Android. It opens office documents, spreadsheets, presentations, PDFs, Apple iWork files, plain text, images, and archives — **100% offline** with zero ads, zero telemetry, and no proprietary Google Play SDKs.

---

## Supported Formats

| Category | Formats | Read | Edit & Save | Notes |
|---|---|:---:|:---:|---|
| **Microsoft Office (Modern)** | `.docx`, `.xlsx`, `.pptx` (+ `.docm`, `.xlsm`, `.pptm`, `.dotx`, `.xltx`, `.ppsx`) | ✅ | ✅ | Text, formatting, spreadsheet cells/rows/columns, password decryption |
| **OpenDocument** | `.odt`, `.ods`, `.odp`, `.odg` (+ flat XML `.fodt`, `.fods`, `.fodp`, `.fodg`) | ✅ | ✅ | Full OpenDocument support with password decryption |
| **PDF** | `.pdf` | ✅ | ✏️ Markup | Fast native viewer for large PDFs (≥ 10 MB) + highlight, underline, strike-out, squiggly, freehand draw |
| **Plain Text & Data** | `.txt`, `.csv` | ✅ | ✅ | UTF-8 text and CSV cell editing |
| **Microsoft Office (Legacy)** | `.doc`, `.xls`, `.ppt` | ✅ | — | Direct formatting and embedded images |
| **Apple iWork** | `.pages`, `.numbers`, `.key` | ✅ | — | Text, tables, and password-protected files |
| **Markup & Code** | `.rtf`, `.md`, `.markdown`, `.json`, `.xml` | ✅ | — | Clean readable rendering |
| **Images & Archives** | `.png`, `.jpg`, `.webp`, `.gif`, `.svg`, `.heif`, `.avif`, `.zip` | ✅ | — | Image viewer and archive content listing |

---

## Key Features

### Document Creation & Offline Editing
- **Create New Documents Offline:** Built-in lightweight templates for **Document (`.docx`)**, **Spreadsheet (`.xlsx`)**, **Presentation (`.pptx`)**, and **Plain Text (`.txt`)**.
- **Rich Formatting:** Bold, italic, underline, strikethrough, text color, highlight, font size (`pt`), and paragraph alignment (left, center, right, justify).
- **Spreadsheet Editing:** Edit cell contents, cell fill colors, formatting, and insert or delete rows and columns.
- **PDF Markup:** Highlight, underline, strike-out, squiggly underline, and freehand drawing with color picker.
- **Safe Editing:** Undo/redo stack, Save & Save As via Android Storage Access Framework (SAF), and unsaved-changes confirmation.

### Fast Loading for Large Files (50 MB+)
- **Automatic Fast Read Mode:** Large Office documents (≥ 10 MB) open with `lazyLayout` and `lazyLoading` enabled first so pages/slides render near the viewport quickly, and seamlessly switch to full edit mode when **Edit** is tapped.
- **Native Fast PDF Viewer:** Large PDFs (≥ 10 MB) open using Android's built-in `PdfRenderer` with on-demand page rendering, 24 MB LRU page caching, and a floating page indicator — with one-tap switching to **Mark up PDF** mode.
- **256 KB I/O Copy Buffer:** Accelerated caching for large files from device storage.

### Modern Material 3 Experience
- **Deep Indigo Theme:** Calibrated Material 3 Light & Dark palettes with custom adaptive vector app icon and native Android **System SplashScreen API**.
- **Smart Home Screen:** Instant search bar, category filter chips (`All`, `Docs`, `Sheets`, `Slides`, `PDF`, `Other`), **Pinned / Favorite** documents section, swipe-to-remove with undo, and quick **New** / **Open file** actions.
- **Reading Tools:** Find on page, Text-to-Speech (TTS), Fullscreen mode, Print, Share, Open with, Fit to screen, Page borders, and independent Darkening controls for documents, PDFs, and images.

### Privacy & FOSS First
- **100% Offline:** Documents are never uploaded to any external server.
- **Zero Proprietary SDKs:** No Google Play Services, no AdMob, no Play Billing, no analytics trackers.

---

## Download & Installation

1. **GitHub Releases:** Download the latest `FormaDocs-v*-foss-release.apk` from the [Releases page](https://github.com/saferill/forma-docs/releases/latest).
2. **Obtainium:** Track GitHub releases automatically using [Obtainium](https://obtainium.imranr.dev/) by adding `https://github.com/saferill/forma-docs`.

### APK Signing Verification

Official GitHub release APKs are signed with:
- **Owner:** `CN=saferill, O=Forma Docs, C=ID`
- **SHA-256:** `F3:15:DA:1F:80:97:3F:EE:DB:2C:48:FF:AB:2B:51:42:C3:D1:B8:00:EA:77:6D:9E:4E:2B:A2:E6:DD:C4:1F:BC`

---

## Building from Source

### Requirements
- **JDK 17+** (tested with JDK 21)
- **Android SDK** (compileSdk 37, minSdk 26)
- No NDK, CMake, or Python required — the native document engine (`app.opendocument:odr-core-android`) is fetched automatically from Maven Central.

### Commands

```bash
# Build debug APK
./gradlew assembleDebug

# Run JVM unit tests
./gradlew testDebugUnitTest

# Build release APK
./gradlew assembleRelease -Pforma.version=v1.0.0
```

### Optional Release Signing

Release builds are unsigned unless signing credentials are provided via `~/.gradle/gradle.properties` or environment variables:

| Gradle Property | Environment Variable | Description |
|---|---|---|
| `forma.keystore` | `FORMA_KEYSTORE` | Path to `.jks` / `.keystore` file |
| `forma.keystorePassword` | `FORMA_KEYSTORE_PASSWORD` | Keystore password |
| `forma.keyAlias` | `FORMA_KEY_ALIAS` | Key alias (defaults to `formadocs`) |
| `forma.keyPassword` | `FORMA_KEY_PASSWORD` | Key password (defaults to keystore password) |

---

## Tech Stack

- **Language & UI:** Kotlin, AndroidX, Material Components 3, AndroidX Core SplashScreen
- **Document Engine:** [`OpenDocument.core`](https://github.com/opendocument-app/OpenDocument.core) (`app.opendocument:odr-core-android`)
- **Large PDF Renderer:** Android native `android.graphics.pdf.PdfRenderer`

---

## License & Acknowledgments

Forma Docs is licensed under the **Mozilla Public License 2.0 (MPL-2.0)**. See [LICENSE](LICENSE) for full details.

- Powered by [OpenDocument.core](https://github.com/opendocument-app/OpenDocument.core) (MPL-2.0) and derived from [OpenDocument.droid](https://github.com/opendocument-app/OpenDocument.droid) (MPL-2.0).
- Print adapter utilities in `com/commonsware/android/print` are licensed under **Apache-2.0**.
