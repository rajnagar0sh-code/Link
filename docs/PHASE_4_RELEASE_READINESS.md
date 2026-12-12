# PageOrbit — Phase 4 Release Readiness & Verification Matrix

- **Version:** `0.4.0-dev` (`versionCode = 15`, `RELEASE_PHASE = "Phase 4"`)
- **Application ID:** `com.aistudio.foliodesk.vkmqrx` (`namespace = "com.example"`)
- **SDK Targets:** `minSdk = 24`, `targetSdk = 36`, `compileSdk = 36`
- **Tool Registry:** `53` total registered tools — `16 AVAILABLE`, `37 PLANNED`

---

## 1. All 16 `AVAILABLE` Tools Verification Matrix

Every `AVAILABLE` tool was audited in source code and exercised via automated JVM/Robolectric tests (`Phase4ReleaseReadinessTest` plus Phase 2–3.3.1 test suites). Physical Android device / hardware execution has **NOT** been run in this cloud container.

| # | Tool ID | Tool Name | Input Validation | Non-Destructive Originals | Output Generation & Verification | Cancellation / Cleanup | Automated Test Status | Physical Device Status |
|---|---|---|---|---|---|---|---|---|
| 1 | `pdf_viewer` | Inspect & Read PDF | Rejects non-PDF / missing / corrupt URIs | Read-only via SAF / `PdfRenderer` / PDFBox | Renders pages, text search, copy, Save Copy, Share, Print | Cancels stale renders & clears temp cache | **PASS** (JVM + Robolectric) | **NOT RUN** |
| 2 | `merge_pdf` | Merge PDF | Requires >= 2 valid PDFs | Originals untouched | Verified merged page count & PDFBox structure | Cleans temp workspace | **PASS** (JVM + Robolectric) | **NOT RUN** |
| 3 | `split_pdf` | Split PDF | Validates page range syntax & bounds | Originals untouched | Multi-output PDFs verified with `PdfBoxOutputVerifier` | Cleans temp workspace | **PASS** (JVM + Robolectric) | **NOT RUN** |
| 4 | `remove_pages` | Remove Pages | Blocks removing all pages / out-of-range | Originals untouched | Remaining pages verified | Cleans temp workspace | **PASS** (JVM + Robolectric) | **NOT RUN** |
| 5 | `extract_pages` | Extract Pages | Validates page list/range | Originals untouched | Extracted subset PDF verified | Cleans temp workspace | **PASS** (JVM + Robolectric) | **NOT RUN** |
| 6 | `organize_pdf` | Organize PDF | Validates reordered indices & rotations | Originals untouched | Reordered/rotated PDF verified | Cleans temp workspace | **PASS** (JVM + Robolectric) | **NOT RUN** |
| 7 | `rotate_pdf` | Rotate PDF | Validates 90/180/270 angles & page selection | Originals untouched | Rotated `/Rotate` metadata verified | Cleans temp workspace | **PASS** (JVM + Robolectric) | **NOT RUN** |
| 8 | `compress_pdf` | Compress PDF | Validates PDF input & preset | Originals untouched | Compressed PDF readable & page count preserved | Cleans temp workspace | **PASS** (JVM + Robolectric) | **NOT RUN** |
| 9 | `ocr_pdf` | OCR PDF | Validates PDF, model availability, safe sideways-raster refusal | Originals untouched | Searchable text-layer embedding verified; native Tesseract JNI skipped on host JVM | Supports job cancellation & in-use model lock | **PASS** (pipeline/embedding JVM+Robolectric); **SKIPPED** (native Tesseract JNI) | **NOT RUN** |
| 10 | `jpg_to_pdf` | JPG to PDF | Validates image inputs & layout options | Originals untouched | Verified PDF pages & image embeds | Cleans temp workspace | **PASS** (JVM + Robolectric) | **NOT RUN** |
| 11 | `png_to_pdf` | PNG to PDF | Validates PNG/alpha inputs | Originals untouched | Verified PDF pages & alpha compositing | Cleans temp workspace | **PASS** (JVM + Robolectric) | **NOT RUN** |
| 12 | `pdf_to_jpg` | PDF to JPG | Validates PDF, DPI clamping & page filter | Originals untouched | Verified JPEG header/dimensions & optional ZIP | Cleans temp workspace | **PASS** (JVM + Robolectric) | **NOT RUN** |
| 13 | `pdf_to_png` | PDF to PNG | Validates PDF, DPI clamping & page filter | Originals untouched | Verified PNG header/dimensions & optional ZIP | Cleans temp workspace | **PASS** (JVM + Robolectric) | **NOT RUN** |
| 14 | `pdf_to_txt` | PDF to TXT | Validates PDF & mixed-content extraction | Originals untouched | Verified UTF-8 `.txt` output | Cleans temp workspace | **PASS** (JVM + Robolectric) | **NOT RUN** |
| 15 | `txt_to_pdf` | TXT to PDF | Validates UTF-8/fallback & Unicode coverage | Originals untouched | Verified PDF + round-trip normalized Unicode | Cleans temp workspace | **PASS** (JVM + Robolectric) | **NOT RUN** |
| 16 | `html_to_pdf` | HTML to PDF | Sanitizes scripts/iframes/remote URLs/traversal | Originals untouched | Verified offline sanitized PDF + Unicode text | Cleans temp workspace | **PASS** (JVM + Robolectric) | **NOT RUN** |

**Planned Tools Audit:** All `37` remaining tools in `Phase1ToolCatalog` remain strictly `ToolAvailability.PLANNED` (not runnable, clearly labeled "Coming Soon").

---

## 2. PDF Viewer 4-Layout Verification Matrix

| Layout Mode | Fit Page (1.0x) | Fit Width (Layout-Aware, No 1.35x Fallback) | Zoom & Pan | Page Tracking & Scrubber | Text Selection & Coordinate Mapping | Automated Status | Physical Device Status |
|---|---|---|---|---|---|---|---|
| `CONTINUOUS_VERTICAL` | Verified | Verified (`PdfViewportCalculator`) | Verified (`PdfFocalZoomMath`) | Verified (`PdfPageScrubberMath`) | Verified (`PdfPageCoordinateMapper`) | **PASS** | **NOT RUN** |
| `SINGLE_PAGE` | Verified | Verified | Verified | Page controls verified | Verified | **PASS** | **NOT RUN** |
| `CONTINUOUS_HORIZONTAL` | Verified | Verified | Verified | Horizontal scrubber verified | Verified | **PASS** | **NOT RUN** |
| `TWO_PAGE_SPREAD` | Verified | Verified (true spread width) | Verified | Spread tracking & scrubber verified | Verified | **PASS** | **NOT RUN** |

---

## 3. Manual Physical-Device Smoke-Test Checklist (REQUIRED Before Closed Testing / Release)

Execute on at least one physical Android phone (API 24–35/36) and one tablet/foldable before declaring Play Store GO:

- [ ] **Fresh Install & First-Launch Privacy:** Install release-signed APK/AAB on clean device -> verify `FirstLaunchPrivacyScreen` appears, "Read Full Privacy Policy" opens offline policy, tapping "Continue" enters workspace, relaunch does NOT re-show intro.
- [ ] **Incoming External PDF Intent on Cold Start:** Clear app data -> open a `.pdf` from Files/Gmail with PageOrbit -> verify privacy intro shows queued-document banner -> tap "Continue" -> verify the PDF opens immediately in viewer.
- [ ] **All 16 Tools End-to-End:** Run each of the 16 tools on real documents (multi-page PDF, images, UTF-8/Bengali/Devanagari TXT, local HTML), verify outputs open cleanly, Save As / Share / Print work, and original files remain untouched.
- [ ] **Native Android Tesseract OCR on Hardware:** Download `osd` + `eng` (and a non-Latin script such as `ben` or `hin`) from Settings → OCR & Language Models with explicit confirmation dialog -> run Auto-Detect and Manual OCR on printed/mixed-content/rotated PDFs -> verify selectable text accuracy and highlights in viewer -> test cancelling a download and removing an idle model (and verify removal is blocked during an active OCR job).
- [ ] **PDF Viewer 4 Layouts & Scrubber:** Open a 20+ page PDF -> verify crisp 100% previews, accurate Fit Page vs Fit Width (no 1.35x jump), smooth pinch-zoom, smooth interactive scrubber drag + thumbnail preview, and pixel-accurate text selection highlights across 0°/90°/180°/270° rotated pages.
- [ ] **Settings Persistence & Storage Controls:** Change Theme, Compact density, Tool layout, Default PDF page layout, and Default PDF fit mode -> force-stop and relaunch -> confirm all persist and newly opened PDFs use the saved default fit mode. Test Clean temporary cache, Clear jobs, Clear activity, Clear Library references (confirm originals remain on device), and Reset Settings (confirm documents, OCR packs, and workflows are preserved).
- [ ] **Public Privacy Policy Webpage:** Open live HTTPS `privacy-policy.html` on mobile Chrome in incognito mode (no login) and from Settings → Privacy Policy → Open Public Policy Webpage.
- [ ] **Play Bundle Integrity:** Build signed release AAB (`bundleRelease`), verify `applicationId = com.aistudio.foliodesk.vkmqrx`, monotonic `versionCode >= 15`, Play App Signing enrollment, and install via Play Internal Testing track.
