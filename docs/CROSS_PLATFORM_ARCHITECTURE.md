# FolioDesk Cross-Platform Architecture & KMP Extraction Blueprint

## 1. Architectural Layer Boundaries

FolioDesk is structured inside `com.example.foliodesk` with strict one-way dependencies so the entire shared core can be extracted verbatim into a Kotlin Multiplatform `:shared` (`commonMain`) Gradle module without rewriting business logic:

```text
com.example.foliodesk
├── core.shared                  # PURE KOTLIN — ZERO android.* or androidx.* imports
│   ├── domain.model             # DocumentItem, ToolDefinition, WorkflowDefinition, UserPreferences
│   ├── domain.registry          # ToolRegistry, DefaultToolRegistry, Phase1ToolCatalog
│   ├── domain.validation        # DocumentValidator (URI safety, %PDF- magic header, inputs, workflows)
│   ├── processing               # ProcessingState, ProcessingEngine, PdfOperation, OutputVerifier
│   ├── backend                  # BackendGateway, EnvironmentTier, Auth/Sync/AI/Processing contracts
│   └── repository               # Repository, FileStorageProvider, and DiagnosticLogger interfaces
├── data                         # Local persistence implementations (Room metadata + DataStore prefs)
├── platform.android             # Android OS adapters (SAF, Photo Picker, PdfRenderer, FileProvider)
├── di                           # Constructor-injection WorkspaceContainer composition root
└── presentation                 # BrandIdentity, Theme, ViewModels, Adaptive Navigation, Compose Screens
```

## 2. Kotlin Multiplatform Extraction Strategy (Phase 2+)

When moving to a multi-repo or multi-module KMP workspace:

1. Create `:shared` with targets `androidTarget()`, `iosArm64()`, `iosSimulatorArm64()`, `jvm("desktop")` (Windows/macOS/Linux), and `js(IR)` / `wasmJs()` (Web).
2. Move `com.example.foliodesk.core.shared.*` directly into `shared/src/commonMain/kotlin/` with **zero code changes** (all types depend solely on Kotlin stdlib and `kotlinx.coroutines.flow`).
3. Replace `System.currentTimeMillis()` default clock lambdas with `kotlinx-datetime` (`Clock.System.now().toEpochMilliseconds()`).
4. Implement platform adapters behind existing interfaces:
   - **iOS / iPadOS / macOS**: SwiftUI or Compose Multiplatform UI; `UIDocumentPickerViewController` / `NSOpenPanel` for `FileStorageProvider`; `PDFKit` (`PDFDocument`) behind `PdfViewerEngine`; `SQLDelight` or Room KMP for metadata persistence.
   - **Windows / Linux Desktop**: Compose Multiplatform Desktop; native file dialogs behind `FileStorageProvider`; `PDFium` / `PDFBox` behind `PdfViewerEngine` & `LocalProcessingProvider`.
   - **Web**: Compose for Web or TypeScript client sharing OpenAPI/JSON contracts with `BackendGateway`; File System Access API for file selection; `PDF.js` behind `PdfViewerEngine`.

## 3. Shared Backend Compatibility

All clients target the same platform-independent `BackendGateway` domain contracts:
- Authentication & User Accounts (OAuth / OIDC / Firebase Auth adapter)
- Remote Document Processing & Job Status polling
- Signed Temporary Cloud Storage (ephemeral upload/download slots with automatic TTL purge)
- Metadata, Preferences, and Workflow Synchronization
- Subscription Entitlements & Cloud AI Operations

Cloud processing remains decoupled from any single vendor (e.g., Firebase can host Auth/DB while PDF compute workers run on containerized Cloud Run / Rust / PDFium microservices).
