package com.example.foliodesk.core.shared.legal

import com.example.foliodesk.presentation.brand.BrandIdentity

enum class LegalDocumentPage(
    val routeKey: String,
    val title: String,
    val subtitle: String
) {
    PRIVACY_POLICY(
        routeKey = "privacy_policy",
        title = "Privacy Policy",
        subtitle = "How documents, local storage, OCR downloads, and Android Backup work"
    ),
    DATA_HANDLING_SUMMARY(
        routeKey = "data_handling_summary",
        title = "Data Handling Summary",
        subtitle = "At-a-glance overview of data stored on your device and network requests"
    ),
    TERMS_OF_USE(
        routeKey = "terms_of_use",
        title = "Terms of Use",
        subtitle = "Local document utility usage terms and software notices"
    ),
    OPEN_SOURCE_LICENCES(
        routeKey = "open_source_licences",
        title = "Open-Source Licences",
        subtitle = "Third-party libraries, OCR models, and bundled SIL OFL 1.1 fonts"
    ),
    CONTACT_SUPPORT(
        routeKey = "contact_support",
        title = "Contact & Support",
        subtitle = "Developer contact details and privacy inquiry channels"
    ),
    ABOUT(
        routeKey = "about",
        title = "About",
        subtitle = "Application version, release channel, and publisher details"
    );

    companion object {
        fun fromRouteKey(key: String?): LegalDocumentPage =
            entries.firstOrNull { it.routeKey == key } ?: PRIVACY_POLICY
    }
}

data class LegalSection(
    val heading: String,
    val body: String
)

data class DataHandlingRow(
    val category: String,
    val storageLocation: String,
    val leavesDevice: String,
    val howToDelete: String
)

data class OpenSourceAttribution(
    val name: String,
    val versionOrScope: String,
    val licence: String,
    val details: String
)

/**
 * Audited, code-verified privacy, legal, data-handling, and attribution content for PageOrbit.
 *
 * Every disclosure here maps directly to actual source code, AndroidManifest permissions,
 * `backup_rules.xml` / `data_extraction_rules.xml`, and active dependencies in `app/build.gradle.kts`.
 */
object LegalDocumentContent {

    fun privacyPolicySections(
        productName: String = BrandIdentity.PRODUCT_NAME,
        developerName: String = BrandIdentity.DEVELOPER_DISPLAY_NAME,
        privacyEmail: String = BrandIdentity.PRIVACY_CONTACT_EMAIL,
        supportEmail: String = BrandIdentity.SUPPORT_EMAIL,
        publicPolicyUrl: String = BrandIdentity.PUBLIC_PRIVACY_POLICY_URL,
        effectiveDate: String = BrandIdentity.PRIVACY_POLICY_EFFECTIVE_DATE,
        policyVersion: String = BrandIdentity.PRIVACY_POLICY_VERSION
    ): List<LegalSection> {
        val publisherDisplay = developerName.ifBlank { "Not yet configured (developer release detail pending)" }
        val privacyContactDisplay = privacyEmail.ifBlank { "Not yet configured (privacy contact pending before public release)" }
        val supportContactDisplay = supportEmail.ifBlank { "Not yet configured (support email pending before public release)" }
        val publicUrlDisplay = if (BrandIdentity.isValidPublicHttpsUrl(publicPolicyUrl)) {
            publicPolicyUrl
        } else {
            "Not yet published (public HTTPS URL pending before Play Store release)"
        }

        return listOf(
            LegalSection(
                heading = "1. App & Developer Identity",
                body = "$productName (${BrandIdentity.PRODUCT_SUBTITLE}) is an Android PDF viewing, organization, conversion, and OCR utility.\n" +
                    "• Publisher / Developer: $publisherDisplay\n" +
                    "• Application ID: com.aistudio.foliodesk.vkmqrx\n" +
                    "• Policy Version: $policyVersion\n" +
                    "• Effective / Last Updated: $effectiveDate\n" +
                    "• Public Webpage: $publicUrlDisplay"
            ),
            LegalSection(
                heading = "2. Privacy & Support Contact",
                body = "• Privacy inquiries: $privacyContactDisplay\n" +
                    "• Support contact: $supportContactDisplay\n" +
                    "If you have questions about how $productName handles local files, app storage, or deletion, contact the privacy address above once published for early access."
            ),
            LegalSection(
                heading = "3. Data Accessed & Stored Locally",
                body = "$productName accesses only the files you explicitly select through Android's Storage Access Framework (SAF), Android Photo Picker, or an explicit \"Open with\" / \"View\" intent from another app. It does not request broad device storage permissions.\n\n" +
                    "Inside app-private storage on your device, $productName stores:\n" +
                    "• App preferences (DataStore): theme, compact density, tool list/grid layout, default PDF page layout, default PDF page fit, and privacy-policy acknowledgement version and timestamp.\n" +
                    "• Workspace database (Room): document references (URI references, filenames, file sizes, MIME types, page counts, favorites), saved workflow blueprints, processing job status records, and recent workspace activity entries.\n" +
                    "• Processed outputs: new PDF, image, text, or ZIP files you create are written to app-private output directories unless you explicitly export them with Save As.\n" +
                    "• Downloaded OCR models: Tesseract traineddata files and SHA-256 verification sidecars stored in app-private filesDir/tesseract/tessdata.\n" +
                    "• Temporary scratch files: bounded intermediate working files stored in app-private cacheDir/folios_tmp during processing and cleaned up automatically or via Settings."
            ),
            LegalSection(
                heading = "4. Local Document Processing",
                body = "Viewing, searching, merging, splitting, removing pages, extracting pages, organizing, rotating, compressing, converting (JPG/PNG/TXT/HTML/PDF), and optical character recognition (OCR) run locally on your Android device. $productName does not upload your PDFs, images, text, or document contents to an app-operated server. Original files selected from your device are never modified in place; processing always produces a separate output file. Diagnostic logs never record document contents."
            ),
            LegalSection(
                heading = "5. On-Demand OCR Language Model Downloads",
                body = "Although document processing runs locally, $productName is not 100% network-free when you choose to download OCR language packs. Only when you explicitly request or confirm an OCR language, script, or orientation (OSD) pack does the app make an HTTPS GET request to the public Tesseract tessdata_fast repository hosted on GitHub (raw.githubusercontent.com/tesseract-ocr/tessdata_fast/4.1.0/).\n\n" +
                    "When that download runs, GitHub's content delivery servers receive ordinary internet connection information required to serve the file, such as your device's IP address, request timestamp, and HTTP User-Agent header. Your documents are never transmitted in this request. Once a model is downloaded and verified with SHA-256, OCR runs completely offline."
            ),
            LegalSection(
                heading = "6. Third-Party Services & SDKs",
                body = "Based on the active dependencies compiled into this version of $productName:\n" +
                    "• No advertising SDKs.\n" +
                    "• No third-party analytics SDKs.\n" +
                    "• No third-party crash-reporting SDKs.\n" +
                    "• No user accounts, sign-in services, or active cloud storage/sync backend.\n\n" +
                    "Active on-device libraries include Apache PDFBox-Android (local PDF processing), Tesseract4Android (local printed-text OCR), Coil (local image thumbnail loading), AndroidX/Jetpack libraries, and Google ML Kit Language Identification (com.google.mlkit:language-id, bundled offline model used locally to assist OCR script/language disambiguation without requiring network access). Google ML Kit libraries are subject to Google's ML Kit Terms of Service."
            ),
            LegalSection(
                heading = "7. Sharing & Exporting Documents",
                body = "Sharing, printing, opening with another app, or saving a copy via Save As is strictly user-initiated. When you choose Share or Open With, Android grants temporary read permission to the receiving application you select. Once handed off, the receiving app handles the file under its own privacy policy."
            ),
            LegalSection(
                heading = "8. Android Backup & Device-to-Device Transfer",
                body = "$productName configures explicit Android Auto Backup (backup_rules.xml) and Android 12+ Data Extraction Rules (data_extraction_rules.xml):\n" +
                    "• Excluded from Android Cloud Backup and Device Transfer: the workspace database (document references, filenames, favorites, job history, activity log, workflows), app-saved processed/converted outputs, temporary cache files, and downloaded OCR model files.\n" +
                    "• Eligible for Android Backup / Transfer (if enabled in your Android system settings): only lightweight app preferences stored in DataStore (theme, density, layout defaults, and privacy-policy acknowledgement version)."
            ),
            LegalSection(
                heading = "9. Data Retention",
                body = "Preferences, Library references, job history, saved outputs, and downloaded OCR packs remain on your device until you clear them inside Settings, remove individual items, clear app storage in Android Settings, or uninstall $productName. Temporary scratch files are deleted automatically after operations finish and can also be removed manually in Settings."
            ),
            LegalSection(
                heading = "10. Deletion & User Controls",
                body = "You can delete app-held data directly from Settings → Storage & Data and Settings → OCR & Language Models:\n" +
                    "• Clean temporary cache.\n" +
                    "• Clear completed processing job history.\n" +
                    "• Clear recent activity log.\n" +
                    "• Clear Library references (removes workspace entries only; never deletes original files on your device).\n" +
                    "• Delete individual downloaded OCR models when not in use.\n" +
                    "• Reset Settings to defaults.\n" +
                    "• Uninstall $productName or use Android's App Info → Clear Storage to erase all app-private data."
            ),
            LegalSection(
                heading = "11. Security Measures",
                body = "• Zero broad storage permissions; access is scoped through Android SAF and Photo Picker.\n" +
                    "• HTTPS-only downloads for OCR models with binary header, minimum size, and SHA-256 integrity checks.\n" +
                    "• HTML-to-PDF conversion strips active scripts, iframes, event handlers, remote URLs, and path traversal references before rendering offline.\n" +
                    "• Original user documents are treated as read-only inputs and are never overwritten in place."
            ),
            LegalSection(
                heading = "12. Your Rights & Contact",
                body = "Because $productName does not operate user accounts or store your documents on remote servers, you maintain direct control over your files and app storage on your device. For privacy inquiries, correction/deletion questions, or policy feedback, contact $privacyContactDisplay."
            ),
            LegalSection(
                heading = "13. Changes to This Privacy Policy",
                body = "If a future release introduces material changes to how data is handled (for example, optional cloud features or new network integrations), this Privacy Policy will be updated with a new policy version and effective date, and $productName will present the updated privacy summary before continuing."
            )
        )
    }

    fun dataHandlingSummaryRows(): List<DataHandlingRow> = listOf(
        DataHandlingRow(
            category = "Selected PDFs, images, TXT, HTML",
            storageLocation = "Stays in user-chosen folders (read via Android SAF / Photo Picker)",
            leavesDevice = "Never uploaded by app; shared only if you tap Share / Open With / Print",
            howToDelete = "Managed by you in Android Files; removing from Library never deletes originals"
        ),
        DataHandlingRow(
            category = "Processed / converted outputs",
            storageLocation = "App-private filesDir (processed_pdfs, converted_files) until exported via Save As",
            leavesDevice = "Excluded from Android Backup; leaves device only if you Share or Save As",
            howToDelete = "Clear app storage or uninstall app; Save As copies remain where you saved them"
        ),
        DataHandlingRow(
            category = "Workspace index, jobs, activity & blueprints",
            storageLocation = "App-private Room SQLite database (foliodesk_workspace.db)",
            leavesDevice = "Excluded from Android Cloud Backup and Device Transfer",
            howToDelete = "Settings → Storage & Data (Clear jobs, Clear activity, Clear Library references)"
        ),
        DataHandlingRow(
            category = "App preferences & policy acknowledgement",
            storageLocation = "App-private DataStore (foliodesk_user_preferences)",
            leavesDevice = "Eligible for Android Backup / Transfer if enabled in Android system settings",
            howToDelete = "Settings → Reset Settings, or Android App Info → Clear Storage"
        ),
        DataHandlingRow(
            category = "Downloaded OCR language & script packs",
            storageLocation = "App-private filesDir/tesseract/tessdata (+ SHA-256 sidecars)",
            leavesDevice = "Downloaded on user request via HTTPS from github.com/tesseract-ocr/tessdata_fast (server sees IP/request metadata); excluded from Backup",
            howToDelete = "Settings → OCR & Language Models → Remove"
        ),
        DataHandlingRow(
            category = "Temporary scratch files",
            storageLocation = "App-private cacheDir/folios_tmp",
            leavesDevice = "Never leaves device (cache is excluded from Android Backup)",
            howToDelete = "Auto-cleaned after jobs and removable via Settings → Storage & Data → Clean temporary cache"
        )
    )

    fun termsOfUseSections(productName: String = BrandIdentity.PRODUCT_NAME): List<LegalSection> = listOf(
        LegalSection(
            heading = "1. Scope of Use",
            body = "$productName is provided as a local-first document viewing, PDF manipulation, file conversion, and optical character recognition (OCR) utility for Android. By using the application, you agree to use it only with documents you are authorized to access and process."
        ),
        LegalSection(
            heading = "2. Local Processing & Document Responsibility",
            body = "You remain solely responsible for verifying the accuracy, layout, legibility, and legal validity of any merged, split, rotated, compressed, converted, or OCR-processed document before relying on it or sharing it. OCR output and automated language detection are probabilistic and may contain recognition errors, especially on low-resolution scans, complex layouts, or decorative text."
        ),
        LegalSection(
            heading = "3. Known Capability Boundaries",
            body = "• Only tools marked Available are active; tools marked Coming Soon are planned placeholders and cannot be executed.\n" +
                "• Offline handwriting recognition is not available in this version.\n" +
                "• Sideways (90°/270°) raster-only OCR scans are intentionally refused where text-layer placement cannot be verified safely.\n" +
                "• Workflows stores multi-step tool blueprints for planning; automatic multi-step execution is not yet available."
        ),
        LegalSection(
            heading = "4. Third-Party Open-Source Software",
            body = "$productName incorporates third-party open-source libraries, fonts, and optional downloadable OCR language packs governed by their respective licences (see Open-Source Licences)."
        ),
        LegalSection(
            heading = "5. Disclaimer of Warranty",
            body = "During early access and development, $productName is provided \"as is\" without warranties of any kind to the maximum extent permitted by applicable law. Always keep backup copies of critical documents."
        )
    )

    fun openSourceAttributions(): List<OpenSourceAttribution> = listOf(
        OpenSourceAttribution(
            name = "PDFBox-Android",
            versionOrScope = "com.tom-roush:pdfbox-android 2.0.27.0",
            licence = "Apache License 2.0",
            details = "Local PDF creation, merging, splitting, rotation, compression, text extraction, and invisible OCR text-layer embedding."
        ),
        OpenSourceAttribution(
            name = "Tesseract4Android & Tesseract tessdata_fast",
            versionOrScope = "cz.adaptech.tesseract4android:tesseract4android 4.9.0 · tessdata_fast 4.1.0",
            licence = "Apache License 2.0",
            details = "On-device printed-text OCR engine and optional downloadable language, script, and OSD models."
        ),
        OpenSourceAttribution(
            name = "AndroidX, Jetpack Compose, Material 3, Room & DataStore",
            versionOrScope = "Android Jetpack Libraries",
            licence = "Apache License 2.0",
            details = "UI framework, navigation, local SQLite persistence, and preferences storage."
        ),
        OpenSourceAttribution(
            name = "Kotlin & Kotlinx Coroutines",
            versionOrScope = "JetBrains Kotlin Standard Library & Coroutines",
            licence = "Apache License 2.0",
            details = "Application language runtime and structured asynchronous concurrency."
        ),
        OpenSourceAttribution(
            name = "Coil Compose",
            versionOrScope = "io.coil-kt:coil-compose 2.7.0",
            licence = "Apache License 2.0",
            details = "Local image thumbnail loading inside Library and conversion previews."
        ),
        OpenSourceAttribution(
            name = "Google ML Kit Language Identification",
            versionOrScope = "com.google.mlkit:language-id 17.0.6 (bundled offline model)",
            licence = "Google APIs Terms of Service / ML Kit Terms",
            details = "Bundled offline text-level language identification assisting OCR automatic script and language disambiguation."
        ),
        OpenSourceAttribution(
            name = "Noto Sans, Noto Sans Bengali & Noto Sans Devanagari",
            versionOrScope = "Noto Sans v2.015 · Noto Sans Bengali v3.011 · Noto Sans Devanagari v2.007",
            licence = "SIL Open Font License 1.1",
            details = "Copyright The Noto Project Authors (github.com/notofonts). Bundled unmodified for TXT/HTML-to-PDF Unicode shaping."
        ),
        OpenSourceAttribution(
            name = "Fraunces, Plus Jakarta Sans & JetBrains Mono",
            versionOrScope = "Fraunces v1.000 · Plus Jakarta Sans v2.071 · JetBrains Mono v2.211",
            licence = "SIL Open Font License 1.1",
            details = "Bundled unmodified application UI typography fonts (full licence text in THIRD_PARTY_LICENSES/SIL-OFL-1.1.txt)."
        )
    )
}
