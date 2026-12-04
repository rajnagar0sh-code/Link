package com.example.foliodesk.core.shared.domain.model

/**
 * Pure Kotlin central tool catalog definitions.
 * Drives Home screen sections, Universal Search, category filters, and future Workflow composition.
 * Zero Android imports — directly portable to Kotlin Multiplatform `commonMain`.
 */
enum class ToolCategory(
    val id: String,
    val displayName: String,
    val tagline: String,
    val sortOrder: Int
) {
    CREATE("create", "Create", "Generate, convert, and inspect PDF documents from source files", 1),
    TRANSFORM("transform", "Transform", "Convert and optimize documents across formats", 2),
    ORGANIZE("organize", "Organize", "Merge, split, reorder, rotate, remove, and extract pages", 3),
    EDIT("edit", "Edit", "Annotate, watermark, number, crop, flatten, and complete forms", 4),
    PROTECT("protect", "Protect", "Encrypt, unlock, sign, redact, strip metadata, and compare revisions", 5),
    UNDERSTAND("understand", "Understand", "Summarize, translate, extract tables/text, and query PDFs", 6),
    AUTOMATION("automation", "Automation", "Build reusable pipelines, templates, and batch workflows", 7)
}

enum class ToolCapabilityGroup {
    VIEW,
    ORGANIZE,
    OPTIMIZE,
    CONVERT,
    EDIT,
    PROTECT,
    UNDERSTAND,
    AUTOMATION
}

enum class ExecutionMode(val label: String) {
    LOCAL("Local"),
    CLOUD("Cloud"),
    HYBRID("Hybrid")
}

enum class ToolAvailability(val label: String) {
    AVAILABLE("Available"),
    PLANNED("Planned"),
    EXPERIMENTAL("Preview"),
    DISABLED("Unavailable")
}

enum class ToolTier(val label: String) {
    FREE("Core"),
    PRO("Studio Pro")
}

enum class PlatformTarget {
    ANDROID,
    IOS,
    IPADOS,
    WINDOWS,
    MACOS,
    LINUX,
    WEB
}

enum class ToolIconKey {
    VIEWER,
    MERGE,
    SPLIT,
    REMOVE_PAGES,
    EXTRACT_PAGES,
    ORGANIZE_PAGES,
    ROTATE,
    SCAN,
    COMPRESS,
    REPAIR,
    OCR,
    IMAGE_TO_PDF,
    OFFICE_TO_PDF,
    CODE_TO_PDF,
    PDF_TO_IMAGE,
    PDF_TO_WORD,
    PDF_TO_OFFICE,
    PDF_TO_ARCHIVAL,
    PDF_TO_TEXT,
    EDIT_CONTENT,
    PAGE_NUMBERS,
    WATERMARK,
    CROP,
    FORMS,
    ANNOTATE,
    FLATTEN,
    UNLOCK,
    PROTECT,
    SIGN,
    REDACT,
    COMPARE,
    METADATA,
    SUMMARIZE,
    TRANSLATE,
    ASK_DOCUMENT,
    EXTRACT_TEXT,
    EXTRACT_TABLES,
    STRUCTURED_DATA,
    SMART_SPLIT,
    SMART_REDACT,
    WORKFLOW_CHAIN,
    BATCH,
    TEMPLATES,
    HISTORY
}

data class ToolInputSpec(
    val minFiles: Int = 1,
    val maxFiles: Int = 1,
    val acceptedTypes: Set<DocumentType> = setOf(DocumentType.PDF),
    val maxFileSizeMb: Int = 100
)

enum class ConfigFieldType {
    BOOLEAN,
    ENUM_SINGLE,
    TEXT,
    NUMBER_RANGE
}

data class ToolConfigField(
    val key: String,
    val label: String,
    val type: ConfigFieldType,
    val defaultValue: String,
    val allowedValues: List<String> = emptyList(),
    val required: Boolean = false
)

data class ToolConfigSchema(
    val schemaVersion: Int = 1,
    val fields: List<ToolConfigField> = emptyList()
)

data class ToolVersion(
    val major: Int,
    val minor: Int,
    val patch: Int
) {
    override fun toString(): String = "$major.$minor.$patch"
}

data class ToolDefinition(
    val id: String,
    val displayName: String,
    val shortDescription: String,
    val category: ToolCategory,
    val capabilityGroup: ToolCapabilityGroup,
    val iconKey: ToolIconKey,
    val searchKeywords: List<String>,
    val inputRequirements: ToolInputSpec,
    val outputFormat: DocumentType = DocumentType.PDF,
    val verificationSummary: String = "Verifies file integrity and readable page structure.",
    val configSchema: ToolConfigSchema = ToolConfigSchema(),
    val executionMode: ExecutionMode,
    val availability: ToolAvailability,
    val supportedPlatforms: Set<PlatformTarget> = PlatformTarget.entries.toSet(),
    val tier: ToolTier = ToolTier.FREE,
    val version: ToolVersion = ToolVersion(0, 2, 1),
    val supportsWorkflowChaining: Boolean = true
)
