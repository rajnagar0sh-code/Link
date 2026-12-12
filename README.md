# PageOrbit

**PageOrbit** (*PDF & Document Studio*) is an independent, local-first Android PDF reader, organizer, file converter, and on-device OCR utility built with Kotlin, Jetpack Compose, Material 3, Room, DataStore, PDFBox-Android, Android `PdfRenderer`, and Tesseract4Android.

- **Current Release:** Phase 4 (`0.4.0-dev`, `versionCode = 15`)
- **Application ID:** `com.aistudio.foliodesk.vkmqrx` (preserved for upgrade continuity)
- **Target / Min SDK:** `targetSdk = 36`, `minSdk = 24`
- **Play Store Preparation Docs:** [`docs/PLAY_STORE_LISTING_AND_DATA_SAFETY.md`](docs/PLAY_STORE_LISTING_AND_DATA_SAFETY.md), [`docs/PHASE_4_RELEASE_READINESS.md`](docs/PHASE_4_RELEASE_READINESS.md), [`docs/privacy-policy.html`](docs/privacy-policy.html)

---

## Key Features

### Privacy, First-Launch Introduction & Rebuilt Settings (Phase 4)
- **Unified `PageOrbit` Branding:** Centralized product identity in `BrandIdentity`, `strings.xml`, `metadata.json`, and `settings.gradle.kts` (trademark clearance pending external verification).
- **First-Launch Privacy Summary:** Transparently explains local processing, on-demand HTTPS `tessdata_fast` OCR pack downloads, app storage, and Android Backup exclusions before entering the workspace; persists acknowledged policy version and timestamp in DataStore; queues incoming external PDF `VIEW` intents safely until acknowledged.
- **Offline Privacy & Legal Centre:** Full offline-readable Privacy Policy, Data Handling Summary, Terms of Use, Open-Source Licences (including SIL OFL 1.1 bundled font attributions), Contact & Support, and About screens — plus standalone mobile-first [`docs/privacy-policy.html`](docs/privacy-policy.html).
- **Hardened Android Backup Rules:** `backup_rules.xml` and `data_extraction_rules.xml` exclude the Room database, processed outputs, temporary cache, and OCR models from cloud backup and device transfer while permitting only lightweight DataStore preferences.
- **Rebuilt Material 3 Settings & OCR Model Manager:** Grouped Appearance, PDF Reader defaults (default page layout & Fit Page/Fit Width), dedicated OCR & Language Models management (install/integrity status, explicit download confirmation, cancel, active-job-safe removal), live Storage & Data breakdown with confirmed cleanups that never delete originals, Privacy & Legal, About, and confirmed Reset Settings.

### All 16 Available Document Tools (53 Registered Total; 37 Planned)
1. **Inspect & Read PDF** — 4 layouts (`Continuous Vertical`, `Single Page`, `Continuous Horizontal`, `Two-Page Spread`), layout-aware Fit Width & Fit Page, focal pinch-zoom, interactive page scrubber, text search, and pixel-accurate text selection.
2. **Merge PDF**, **Split PDF**, **Remove Pages**, **Extract Pages**, **Organize PDF**, **Rotate PDF**, **Compress PDF** — non-destructive local PDF processing verified with `PdfBoxOutputVerifier`.
3. **OCR PDF** — on-device Tesseract printed-text OCR with automatic script/language detection (`osd` + bundled offline ML Kit Language ID), manual language selection, colour-aware preprocessing, and safe sideways-raster refusal.
4. **JPG to PDF**, **PNG to PDF**, **PDF to JPG**, **PDF to PNG**, **PDF to TXT**, **TXT to PDF**, **HTML to PDF** — offline file conversion with bundled Unicode fonts (Latin, Greek, Cyrillic, Bengali, Devanagari) and strict offline HTML security sanitization.

*(All 37 remaining roadmap tools remain honestly marked `PLANNED` / "Coming Soon". Offline handwriting OCR and automatic multi-step workflow execution are not yet available.)*

---

## Architecture

```text
app/src/main/java/com/example/foliodesk/
├── core/shared/          # KMP-ready pure Kotlin domain models, ToolRegistry,
│   ├── domain/           #   viewer math, document models
│   ├── legal/            #   Audited Privacy Policy, Data Handling Summary, Terms, Licences
│   ├── ocr/              #   Multilingual OCR catalog, auto-detect pipeline, contracts
│   ├── processing/       #   ProcessingContracts, ProcessingModels, ConversionSpecs, PdfOperationSpecs
│   └── repository/       #   Repository interfaces
├── data/                 # Room database & DataStore preferences implementations
├── platform/android/     # Android PdfRenderer + PDFBox engines, PositionedPdfTextExtractor,
│   ├── conversion/       #   ImageToPdf, PdfToImage, PdfToTxt, TxtToPdf, HtmlToPdf, Sanitizer, Fonts
│   ├── pdf/              #   PdfTileCache & PdfPagePreviewCache, PDF processors
│   ├── processing/       #   PdfBoxLocalProcessingProvider, PdfFileIo, PdfBoxOutputVerifier
│   └── ocr/              #   TesseractAndroidOcrEngine & AndroidOcrModelManager
├── di/                   # Constructor-injected WorkspaceContainer
└── presentation/         # Jetpack Compose screens (Home, Library, Workflows, Settings,
                          #   OcrModelSettings, PrivacyLegal, FirstLaunchPrivacy, Viewer, Operations)
```

---

## Building, Testing & Release Versioning

> **Note:** Use `gradle` directly in this build environment (do not invoke `./gradlew`). Do not modify `signingConfigs` or `debug.keystore`.

### Run All Unit & Robolectric Tests
```bash
gradle :app:testDebugUnitTest --no-daemon --no-configuration-cache
```

### Run Android Lint
```bash
gradle :app:lintDebug --no-daemon --no-configuration-cache
```

### Build Development Debug APK (default: `0.4.0-dev`, `versionCode = 15`)
```bash
gradle :app:assembleDebug --no-daemon --no-configuration-cache
```
The debug APK is generated at `app/build/outputs/apk/debug/app-debug.apk`.

### Controlled Play Store Production Release AAB
Development builds never ship `versionName = "1.0"`. For a Play Console production release, supply the verified monotonic `versionCode` (>= 15), upload keystore environment variables, and external publisher metadata:
```bash
gradle :app:bundleRelease \
  -PfoliodeskReleaseMode=production \
  -PfoliodeskReleaseVersionCode=<PLAY_VERIFIED_CODE_GE_15> \
  -PpageorbitDeveloperDisplayName="<DEVELOPER_DISPLAY_NAME>" \
  -PpageorbitPrivacyContactEmail="<PRIVACY_EMAIL>" \
  -PpageorbitSupportEmail="<SUPPORT_EMAIL>" \
  -PpageorbitPublicPrivacyPolicyUrl="https://<PUBLIC_HTTPS_POLICY_URL>"
```
