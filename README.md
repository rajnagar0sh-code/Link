# FolioDesk

FolioDesk is an independent, offline-first Android PDF & document workspace built with Kotlin, Jetpack Compose, Material 3, Room, DataStore, PDFBox-Android, Android `PdfRenderer`, and Tesseract4Android.

- **Current Release:** Phase 3.2.2.1 (`0.3.2.2.1-dev`, `versionCode = 12`)
- **Application ID:** `com.aistudio.foliodesk.vkmqrx`
- **Next Planned Major Phase:** Phase 4 — Document Editing & Security (not yet started)

---

## Key Features

### Essential Offline File Conversion Engine (Phase 3)
- **7 Newly Available Offline Conversion Tools** wired into the shared `DefaultProcessingEngine`, `LocalProcessingProvider`, `PdfFileIo`, and format-aware `PdfBoxOutputVerifier`:
  1. **JPG to PDF** — Multi-image selection (including duplicates & reordering), EXIF + manual rotation, A4/Letter/Original/Fit-to-Image, Auto/Portrait/Landscape, margins, Fit-Inside/Fill-Crop/Preserve-Aspect, quality presets, bounded sequential decoding.
  2. **PNG to PDF** — Lossless & alpha-aware PNG/mixed-image conversion sharing the unified Image-to-PDF engine.
  3. **PDF to JPG** — Direct source PDF rendering (native `PdfRenderer` + PDFBox fallback) with 96/150/200/300/custom DPI, safe memory clamping, white background compositing, quality presets, page selection modes, zero-padded output names, and optional verified ZIP export.
  4. **PDF to PNG** — Lossless direct-source PDF-to-PNG rasterization with identical DPI, page selection, preview, and verified ZIP export.
  5. **PDF to TXT** — Extracts Unicode text from digital, searchable OCR, and mixed-content PDFs (reusing `PdfPageRegionAnalyzer` + `OcrMixedContentMerger` to merge embedded text with image/visual-ink OCR without duplication, while ignoring decorative-only images) with automatic scanned-page OCR fallback and explicit missing-model consent.
  6. **TXT to PDF** — Accepts local `.txt` files or pasted text, decodes UTF-8 (with BOM/ISO-8859-1 fallback warning), verifies complete Unicode character coverage before generation (never silently drops unsupported characters or swallows text-writing errors), shapes complex scripts (Bengali, Devanagari, combining marks) via Android HarfBuzz/Minikin paired with an exact invisible Unicode text layer, and verifies full normalized Unicode content preservation on the saved PDF.
  7. **HTML to PDF** — Offline security-sanitized HTML-to-PDF conversion stripping scripts, iframes, event handlers, remote URLs, and path-traversal links while applying the same Unicode coverage validation, complex-script shaping, and full normalized content verification across headings, CSS styling, lists, tables, base64 & safe local images, and CSS page breaks.

### Supported Script Coverage & Font Licensing (Phase 3.1)
- **Guaranteed Bundled Offline Scripts:** Latin, Greek, Cyrillic (`Noto Sans` Regular & Bold v2.015), Bengali (`Noto Sans Bengali` v3.011), and Devanagari (`Noto Sans Devanagari` v2.007).
- **Optional Device-Fallback Scripts:** Arabic, Tamil, Telugu, Kannada, Malayalam, Gujarati, Gurmukhi, Thai, and CJK (checked strictly at runtime across `.ttf` and `.ttc` `TrueTypeCollection` system fonts, with an explicit warning whenever device-dependent fallback fonts are used).
- **Unsupported Scripts:** Reported upfront with an actionable error identifying the unsupported script(s) and code points instead of silently dropping text or emitting replacement glyphs.
- **Third-Party Font Licences & Attribution:** See [`THIRD_PARTY_LICENSES/FONTS_ATTRIBUTION.md`](THIRD_PARTY_LICENSES/FONTS_ATTRIBUTION.md) and [`THIRD_PARTY_LICENSES/SIL-OFL-1.1.txt`](THIRD_PARTY_LICENSES/SIL-OFL-1.1.txt).

### PDF Reader & Viewer (Phase 3.2.2.1 Crisp 100% Viewing & Live Page Tracking + Phase 3.2 Focal-Anchored Zoom)
- **Crisp 100% Visible-First Rendering & Live Scroll Page Indicator:** Layout-aware preview sizing and pixel-density-driven visible tiling (`PdfViewportCalculator`) keep long 20–50+ page PDFs and tall webpage scans razor sharp at 100% zoom without requiring manual zoom-in, paired with a smooth auto-hiding floating Material 3 `"Page X / Y"` scroll indicator across Continuous Vertical, Continuous Horizontal, Two-Page Spread, and bottom-slider scrubbing.
- **Mathematically Exact Focal-Point Pinch Zoom Across All 4 Layouts:** Unified pure-Kotlin coordinate engine (`PdfFocalZoomMath`) preserving the exact document/page point under the two-finger pinch midpoint in Single Page, Continuous Vertical, Two-Page Spread (per-page & gutter aware), and Continuous Horizontal layouts, synchronously driving LazyList primary scroll offsets in lockstep with scale and applying boundary clamping only after focal offset resolution.
- **Owner-Guarded Preview Worker & Guaranteed Visible Page Rendering:** Single per-document coalescing render queue with atomic lock-synchronized worker lifecycle (`isPreviewWorkerRunning` + unique monotonic `activeWorkerGeneration` + `activeWorkerSessionId`), six-state preview cache protection, high-resolution vector tiling (`0.5x` – `8.0x`), isolated view-mode menus, geometry-accurate text selection with 4-edge auto-scroll, and compact in-reader search.

### Document Tools & Full-Page Mixed-Content OCR (Phase 3.2.2.1)
- **Source-Aware OCR Resolution, Strip Tiling & Canonical Rotated-PDF Transforms:** Eliminates full-page downscaling on tall image-only PDFs by preserving native scan resolution and slicing tall/large pages into bounded overlapping strips with text-aware deduplication for both Automatic Script Detection (OSD) and Manual OCR. Fixes Tesseract PSM pass lifecycle (`clear()` + PSM + `setImage` per pass), separates `/Rotate` metadata from sideways raster orientation (`PdfCanonicalPageGeometry` + `SearchablePdfTextLayerWriter`) so 0°/90°/180°/270° rotated PDFs and sideways scans embed invisible text cleanly without visual glitches or double rotation, and preserves Phase 3.2.2 colour-aware preprocessing for blue, purple, small, and light-on-dark printed text.
- **Pluggable Handwriting Recognition Abstraction:** Replaceable `HandwritingOcrProvider` contract with honest offline capability reporting (`UnavailableHandwritingOcrProvider` default in Phase 3.2.2.1; Tesseract is never misrepresented as a handwriting recognizer).
- **Central `ToolRegistry`:** 53 registered tool definitions — **16 `AVAILABLE`** tools and **37 `PLANNED`** tools (Office conversions, PDF/A, Scan to PDF, Edit, Security, AI, and Automation remain strictly `PLANNED`).
- **Available Capabilities (16):** Inspect & Read PDF, Merge PDF, Split PDF, Remove Pages, Extract Pages, Organize PDF, Rotate PDF, Compress PDF, OCR PDF, JPG to PDF, PNG to PDF, PDF to JPG, PDF to PNG, PDF to TXT, TXT to PDF, and HTML to PDF.

### Workspace & Library
- **Unified Library:** Consolidates recently opened, imported, favorite, and tool-processed/converted outputs (PDF, JPG, PNG, TXT, HTML, ZIP) with filtering, sorting, Save As, Share, and Open With support.
- **Adaptive Material 3 UI:** Edge-to-edge layout supporting compact phones, foldables, and tablets via `NavigationBar` / `NavigationRail`.

---

## Architecture

```text
app/src/main/java/com/example/foliodesk/
├── core/shared/          # KMP-ready pure Kotlin domain models, ToolRegistry,
│   ├── domain/           #   viewer math, document models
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
└── presentation/         # Jetpack Compose screens, conversion panels/results, ViewModels, BrandIdentity
```

---

## Building, Testing & Release Versioning

> **Note:** Use `gradle` directly in this build environment (do not invoke `./gradlew`). Do not modify `signingConfigs` or `debug.keystore`.

### Run All Unit & Robolectric Tests
```bash
gradle :app:testDebugUnitTest
```

### Build Development Debug APK (default: `0.3.2.2.1-dev`, `versionCode = 12`)
```bash
gradle assembleDebug
```
The debug APK is generated at `app/build/outputs/apk/debug/app-debug.apk`.

### Controlled Play Store Production Release Versioning
Development builds never ship `versionName = "1.0"`. For a Play Console production release, pass the verified monotonic `versionCode` explicitly:
```bash
gradle bundleRelease -PfoliodeskReleaseMode=production -PfoliodeskReleaseVersionCode=<PLAY_VERIFIED_CODE>
```
This resolves `versionName = "1.0"` (or `-PfoliodeskReleaseVersionName=...`) and fails fast if `foliodeskReleaseVersionCode` is omitted.
