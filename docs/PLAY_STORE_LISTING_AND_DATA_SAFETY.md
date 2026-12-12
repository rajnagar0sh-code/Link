# PageOrbit — Google Play Store Listing, Data Safety & Early Access Preparation

> **IMPORTANT TRADEMARK & PUBLISHER NOTICE:**
> - **Brand name (`PageOrbit`):** Chosen as the final app name. **Trademark clearance has NOT been performed** and must be verified externally before public Play Store publication.
> - **External publisher details required before Play Store submission:** Developer display name, verified privacy contact email, support email, and a live public HTTPS URL hosting `docs/privacy-policy.html` (for example via GitHub Pages) must be configured via Gradle properties (`-PpageorbitDeveloperDisplayName`, `-PpageorbitPrivacyContactEmail`, `-PpageorbitSupportEmail`, `-PpageorbitPublicPrivacyPolicyUrl`) or matching environment variables before building the Play release AAB.

---

## 1. Play Store Listing Draft

- **App Title (<= 30 chars):** `PageOrbit` (9 characters — compliant, no emojis, no ALL CAPS, no buzzwords)
- **Short Description (<= 80 chars):**
  `Local-first PDF reader, page organizer, file converter, and offline OCR studio.` (79 characters)
- **Category:** Productivity
- **Tags:** PDF reader, document tools, OCR, file converter
- **Pricing:** Free (no ads, no in-app purchases in early access)
- **Ads Declaration:** **No** (verified: zero ad SDKs in `app/build.gradle.kts`)
- **App Access:** **All functionality is available without special access** (no login, no account, no paywall)

### Full Description (Strictly Advertises Only Verified `AVAILABLE` Capabilities)

> **PageOrbit — PDF & Document Studio**
>
> Read, organize, convert, and run printed-text OCR on your documents directly on your Android device — without creating an account or uploading your files to an app server.
>
> **PDF Reader & Viewer**
> - Open PDFs from device storage or directly from other apps ("Open with").
> - Four reading layouts: Continuous Vertical, Single Page, Continuous Horizontal, and Two-Page Spread.
> - Accurate Fit Page and Fit Width controls, pinch-to-zoom, live page counter, interactive page scrubber, page thumbnails, in-document text search, and selectable text copying.
> - Non-destructive reading: original files are never overwritten in place.
>
> **PDF Organization & Optimization**
> - **Merge PDF:** Combine multiple PDFs in custom order.
> - **Split PDF:** Split by page ranges or into individual pages.
> - **Remove Pages:** Delete unwanted pages cleanly into a new PDF.
> - **Extract Pages:** Save selected pages as a separate PDF.
> - **Organize PDF:** Reorder, rotate, and curate pages.
> - **Rotate PDF:** Rotate all or selected pages by 90°, 180°, or 270°.
> - **Compress PDF:** Reduce PDF size with selectable compression levels.
>
> **Offline File Conversion**
> - **JPG to PDF & PNG to PDF:** Combine one or multiple images with page size, orientation, margin, fit, and quality controls.
> - **PDF to JPG & PDF to PNG:** Export PDF pages at custom DPI as images or a verified ZIP archive.
> - **PDF to TXT:** Extract Unicode text from digital, searchable, and mixed-content PDFs.
> - **TXT to PDF & HTML to PDF:** Convert local text or sanitized offline HTML into searchable PDFs with bundled Unicode font support (Latin, Greek, Cyrillic, Bengali, Devanagari).
>
> **On-Device Printed-Text OCR**
> - Make scanned or mixed-content PDFs searchable with on-device Tesseract OCR.
> - Automatic script/language detection or manual language selection.
> - Download optional offline language and script packs only when you explicitly confirm them; manage or remove packs anytime in Settings.
>
> **Honest Early-Access Limitations**
> - Offline handwriting recognition is not yet supported.
> - Sideways (90°/270°) raster-only scans without PDF `/Rotate` metadata are safely refused where text-layer alignment cannot be verified.
> - Workflows lets you save tool sequences as blueprints and review job history; automatic multi-step execution is not available yet.
> - Tools marked "Coming Soon" are planned for future updates and cannot be run yet.
>
> **Privacy First**
> - Document viewing, conversion, and OCR run locally on your device.
> - Uses Android Storage Access Framework and Photo Picker — no broad storage permissions requested.
> - No ads, no analytics SDKs, no crash-reporting SDKs, and no accounts.

---

## 2. Graphic & Store Asset Specifications (To Produce Before Production Launch)

- **App Icon:** 512 × 512 px 32-bit PNG (alpha), exported from custom adaptive icon (`ic_foliodesk_foreground` + background).
- **Feature Graphic:** 1024 × 500 px PNG/JPEG showing PageOrbit brand mark and key local PDF workflows.
- **Phone Screenshots (minimum 2, recommended 6–8, 16:9 or 9:16, 1080px+):**
  1. Home workspace with 16 available tools & search
  2. PDF Viewer in Continuous Vertical / Two-Page Spread with interactive page scrubber & text selection
  3. Merge / Organize PDF workflow
  4. Offline Image/TXT/HTML conversion tool
  5. OCR PDF with language pack manager
  6. Rebuilt Settings & Privacy Centre
- **Tablet Screenshots (7-inch & 10-inch):** Capture `NavigationRail` adaptive layout on expanded widths (`>= 600dp`).

---

## 3. Google Play Data Safety Form Draft (Audited Against Code)

Audited directly from `AndroidManifest.xml`, `app/build.gradle.kts`, `backup_rules.xml`, `data_extraction_rules.xml`, and `AndroidOcrModelManager.kt`:

1. **Does your app collect or share any of the required user data types?**
   - **Recommended Answer (Verify with Play Console Legal Guidance):** **No** user personal data is collected or shared by the developer.
   - **Important Nuance Documented Transparently:**
     - **Documents / Files:** Accessed solely via user-initiated Android SAF / Photo Picker / View intents and processed strictly locally on-device. Never transmitted to developer servers.
     - **Optional OCR Model Downloads:** Strictly user-initiated HTTPS GET requests to `raw.githubusercontent.com/tesseract-ocr/tessdata_fast/4.1.0/...` to download static public language model files. No user document content, identifiers, or telemetry are sent; GitHub CDN receives standard HTTP transport metadata (IP address, timestamp, User-Agent) solely to deliver the requested model file.
     - **On-Device ML Kit Language Identification (`com.google.mlkit:language-id:17.0.6`):** Uses the bundled offline model (`language-id`, NOT Play Services thin client) for local text-level language disambiguation. Review Google's ML Kit Play Data Safety guidance during Play Console submission in case Google Play requires disclosing standard ML Kit library diagnostics (if applicable to your Play Console configuration).
     - **Zero Ad SDKs, Zero Analytics SDKs, Zero Crash-Reporting SDKs, Zero Accounts.**
2. **Permissions Audit (`AndroidManifest.xml`):**
   - `android.permission.INTERNET` (install-time normal permission — used solely for user-confirmed HTTPS OCR `tessdata_fast` model downloads).
   - `android.permission.ACCESS_NETWORK_STATE` (install-time normal permission — checks connectivity before OCR model downloads).
   - **Zero dangerous runtime permissions** (no `CAMERA`, no `RECORD_AUDIO`, no `READ_EXTERNAL_STORAGE`, no `READ_MEDIA_*`, no `MANAGE_EXTERNAL_STORAGE`, no location/contacts/SMS).
3. **Android Backup & Data Extraction Rules Audit:**
   - `backup_rules.xml` & `data_extraction_rules.xml` use strict allowlist mode (`<include domain="file" path="datastore/foliodesk_user_preferences.preferences_pb" />` only), so Android Backup and Device-to-Device transfer automatically exclude Room DB, `processed_pdfs`, `converted_files`, `tesseract`, and cache.
4. **Content Rating & Target Audience:**
   - **Target Audience:** General audience (13+ / not primarily directed at children under 13; no Families Policy SDKs or child-targeted design).
   - **Content Rating (IARC):** Expected **Everyone / PEGI 3** (pure productivity utility, no user-generated public content, no violence/gambling/mature content, no unrestricted web browser — HTML-to-PDF blocks remote network loads).

---

## 4. Google Play Testing Track & Release Checklist

### Track Differences (Important for Personal Play Developer Accounts)
- **Internal Testing:**
  - Up to 100 invited testers by email list.
  - Fastest distribution (typically minutes), no full Play review required for initial internal sanity testing.
  - **Does NOT satisfy** the personal-account Closed Testing requirement on its own.
- **Closed Testing (Early Access):**
  - Required for **personal Google Play developer accounts created after November 13, 2023**: **at least 12 opted-in testers continuously for 14 days** before Production access can be requested.
  - Requires a valid live **HTTPS Privacy Policy URL**, completed **Data Safety**, **Content Rating**, **App Access**, **Ads**, and **Target Audience** declarations, and a **signed Android App Bundle (`.aab`)** uploaded with Play App Signing enrolled.
- **Open Testing:**
  - Public opt-in early access on Google Play (optional after Closed Testing).
- **Production:**
  - Requires explicit production versioning:
    ```bash
    gradle :app:bundleRelease \
      -PfoliodeskReleaseMode=production \
      -PfoliodeskReleaseVersionCode=<PLAY_MONOTONIC_VERSION_CODE_GE_15> \
      -PpageorbitDeveloperDisplayName="<VERIFIED_PUBLISHER_NAME>" \
      -PpageorbitPrivacyContactEmail="<VERIFIED_PRIVACY_EMAIL>" \
      -PpageorbitSupportEmail="<VERIFIED_SUPPORT_EMAIL>" \
      -PpageorbitPublicPrivacyPolicyUrl="https://<VERIFIED_PUBLIC_HTTPS_URL>/privacy-policy.html"
    ```

### Signed Release AAB & Keystore Security (GitHub Actions)
- **Never commit** the Play upload keystore (`my-upload-key.jks`) or keystore passwords to Git.
- Configure these **GitHub Actions Repository Secrets** before building a signed Play AAB:
  - `UPLOAD_KEYSTORE_BASE64` — base64-encoded JKS/PKCS12 upload keystore
  - `UPLOAD_STORE_PASSWORD` — keystore password
  - `UPLOAD_KEY_PASSWORD` — key password (alias `upload`, matching `app/build.gradle.kts`)
  - Optional publisher release variables/secrets: `PAGEORBIT_DEVELOPER_NAME`, `PAGEORBIT_PRIVACY_EMAIL`, `PAGEORBIT_SUPPORT_EMAIL`, `PAGEORBIT_PRIVACY_POLICY_URL`
- Keep `debug.keystore` and `debug.keystore.base64` untouched for development debug APKs.
