# Forma Docs

A modern, offline-first, open-source Android document reader and editor supporting Office documents, OpenDocument files, PDFs, plain text, and more — with zero ads, zero trackers, and no proprietary Google Play SDKs.

## Features

- **Wide format support:**
  - **Read, Edit & Save:** `.docx`, `.xlsx`, `.pptx`, `.odt`, `.ods`, `.odp`, `.odg` (including flat XML `.fodt`/`.fods`/`.fodp`/`.fodg`), `.txt`, `.csv`
  - **Read & Annotate:** `.pdf` (highlight, underline, strike-out, squiggly, freehand draw)
  - **Read-only:** `.doc`, `.xls`, `.ppt`, Apple iWork (`.pages`, `.numbers`, `.key`), `.rtf`, `.md`, `.json`, `.xml`, `.zip`, images, and more
  - **Encrypted files:** Opens password-protected Office, OpenDocument, iWork, and PDF documents
- **Create new documents offline:** Built-in lightweight templates for `.docx`, `.xlsx`, `.pptx`, and `.txt`
- **Fast loading for large files:**
  - Automatic Fast Read Mode (lazy layout & lazy loading) for large Office files (≥ 10 MB), switching seamlessly to full edit mode when Edit is tapped
  - Native Android `PdfRenderer` viewer for instant viewing of large PDFs (≥ 10 MB), with one-tap switch to annotation mode
- **Modern Material 3 UI:** Light & Dark themes, Android System SplashScreen API, search bar, category filters (`All`, `Docs`, `Sheets`, `Slides`, `PDF`, `Other`), and pinned/favorite documents
- **Reading tools:** Find on page, Text-to-Speech (TTS), Fullscreen mode, Print, Share, and per-type Darkening controls

## Building from Source

Requires JDK 17+ and the Android SDK (no NDK or native toolchain needed; the document engine is pulled from Maven Central as `app.opendocument:odr-core-android`).

```sh
./gradlew assembleDebug
./gradlew testDebugUnitTest
```

For a release build:

```sh
./gradlew assembleRelease -Pforma.version=v1.0.0
```

## Open Source & License

Forma Docs is licensed under the **Mozilla Public License 2.0 (MPL-2.0)**. See [LICENSE](LICENSE).

- Document parsing, rendering, and editing are powered by [OpenDocument.core](https://github.com/opendocument-app/OpenDocument.core) (MPL-2.0) and derived from [OpenDocument.droid](https://github.com/opendocument-app/OpenDocument.droid) (MPL-2.0).
- Print adapter utilities under `com/commonsware/android/print` are licensed under Apache-2.0.
