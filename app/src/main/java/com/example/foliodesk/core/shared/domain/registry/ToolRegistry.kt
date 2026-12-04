package com.example.foliodesk.core.shared.domain.registry

import com.example.foliodesk.core.shared.domain.model.ConfigFieldType
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.model.ExecutionMode
import com.example.foliodesk.core.shared.domain.model.PlatformTarget
import com.example.foliodesk.core.shared.domain.model.ToolAvailability
import com.example.foliodesk.core.shared.domain.model.ToolCapabilityGroup
import com.example.foliodesk.core.shared.domain.model.ToolCategory
import com.example.foliodesk.core.shared.domain.model.ToolConfigField
import com.example.foliodesk.core.shared.domain.model.ToolConfigSchema
import com.example.foliodesk.core.shared.domain.model.ToolDefinition
import com.example.foliodesk.core.shared.domain.model.ToolIconKey
import com.example.foliodesk.core.shared.domain.model.ToolInputSpec
import com.example.foliodesk.core.shared.domain.model.ToolTier
import com.example.foliodesk.core.shared.domain.model.ToolVersion

/**
 * Extensible central registry for all document operations across platforms.
 * Home, Search, Categories, PDF Reader quick actions, and Workflows read dynamically from this contract.
 */
interface ToolRegistry {
    fun register(tool: ToolDefinition)
    fun registerAll(tools: List<ToolDefinition>)
    fun getAll(): List<ToolDefinition>
    fun getById(id: String): ToolDefinition?
    fun getByCategory(category: ToolCategory): List<ToolDefinition>
    fun getSupportedForPlatform(platform: PlatformTarget): List<ToolDefinition>
    fun getCategories(): List<ToolCategory>
    fun search(query: String, categoryFilter: ToolCategory? = null): List<ToolDefinition>
}

class DefaultToolRegistry(
    initialTools: List<ToolDefinition> = Phase1ToolCatalog.entries
) : ToolRegistry {

    private val toolsById = LinkedHashMap<String, ToolDefinition>()

    init {
        registerAll(initialTools)
    }

    override fun register(tool: ToolDefinition) {
        toolsById[tool.id] = tool
    }

    override fun registerAll(tools: List<ToolDefinition>) {
        tools.forEach { register(it) }
    }

    override fun getAll(): List<ToolDefinition> =
        toolsById.values.sortedBy { availabilityRank(it.availability) }

    override fun getById(id: String): ToolDefinition? = toolsById[id]

    override fun getByCategory(category: ToolCategory): List<ToolDefinition> =
        toolsById.values
            .filter { it.category == category }
            .sortedBy { availabilityRank(it.availability) }

    override fun getSupportedForPlatform(platform: PlatformTarget): List<ToolDefinition> =
        toolsById.values
            .filter { platform in it.supportedPlatforms }
            .sortedBy { availabilityRank(it.availability) }

    override fun getCategories(): List<ToolCategory> =
        ToolCategory.entries.sortedBy { it.sortOrder }

    override fun search(query: String, categoryFilter: ToolCategory?): List<ToolDefinition> {
        val base = if (categoryFilter != null) getByCategory(categoryFilter) else getAll()
        val trimmed = query.trim().lowercase()
        if (trimmed.isEmpty()) return base

        val tokens = trimmed.split(" ").filter { it.isNotBlank() }
        return base
            .mapNotNull { tool ->
                val score = scoreMatch(tool, trimmed, tokens)
                if (score > 0) tool to score else null
            }
            .sortedWith(
                compareBy<Pair<ToolDefinition, Int>> { availabilityRank(it.first.availability) }
                    .thenByDescending { it.second }
                    .thenBy { it.first.displayName }
            )
            .map { it.first }
    }

    private fun availabilityRank(availability: ToolAvailability): Int = when (availability) {
        ToolAvailability.AVAILABLE -> 0
        ToolAvailability.EXPERIMENTAL -> 1
        ToolAvailability.PLANNED -> 2
        ToolAvailability.DISABLED -> 3
    }

    private fun scoreMatch(tool: ToolDefinition, fullQuery: String, tokens: List<String>): Int {
        val name = tool.displayName.lowercase()
        val desc = tool.shortDescription.lowercase()
        val category = tool.category.displayName.lowercase()
        val keywords = tool.searchKeywords.map { it.lowercase() }

        var score = 0
        if (name == fullQuery) score += 100
        if (name.startsWith(fullQuery)) score += 60
        if (name.contains(fullQuery)) score += 40
        if (keywords.any { it == fullQuery }) score += 50
        if (keywords.any { it.contains(fullQuery) }) score += 25
        if (category.contains(fullQuery)) score += 20
        if (desc.contains(fullQuery)) score += 15

        if (tokens.size > 1) {
            val allTokensMatched = tokens.all { token ->
                name.contains(token) ||
                    desc.contains(token) ||
                    category.contains(token) ||
                    keywords.any { it.contains(token) }
            }
            if (allTokensMatched) score += 30
        }
        return score
    }
}

/**
 * Complete agreed central product catalog across Organize, Optimize, Convert to/from PDF,
 * Edit, Security, AI Understanding, and Automation.
 *
 * - Phase 1 & 2.1: PDF Viewer (`AVAILABLE`)
 * - Phase 2 & 2.1: 7 Core PDF Operations (`AVAILABLE`)
 * - Phase 2.2: OCR PDF (`AVAILABLE` on Android via Tesseract4Android + downloadable tessdata_fast)
 * - Phase 3: 7 Essential Offline File Conversion Tools (`AVAILABLE`: JPG/PNG/TXT/HTML to PDF, PDF to JPG/PNG/TXT)
 * - Future Phases: 37 Roadmap tools (`PLANNED`)
 * - Total catalog entries: 53 (16 AVAILABLE, 37 PLANNED)
 */
object Phase1ToolCatalog {
    // Core Viewer
    const val TOOL_PDF_VIEWER = "tool.view.pdf_reader"

    // A. Organize (6 AVAILABLE + 1 PLANNED)
    const val TOOL_MERGE_PDF = "tool.organize.merge_pdf"
    const val TOOL_SPLIT_PDF = "tool.organize.split_pdf"
    const val TOOL_REMOVE_PAGES = "tool.organize.remove_pages"
    const val TOOL_EXTRACT_PAGES = "tool.organize.extract_pages"
    const val TOOL_ORGANIZE_PAGES = "tool.organize.reorder_pages"
    const val TOOL_ROTATE_PDF = "tool.organize.rotate_pdf"
    const val TOOL_SCAN_TO_PDF = "tool.organize.scan_to_pdf"

    // B. Optimize (2 AVAILABLE + 1 PLANNED)
    const val TOOL_COMPRESS_PDF = "tool.optimize.compress_pdf"
    const val TOOL_REPAIR_PDF = "tool.optimize.repair_pdf"
    const val TOOL_OCR_PDF = "tool.optimize.ocr_pdf"

    // C. Convert to PDF (4 AVAILABLE + 3 PLANNED)
    const val TOOL_JPG_TO_PDF = "tool.create.jpg_to_pdf"
    const val TOOL_PNG_TO_PDF = "tool.create.png_to_pdf"
    const val TOOL_WORD_TO_PDF = "tool.create.word_to_pdf"
    const val TOOL_POWERPOINT_TO_PDF = "tool.create.powerpoint_to_pdf"
    const val TOOL_EXCEL_TO_PDF = "tool.create.excel_to_pdf"
    const val TOOL_HTML_TO_PDF = "tool.create.html_to_pdf"
    const val TOOL_TXT_TO_PDF = "tool.create.txt_to_pdf"

    // D. Convert from PDF (3 AVAILABLE + 6 PLANNED)
    const val TOOL_PDF_TO_JPG = "tool.transform.pdf_to_jpg"
    const val TOOL_PDF_TO_PNG = "tool.transform.pdf_to_png"
    const val TOOL_PDF_TO_WORD = "tool.transform.pdf_to_word"
    const val TOOL_PDF_TO_POWERPOINT = "tool.transform.pdf_to_powerpoint"
    const val TOOL_PDF_TO_EXCEL = "tool.transform.pdf_to_excel"
    const val TOOL_PDF_TO_PDFA = "tool.transform.pdf_to_pdfa"
    const val TOOL_PDF_TO_TXT = "tool.transform.pdf_to_txt"
    const val TOOL_PDF_TO_HTML = "tool.transform.pdf_to_html"
    const val TOOL_PDF_TO_MARKDOWN = "tool.transform.pdf_to_markdown"

    // E. Edit (7 PLANNED)
    const val TOOL_EDIT_PDF = "tool.edit.edit_pdf"
    const val TOOL_PAGE_NUMBERS = "tool.edit.page_numbers"
    const val TOOL_WATERMARK_PDF = "tool.edit.watermark_pdf"
    const val TOOL_CROP_PDF = "tool.edit.crop_pdf"
    const val TOOL_PDF_FORMS = "tool.edit.pdf_forms"
    const val TOOL_ANNOTATE_PDF = "tool.edit.annotate_pdf"
    const val TOOL_FLATTEN_PDF = "tool.edit.flatten_pdf"

    // F. Security and document management (6 PLANNED)
    const val TOOL_UNLOCK_PDF = "tool.protect.unlock_pdf"
    const val TOOL_PROTECT_PDF = "tool.protect.encrypt_pdf"
    const val TOOL_SIGN_PDF = "tool.protect.sign_pdf"
    const val TOOL_REDACT_PDF = "tool.protect.redact_pdf"
    const val TOOL_COMPARE_PDF = "tool.protect.compare_pdf"
    const val TOOL_REMOVE_METADATA = "tool.protect.remove_metadata"

    // G. AI and intelligent document tools (8 PLANNED)
    const val TOOL_PDF_SUMMARIZER = "tool.understand.pdf_summarizer"
    const val TOOL_TRANSLATE_PDF = "tool.understand.translate_pdf"
    const val TOOL_DOCUMENT_QA = "tool.understand.document_qa"
    const val TOOL_EXTRACT_TEXT = "tool.understand.extract_text"
    const val TOOL_EXTRACT_TABLES = "tool.understand.extract_tables"
    const val TOOL_STRUCTURED_DATA = "tool.understand.structured_data_extraction"
    const val TOOL_SMART_SPLIT = "tool.understand.smart_split"
    const val TOOL_SMART_REDACT = "tool.understand.smart_redact"

    // H. Automation (5 PLANNED)
    const val TOOL_WORKFLOW_BUILDER = "tool.automation.workflow_builder"
    const val TOOL_REUSABLE_WORKFLOWS = "tool.automation.reusable_workflows"
    const val TOOL_BATCH_PROCESSING = "tool.automation.batch_processing"
    const val TOOL_WORKFLOW_TEMPLATES = "tool.automation.workflow_templates"
    const val TOOL_WORKFLOW_HISTORY = "tool.automation.workflow_history"

    private val ANDROID_ONLY = setOf(PlatformTarget.ANDROID)

    val entries: List<ToolDefinition> = listOf(
        // --- Core PDF Reader (AVAILABLE on Android) ---
        ToolDefinition(
            id = TOOL_PDF_VIEWER,
            displayName = "Inspect & Read PDF",
            shortDescription = "Open any local PDF with crisp zoom, panning, in-document search, thumbnails, and print.",
            category = ToolCategory.CREATE,
            capabilityGroup = ToolCapabilityGroup.VIEW,
            iconKey = ToolIconKey.VIEWER,
            searchKeywords = listOf("read", "view", "open", "inspect", "preview", "viewer", "pdf", "reader"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 1, acceptedTypes = setOf(DocumentType.PDF)),
            outputFormat = DocumentType.PDF,
            verificationSummary = "Validates %PDF- signature and opens pages read-only without modifying the original.",
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.AVAILABLE,
            supportedPlatforms = ANDROID_ONLY,
            tier = ToolTier.FREE,
            version = ToolVersion(2, 1, 0),
            supportsWorkflowChaining = false
        ),

        // ================= A. ORGANIZE =================
        ToolDefinition(
            id = TOOL_MERGE_PDF,
            displayName = "Merge PDF",
            shortDescription = "Combine multiple PDF documents in custom order into one verified file.",
            category = ToolCategory.ORGANIZE,
            capabilityGroup = ToolCapabilityGroup.ORGANIZE,
            iconKey = ToolIconKey.MERGE,
            searchKeywords = listOf("merge", "combine", "join", "bind", "append", "concat"),
            inputRequirements = ToolInputSpec(minFiles = 2, maxFiles = 30, acceptedTypes = setOf(DocumentType.PDF)),
            outputFormat = DocumentType.PDF,
            verificationSummary = "Verifies reopened output page count equals exact sum of input pages.",
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.AVAILABLE,
            supportedPlatforms = ANDROID_ONLY,
            tier = ToolTier.FREE,
            version = ToolVersion(2, 1, 0)
        ),
        ToolDefinition(
            id = TOOL_SPLIT_PDF,
            displayName = "Split PDF",
            shortDescription = "Split by individual pages, custom ranges, or exact page break positions.",
            category = ToolCategory.ORGANIZE,
            capabilityGroup = ToolCapabilityGroup.ORGANIZE,
            iconKey = ToolIconKey.SPLIT,
            searchKeywords = listOf("split", "separate", "divide", "pages", "range", "cut", "break"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 1, acceptedTypes = setOf(DocumentType.PDF)),
            outputFormat = DocumentType.PDF,
            verificationSummary = "Verifies exact output file count and individual page counts per file.",
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.AVAILABLE,
            supportedPlatforms = ANDROID_ONLY,
            tier = ToolTier.FREE,
            version = ToolVersion(2, 1, 0)
        ),
        ToolDefinition(
            id = TOOL_REMOVE_PAGES,
            displayName = "Remove Pages",
            shortDescription = "Select unwanted pages visually and export a clean copy without them.",
            category = ToolCategory.ORGANIZE,
            capabilityGroup = ToolCapabilityGroup.ORGANIZE,
            iconKey = ToolIconKey.REMOVE_PAGES,
            searchKeywords = listOf("remove", "delete", "drop", "trim", "pages", "omit"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 1, acceptedTypes = setOf(DocumentType.PDF)),
            outputFormat = DocumentType.PDF,
            verificationSummary = "Verifies remaining page count and preserved dimensions of retained pages.",
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.AVAILABLE,
            supportedPlatforms = ANDROID_ONLY,
            tier = ToolTier.FREE,
            version = ToolVersion(2, 1, 0)
        ),
        ToolDefinition(
            id = TOOL_EXTRACT_PAGES,
            displayName = "Extract Pages",
            shortDescription = "Pull individual or non-contiguous pages in exact order into a new PDF.",
            category = ToolCategory.ORGANIZE,
            capabilityGroup = ToolCapabilityGroup.ORGANIZE,
            iconKey = ToolIconKey.EXTRACT_PAGES,
            searchKeywords = listOf("extract", "pull", "export pages", "subset", "select pages"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 1, acceptedTypes = setOf(DocumentType.PDF)),
            outputFormat = DocumentType.PDF,
            verificationSummary = "Verifies extracted page count, order, and page structure.",
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.AVAILABLE,
            supportedPlatforms = ANDROID_ONLY,
            tier = ToolTier.FREE,
            version = ToolVersion(2, 1, 0)
        ),
        ToolDefinition(
            id = TOOL_ORGANIZE_PAGES,
            displayName = "Organize PDF",
            shortDescription = "Reorder, rotate, and delete pages visually before saving a new PDF.",
            category = ToolCategory.ORGANIZE,
            capabilityGroup = ToolCapabilityGroup.ORGANIZE,
            iconKey = ToolIconKey.ORGANIZE_PAGES,
            searchKeywords = listOf("organize", "reorder", "arrange", "sort pages", "rotate", "delete"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 1, acceptedTypes = setOf(DocumentType.PDF)),
            outputFormat = DocumentType.PDF,
            verificationSummary = "Verifies final page count, ordering, and applied page rotations.",
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.AVAILABLE,
            supportedPlatforms = ANDROID_ONLY,
            tier = ToolTier.FREE,
            version = ToolVersion(2, 1, 0)
        ),
        ToolDefinition(
            id = TOOL_ROTATE_PDF,
            displayName = "Rotate PDF",
            shortDescription = "Rotate entire documents or selected pages by 90°, 180°, or 270°.",
            category = ToolCategory.ORGANIZE,
            capabilityGroup = ToolCapabilityGroup.ORGANIZE,
            iconKey = ToolIconKey.ROTATE,
            searchKeywords = listOf("rotate", "orientation", "landscape", "portrait", "turn", "90", "180", "270"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 1, acceptedTypes = setOf(DocumentType.PDF)),
            outputFormat = DocumentType.PDF,
            verificationSummary = "Verifies exact resulting page rotation metadata for every page.",
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.AVAILABLE,
            supportedPlatforms = ANDROID_ONLY,
            tier = ToolTier.FREE,
            version = ToolVersion(2, 1, 0)
        ),
        ToolDefinition(
            id = TOOL_SCAN_TO_PDF,
            displayName = "Scan to PDF",
            shortDescription = "Capture physical pages with perspective correction and assemble into a clean PDF.",
            category = ToolCategory.ORGANIZE,
            capabilityGroup = ToolCapabilityGroup.ORGANIZE,
            iconKey = ToolIconKey.SCAN,
            searchKeywords = listOf("scan", "camera", "capture", "document scanner", "scan to pdf", "organize"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 30, acceptedTypes = setOf(DocumentType.IMAGE)),
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.FREE
        ),

        // ================= B. OPTIMIZE =================
        ToolDefinition(
            id = TOOL_COMPRESS_PDF,
            displayName = "Compress PDF",
            shortDescription = "Optimize embedded images and streams with real before/after size reporting.",
            category = ToolCategory.TRANSFORM,
            capabilityGroup = ToolCapabilityGroup.OPTIMIZE,
            iconKey = ToolIconKey.COMPRESS,
            searchKeywords = listOf("compress", "shrink", "reduce", "optimize", "size", "smaller"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 1, acceptedTypes = setOf(DocumentType.PDF)),
            outputFormat = DocumentType.PDF,
            verificationSummary = "Verifies valid readable output and computes exact before/after file sizes.",
            configSchema = ToolConfigSchema(
                fields = listOf(
                    ToolConfigField(
                        key = "compression_profile",
                        label = "Default Compression Level",
                        type = ConfigFieldType.ENUM_SINGLE,
                        defaultValue = "Recommended",
                        allowedValues = listOf("Recommended", "Strong", "Maximum")
                    )
                )
            ),
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.AVAILABLE,
            supportedPlatforms = ANDROID_ONLY,
            tier = ToolTier.FREE,
            version = ToolVersion(2, 1, 0)
        ),
        ToolDefinition(
            id = TOOL_REPAIR_PDF,
            displayName = "Repair PDF",
            shortDescription = "Reconstruct damaged cross-reference tables and recover readable pages from broken PDFs.",
            category = ToolCategory.TRANSFORM,
            capabilityGroup = ToolCapabilityGroup.OPTIMIZE,
            iconKey = ToolIconKey.REPAIR,
            searchKeywords = listOf("repair", "fix", "recover", "corrupted", "damaged", "xref", "optimize"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 1, acceptedTypes = setOf(DocumentType.PDF)),
            executionMode = ExecutionMode.HYBRID,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.PRO
        ),
        ToolDefinition(
            id = TOOL_OCR_PDF,
            displayName = "OCR PDF",
            shortDescription = "Convert scanned pages into searchable, selectable Unicode PDFs with automatic multilingual detection and 100+ on-demand language/script models.",
            category = ToolCategory.TRANSFORM,
            capabilityGroup = ToolCapabilityGroup.OPTIMIZE,
            iconKey = ToolIconKey.OCR,
            searchKeywords = listOf(
                "ocr", "text recognition", "scan", "searchable", "optical character",
                "multilingual", "auto detect", "auto-detect", "automatic", "unicode", "language models",
                "english", "hindi", "bengali", "bangla", "devanagari", "arabic",
                "chinese", "japanese", "korean", "cyrillic", "latin", "selectable"
            ),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 1, acceptedTypes = setOf(DocumentType.PDF)),
            outputFormat = DocumentType.PDF,
            verificationSummary = "Verifies reopened searchable PDF page count, preserved visuals/dimensions/rotation, extractable multilingual Unicode text, and valid coordinates.",
            configSchema = ToolConfigSchema(
                fields = listOf(
                    ToolConfigField(
                        key = "ocr_language_mode",
                        label = "Recognition Mode",
                        type = ConfigFieldType.ENUM_SINGLE,
                        defaultValue = "Automatic Multilingual Detection",
                        allowedValues = listOf(
                            "Automatic Multilingual Detection",
                            "Manual Single Language",
                            "Manual Multi-Language"
                        )
                    ),
                    ToolConfigField(
                        key = "ocr_language_models",
                        label = "Supported Language & Script Models",
                        type = ConfigFieldType.ENUM_SINGLE,
                        defaultValue = "Auto-Detect (100+ languages, on-demand download)",
                        allowedValues = listOf(
                            "Auto-Detect (100+ languages, on-demand download)",
                            "Installed Local Models",
                            "Custom Multi-Language & Mixed-Script Selection"
                        )
                    )
                )
            ),
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.AVAILABLE,
            supportedPlatforms = ANDROID_ONLY,
            tier = ToolTier.FREE,
            version = ToolVersion(2, 7, 0)
        ),

        // ================= C. CONVERT TO PDF =================
        ToolDefinition(
            id = TOOL_JPG_TO_PDF,
            displayName = "JPG to PDF",
            shortDescription = "Convert one or more JPEG photos and scanned images into print-ready PDF pages offline with EXIF orientation, margins, and aspect-safe placement.",
            category = ToolCategory.CREATE,
            capabilityGroup = ToolCapabilityGroup.CONVERT,
            iconKey = ToolIconKey.IMAGE_TO_PDF,
            searchKeywords = listOf("jpg", "jpeg", "jpg to pdf", "image", "photo", "create", "convert to pdf"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 50, acceptedTypes = setOf(DocumentType.IMAGE)),
            outputFormat = DocumentType.PDF,
            verificationSummary = "Verifies valid %PDF- output, exact page count matching selected images, and readable page geometry.",
            configSchema = ToolConfigSchema(
                fields = listOf(
                    ToolConfigField(
                        key = "page_size",
                        label = "Page Size",
                        type = ConfigFieldType.ENUM_SINGLE,
                        defaultValue = "A4",
                        allowedValues = listOf("A4", "Letter", "Original", "Fit to Image")
                    )
                )
            ),
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.AVAILABLE,
            supportedPlatforms = ANDROID_ONLY,
            tier = ToolTier.FREE,
            version = ToolVersion(3, 0, 0)
        ),
        ToolDefinition(
            id = TOOL_PNG_TO_PDF,
            displayName = "PNG to PDF",
            shortDescription = "Convert lossless PNG diagrams, screenshots, and mixed images into high-clarity offline PDF documents with custom margins and ordering.",
            category = ToolCategory.CREATE,
            capabilityGroup = ToolCapabilityGroup.CONVERT,
            iconKey = ToolIconKey.IMAGE_TO_PDF,
            searchKeywords = listOf("png", "png to pdf", "image", "screenshot", "diagram", "convert to pdf"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 50, acceptedTypes = setOf(DocumentType.IMAGE)),
            outputFormat = DocumentType.PDF,
            verificationSummary = "Verifies valid %PDF- output, exact page count matching selected images, and readable page geometry.",
            configSchema = ToolConfigSchema(
                fields = listOf(
                    ToolConfigField(
                        key = "page_size",
                        label = "Page Size",
                        type = ConfigFieldType.ENUM_SINGLE,
                        defaultValue = "A4",
                        allowedValues = listOf("A4", "Letter", "Original", "Fit to Image")
                    )
                )
            ),
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.AVAILABLE,
            supportedPlatforms = ANDROID_ONLY,
            tier = ToolTier.FREE,
            version = ToolVersion(3, 0, 0)
        ),
        ToolDefinition(
            id = TOOL_WORD_TO_PDF,
            displayName = "Word to PDF",
            shortDescription = "Convert DOC and DOCX manuscripts into layout-faithful PDF documents.",
            category = ToolCategory.CREATE,
            capabilityGroup = ToolCapabilityGroup.CONVERT,
            iconKey = ToolIconKey.OFFICE_TO_PDF,
            searchKeywords = listOf("word", "doc", "docx", "word to pdf", "office", "convert to pdf"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 10, acceptedTypes = setOf(DocumentType.OFFICE)),
            executionMode = ExecutionMode.CLOUD,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.PRO
        ),
        ToolDefinition(
            id = TOOL_POWERPOINT_TO_PDF,
            displayName = "PowerPoint to PDF",
            shortDescription = "Convert PPT and PPTX slide decks into handout-ready PDF files.",
            category = ToolCategory.CREATE,
            capabilityGroup = ToolCapabilityGroup.CONVERT,
            iconKey = ToolIconKey.OFFICE_TO_PDF,
            searchKeywords = listOf("powerpoint", "ppt", "pptx", "slides", "presentation", "powerpoint to pdf"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 10, acceptedTypes = setOf(DocumentType.OFFICE)),
            executionMode = ExecutionMode.CLOUD,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.PRO
        ),
        ToolDefinition(
            id = TOOL_EXCEL_TO_PDF,
            displayName = "Excel to PDF",
            shortDescription = "Render XLS and XLSX workbooks into clean, paginated PDF tables.",
            category = ToolCategory.CREATE,
            capabilityGroup = ToolCapabilityGroup.CONVERT,
            iconKey = ToolIconKey.OFFICE_TO_PDF,
            searchKeywords = listOf("excel", "xls", "xlsx", "spreadsheet", "excel to pdf", "table"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 10, acceptedTypes = setOf(DocumentType.OFFICE)),
            executionMode = ExecutionMode.CLOUD,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.PRO
        ),
        ToolDefinition(
            id = TOOL_HTML_TO_PDF,
            displayName = "HTML to PDF",
            shortDescription = "Render local HTML files or pasted markup offline into sanitized, paginated Unicode PDFs with tables, images, and CSS page breaks.",
            category = ToolCategory.CREATE,
            capabilityGroup = ToolCapabilityGroup.CONVERT,
            iconKey = ToolIconKey.CODE_TO_PDF,
            searchKeywords = listOf("html", "web", "webpage", "html to pdf", "markup", "convert to pdf"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 1, acceptedTypes = setOf(DocumentType.HTML)),
            outputFormat = DocumentType.PDF,
            verificationSummary = "Sanitizes scripts and remote URLs offline, then verifies reopened PDF signature and rendered page count.",
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.AVAILABLE,
            supportedPlatforms = ANDROID_ONLY,
            tier = ToolTier.FREE,
            version = ToolVersion(3, 0, 0)
        ),
        ToolDefinition(
            id = TOOL_TXT_TO_PDF,
            displayName = "TXT to PDF",
            shortDescription = "Typeset local UTF-8 text files or pasted text offline into clean, paginated Unicode PDFs (English, Bengali, Hindi) with custom typography.",
            category = ToolCategory.CREATE,
            capabilityGroup = ToolCapabilityGroup.CONVERT,
            iconKey = ToolIconKey.CODE_TO_PDF,
            searchKeywords = listOf("txt", "text", "plain text", "txt to pdf", "notes", "convert to pdf", "unicode"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 1, acceptedTypes = setOf(DocumentType.TEXT)),
            outputFormat = DocumentType.PDF,
            verificationSummary = "Verifies reopened PDF page count, embedded Unicode TrueType fonts, and readable extracted text.",
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.AVAILABLE,
            supportedPlatforms = ANDROID_ONLY,
            tier = ToolTier.FREE,
            version = ToolVersion(3, 0, 0)
        ),

        // ================= D. CONVERT FROM PDF =================
        ToolDefinition(
            id = TOOL_PDF_TO_JPG,
            displayName = "PDF to JPG",
            shortDescription = "Render PDF pages directly from source into high-resolution JPEG images offline with configurable DPI, quality, page ranges, and optional ZIP export.",
            category = ToolCategory.TRANSFORM,
            capabilityGroup = ToolCapabilityGroup.CONVERT,
            iconKey = ToolIconKey.PDF_TO_IMAGE,
            searchKeywords = listOf("pdf to jpg", "jpg", "jpeg", "export images", "rasterize", "convert from pdf"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 1, acceptedTypes = setOf(DocumentType.PDF)),
            outputFormat = DocumentType.IMAGE,
            verificationSummary = "Verifies every exported JPEG signature, pixel dimensions, decodability, and optional ZIP archive integrity.",
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.AVAILABLE,
            supportedPlatforms = ANDROID_ONLY,
            tier = ToolTier.FREE,
            version = ToolVersion(3, 0, 0)
        ),
        ToolDefinition(
            id = TOOL_PDF_TO_PNG,
            displayName = "PDF to PNG",
            shortDescription = "Export PDF pages directly from source into crisp, lossless PNG images offline with configurable DPI, page selection, and optional ZIP export.",
            category = ToolCategory.TRANSFORM,
            capabilityGroup = ToolCapabilityGroup.CONVERT,
            iconKey = ToolIconKey.PDF_TO_IMAGE,
            searchKeywords = listOf("pdf to png", "png", "lossless image", "export png", "convert from pdf"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 1, acceptedTypes = setOf(DocumentType.PDF)),
            outputFormat = DocumentType.IMAGE,
            verificationSummary = "Verifies every exported PNG signature, pixel dimensions, lossless decodability, and optional ZIP archive integrity.",
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.AVAILABLE,
            supportedPlatforms = ANDROID_ONLY,
            tier = ToolTier.FREE,
            version = ToolVersion(3, 0, 0)
        ),
        ToolDefinition(
            id = TOOL_PDF_TO_WORD,
            displayName = "PDF to Word",
            shortDescription = "Export structured PDFs to editable DOCX while maintaining layout.",
            category = ToolCategory.TRANSFORM,
            capabilityGroup = ToolCapabilityGroup.CONVERT,
            iconKey = ToolIconKey.PDF_TO_WORD,
            searchKeywords = listOf("word", "docx", "pdf to word", "convert", "export", "editable", "office"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 5, acceptedTypes = setOf(DocumentType.PDF)),
            outputFormat = DocumentType.OFFICE,
            executionMode = ExecutionMode.CLOUD,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.PRO
        ),
        ToolDefinition(
            id = TOOL_PDF_TO_POWERPOINT,
            displayName = "PDF to PowerPoint",
            shortDescription = "Transform presentation PDFs back into editable PPTX slide decks.",
            category = ToolCategory.TRANSFORM,
            capabilityGroup = ToolCapabilityGroup.CONVERT,
            iconKey = ToolIconKey.PDF_TO_OFFICE,
            searchKeywords = listOf("powerpoint", "pptx", "pdf to powerpoint", "slides", "presentation"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 5, acceptedTypes = setOf(DocumentType.PDF)),
            outputFormat = DocumentType.OFFICE,
            executionMode = ExecutionMode.CLOUD,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.PRO
        ),
        ToolDefinition(
            id = TOOL_PDF_TO_EXCEL,
            displayName = "PDF to Excel",
            shortDescription = "Convert tabular PDF pages into structured XLSX spreadsheets.",
            category = ToolCategory.TRANSFORM,
            capabilityGroup = ToolCapabilityGroup.CONVERT,
            iconKey = ToolIconKey.PDF_TO_OFFICE,
            searchKeywords = listOf("excel", "xlsx", "pdf to excel", "spreadsheet", "tables", "csv"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 5, acceptedTypes = setOf(DocumentType.PDF)),
            outputFormat = DocumentType.OFFICE,
            executionMode = ExecutionMode.CLOUD,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.PRO
        ),
        ToolDefinition(
            id = TOOL_PDF_TO_PDFA,
            displayName = "PDF to PDF/A",
            shortDescription = "Convert standard PDFs into ISO-compliant PDF/A files for long-term archiving.",
            category = ToolCategory.TRANSFORM,
            capabilityGroup = ToolCapabilityGroup.CONVERT,
            iconKey = ToolIconKey.PDF_TO_ARCHIVAL,
            searchKeywords = listOf("pdf/a", "pdfa", "archive", "iso", "compliance", "long term", "pdf to pdf/a"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 5, acceptedTypes = setOf(DocumentType.PDF)),
            executionMode = ExecutionMode.HYBRID,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.PRO
        ),
        ToolDefinition(
            id = TOOL_PDF_TO_TXT,
            displayName = "PDF to TXT",
            shortDescription = "Extract Unicode text from digital, searchable OCR, or scanned PDFs into clean UTF-8 plain text with automatic OCR fallback.",
            category = ToolCategory.TRANSFORM,
            capabilityGroup = ToolCapabilityGroup.CONVERT,
            iconKey = ToolIconKey.PDF_TO_TEXT,
            searchKeywords = listOf("pdf to txt", "txt", "plain text", "export text", "convert from pdf", "extract", "ocr"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 1, acceptedTypes = setOf(DocumentType.PDF)),
            outputFormat = DocumentType.TEXT,
            verificationSummary = "Verifies readable UTF-8 .txt output, zero replacement-character corruption, and preserved page order.",
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.AVAILABLE,
            supportedPlatforms = ANDROID_ONLY,
            tier = ToolTier.FREE,
            version = ToolVersion(3, 0, 0)
        ),
        ToolDefinition(
            id = TOOL_PDF_TO_HTML,
            displayName = "PDF to HTML",
            shortDescription = "Convert PDF structure and typography into responsive semantic HTML.",
            category = ToolCategory.TRANSFORM,
            capabilityGroup = ToolCapabilityGroup.CONVERT,
            iconKey = ToolIconKey.PDF_TO_TEXT,
            searchKeywords = listOf("pdf to html", "html", "web export", "convert from pdf"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 5, acceptedTypes = setOf(DocumentType.PDF)),
            outputFormat = DocumentType.UNKNOWN,
            executionMode = ExecutionMode.HYBRID,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.PRO
        ),
        ToolDefinition(
            id = TOOL_PDF_TO_MARKDOWN,
            displayName = "PDF to Markdown",
            shortDescription = "Convert technical papers and reports into structured Markdown (.md) documents.",
            category = ToolCategory.TRANSFORM,
            capabilityGroup = ToolCapabilityGroup.CONVERT,
            iconKey = ToolIconKey.PDF_TO_TEXT,
            searchKeywords = listOf("pdf to markdown", "markdown", "md", "notes", "convert from pdf"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 5, acceptedTypes = setOf(DocumentType.PDF)),
            outputFormat = DocumentType.UNKNOWN,
            executionMode = ExecutionMode.HYBRID,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.PRO
        ),

        // ================= E. EDIT =================
        ToolDefinition(
            id = TOOL_EDIT_PDF,
            displayName = "Edit PDF",
            shortDescription = "Modify text blocks, inline images, and vector objects directly on PDF pages.",
            category = ToolCategory.EDIT,
            capabilityGroup = ToolCapabilityGroup.EDIT,
            iconKey = ToolIconKey.EDIT_CONTENT,
            searchKeywords = listOf("edit pdf", "edit text", "modify", "content editor", "change text"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 1, acceptedTypes = setOf(DocumentType.PDF)),
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.PRO
        ),
        ToolDefinition(
            id = TOOL_PAGE_NUMBERS,
            displayName = "Page Numbers",
            shortDescription = "Insert customizable headers, footers, and Bates or sequential page numbering.",
            category = ToolCategory.EDIT,
            capabilityGroup = ToolCapabilityGroup.EDIT,
            iconKey = ToolIconKey.PAGE_NUMBERS,
            searchKeywords = listOf("page numbers", "numbering", "pagination", "header", "footer", "bates"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 10, acceptedTypes = setOf(DocumentType.PDF)),
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.FREE
        ),
        ToolDefinition(
            id = TOOL_WATERMARK_PDF,
            displayName = "Watermark",
            shortDescription = "Apply understated archival text or image watermarks and draft stamps across pages.",
            category = ToolCategory.EDIT,
            capabilityGroup = ToolCapabilityGroup.EDIT,
            iconKey = ToolIconKey.WATERMARK,
            searchKeywords = listOf("watermark", "stamp", "draft", "confidential", "branding", "edit"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 10, acceptedTypes = setOf(DocumentType.PDF)),
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.FREE
        ),
        ToolDefinition(
            id = TOOL_CROP_PDF,
            displayName = "Crop PDF",
            shortDescription = "Trim page margins and adjust MediaBox/CropBox geometry across one or all pages.",
            category = ToolCategory.EDIT,
            capabilityGroup = ToolCapabilityGroup.EDIT,
            iconKey = ToolIconKey.CROP,
            searchKeywords = listOf("crop", "crop pdf", "margins", "trim", "white space", "page size"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 5, acceptedTypes = setOf(DocumentType.PDF)),
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.FREE
        ),
        ToolDefinition(
            id = TOOL_PDF_FORMS,
            displayName = "PDF Forms",
            shortDescription = "Fill interactive AcroForm fields, checkboxes, and export form data.",
            category = ToolCategory.EDIT,
            capabilityGroup = ToolCapabilityGroup.EDIT,
            iconKey = ToolIconKey.FORMS,
            searchKeywords = listOf("forms", "pdf forms", "acroform", "fill form", "fields", "questionnaire"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 1, acceptedTypes = setOf(DocumentType.PDF)),
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.FREE
        ),
        ToolDefinition(
            id = TOOL_ANNOTATE_PDF,
            displayName = "Annotate PDF",
            shortDescription = "Add highlights, underlines, strikeout, freehand ink, text notes, and review comments.",
            category = ToolCategory.EDIT,
            capabilityGroup = ToolCapabilityGroup.EDIT,
            iconKey = ToolIconKey.ANNOTATE,
            searchKeywords = listOf("annotate", "highlight", "draw", "underline", "strikeout", "comment", "markup", "notes"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 1, acceptedTypes = setOf(DocumentType.PDF)),
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.FREE
        ),
        ToolDefinition(
            id = TOOL_FLATTEN_PDF,
            displayName = "Flatten PDF",
            shortDescription = "Bake interactive form fields, annotations, and layers into static page content.",
            category = ToolCategory.EDIT,
            capabilityGroup = ToolCapabilityGroup.EDIT,
            iconKey = ToolIconKey.FLATTEN,
            searchKeywords = listOf("flatten", "flatten pdf", "lock forms", "merge layers", "static pdf"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 10, acceptedTypes = setOf(DocumentType.PDF)),
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.FREE
        ),

        // ================= F. SECURITY AND DOCUMENT MANAGEMENT =================
        ToolDefinition(
            id = TOOL_UNLOCK_PDF,
            displayName = "Unlock PDF",
            shortDescription = "Remove password encryption and restrictions using the authorized document password.",
            category = ToolCategory.PROTECT,
            capabilityGroup = ToolCapabilityGroup.PROTECT,
            iconKey = ToolIconKey.UNLOCK,
            searchKeywords = listOf("unlock", "unlock pdf", "decrypt", "remove password", "unprotect"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 5, acceptedTypes = setOf(DocumentType.PDF)),
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.FREE
        ),
        ToolDefinition(
            id = TOOL_PROTECT_PDF,
            displayName = "Protect PDF",
            shortDescription = "Encrypt sensitive documents with strong AES password and permission locks.",
            category = ToolCategory.PROTECT,
            capabilityGroup = ToolCapabilityGroup.PROTECT,
            iconKey = ToolIconKey.PROTECT,
            searchKeywords = listOf("protect", "encrypt", "password", "lock", "security", "permissions"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 5, acceptedTypes = setOf(DocumentType.PDF)),
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.FREE
        ),
        ToolDefinition(
            id = TOOL_SIGN_PDF,
            displayName = "Sign PDF",
            shortDescription = "Apply visual handwritten signatures or cryptographic digital certificates to PDFs.",
            category = ToolCategory.PROTECT,
            capabilityGroup = ToolCapabilityGroup.PROTECT,
            iconKey = ToolIconKey.SIGN,
            searchKeywords = listOf("sign", "sign pdf", "signature", "esign", "certificate", "autograph"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 1, acceptedTypes = setOf(DocumentType.PDF)),
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.FREE
        ),
        ToolDefinition(
            id = TOOL_REDACT_PDF,
            displayName = "Redact PDF",
            shortDescription = "Permanently scrub confidential text and visual regions from underlying PDF streams.",
            category = ToolCategory.PROTECT,
            capabilityGroup = ToolCapabilityGroup.PROTECT,
            iconKey = ToolIconKey.REDACT,
            searchKeywords = listOf("redact", "redact pdf", "sanitize", "privacy", "remove", "censor", "scrub"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 5, acceptedTypes = setOf(DocumentType.PDF)),
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.PRO
        ),
        ToolDefinition(
            id = TOOL_COMPARE_PDF,
            displayName = "Compare PDF",
            shortDescription = "Analyze two document revisions side-by-side to highlight textual and visual changes.",
            category = ToolCategory.PROTECT,
            capabilityGroup = ToolCapabilityGroup.PROTECT,
            iconKey = ToolIconKey.COMPARE,
            searchKeywords = listOf("compare", "compare pdf", "diff", "revisions", "redline", "changes"),
            inputRequirements = ToolInputSpec(minFiles = 2, maxFiles = 2, acceptedTypes = setOf(DocumentType.PDF)),
            executionMode = ExecutionMode.HYBRID,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.PRO
        ),
        ToolDefinition(
            id = TOOL_REMOVE_METADATA,
            displayName = "Remove Metadata",
            shortDescription = "Strip hidden author fields, XMP history, producer tags, and embedded properties.",
            category = ToolCategory.PROTECT,
            capabilityGroup = ToolCapabilityGroup.PROTECT,
            iconKey = ToolIconKey.METADATA,
            searchKeywords = listOf("remove metadata", "metadata", "sanitize", "exif", "xmp", "author", "privacy"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 20, acceptedTypes = setOf(DocumentType.PDF)),
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.FREE
        ),

        // ================= G. AI AND INTELLIGENT DOCUMENT TOOLS =================
        ToolDefinition(
            id = TOOL_PDF_SUMMARIZER,
            displayName = "AI PDF Summarizer",
            shortDescription = "Distill long briefs, papers, and contracts into structured executive takeaways.",
            category = ToolCategory.UNDERSTAND,
            capabilityGroup = ToolCapabilityGroup.UNDERSTAND,
            iconKey = ToolIconKey.SUMMARIZE,
            searchKeywords = listOf("summarize", "summarizer", "summary", "ai", "brief", "digest", "key points", "understand"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 3, acceptedTypes = setOf(DocumentType.PDF)),
            executionMode = ExecutionMode.CLOUD,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.PRO
        ),
        ToolDefinition(
            id = TOOL_TRANSLATE_PDF,
            displayName = "Translate PDF",
            shortDescription = "Translate multi-page PDF documents across languages while preserving section context.",
            category = ToolCategory.UNDERSTAND,
            capabilityGroup = ToolCapabilityGroup.UNDERSTAND,
            iconKey = ToolIconKey.TRANSLATE,
            searchKeywords = listOf("translate", "translate pdf", "language", "localization", "bilingual"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 3, acceptedTypes = setOf(DocumentType.PDF)),
            executionMode = ExecutionMode.CLOUD,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.PRO
        ),
        ToolDefinition(
            id = TOOL_DOCUMENT_QA,
            displayName = "PDF Question Answering",
            shortDescription = "Ask targeted questions across pages with page-cited answers.",
            category = ToolCategory.UNDERSTAND,
            capabilityGroup = ToolCapabilityGroup.UNDERSTAND,
            iconKey = ToolIconKey.ASK_DOCUMENT,
            searchKeywords = listOf("qa", "question", "question answering", "ask", "citation", "chat"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 5, acceptedTypes = setOf(DocumentType.PDF)),
            executionMode = ExecutionMode.CLOUD,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.PRO
        ),
        ToolDefinition(
            id = TOOL_EXTRACT_TEXT,
            displayName = "Extract Text",
            shortDescription = "Pull clean, structured text passages and headings from PDF documents.",
            category = ToolCategory.UNDERSTAND,
            capabilityGroup = ToolCapabilityGroup.UNDERSTAND,
            iconKey = ToolIconKey.EXTRACT_TEXT,
            searchKeywords = listOf("extract text", "text extraction", "copy text", "parse text"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 10, acceptedTypes = setOf(DocumentType.PDF)),
            outputFormat = DocumentType.UNKNOWN,
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.FREE
        ),
        ToolDefinition(
            id = TOOL_EXTRACT_TABLES,
            displayName = "Extract Tables",
            shortDescription = "Detect and export financial and technical tables into structured rows and columns.",
            category = ToolCategory.UNDERSTAND,
            capabilityGroup = ToolCapabilityGroup.UNDERSTAND,
            iconKey = ToolIconKey.EXTRACT_TABLES,
            searchKeywords = listOf("extract tables", "tables", "csv", "grid", "financial tables"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 5, acceptedTypes = setOf(DocumentType.PDF)),
            outputFormat = DocumentType.OFFICE,
            executionMode = ExecutionMode.HYBRID,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.PRO
        ),
        ToolDefinition(
            id = TOOL_STRUCTURED_DATA,
            displayName = "Structured Data Extraction",
            shortDescription = "Extract invoices, receipts, and contract fields into validated JSON schemas.",
            category = ToolCategory.UNDERSTAND,
            capabilityGroup = ToolCapabilityGroup.UNDERSTAND,
            iconKey = ToolIconKey.STRUCTURED_DATA,
            searchKeywords = listOf("structured data", "json", "invoice", "receipt", "fields", "schema", "parser"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 10, acceptedTypes = setOf(DocumentType.PDF)),
            outputFormat = DocumentType.UNKNOWN,
            executionMode = ExecutionMode.CLOUD,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.PRO
        ),
        ToolDefinition(
            id = TOOL_SMART_SPLIT,
            displayName = "Smart Split",
            shortDescription = "Automatically split multi-document bundles by detected chapter headings or invoice boundaries.",
            category = ToolCategory.UNDERSTAND,
            capabilityGroup = ToolCapabilityGroup.UNDERSTAND,
            iconKey = ToolIconKey.SMART_SPLIT,
            searchKeywords = listOf("smart split", "auto split", "chapter split", "bookmark split", "ai split"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 3, acceptedTypes = setOf(DocumentType.PDF)),
            executionMode = ExecutionMode.HYBRID,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.PRO
        ),
        ToolDefinition(
            id = TOOL_SMART_REDACT,
            displayName = "Smart Redact",
            shortDescription = "Detect PII patterns (emails, SSNs, phone numbers, account IDs) for assisted redaction.",
            category = ToolCategory.UNDERSTAND,
            capabilityGroup = ToolCapabilityGroup.UNDERSTAND,
            iconKey = ToolIconKey.SMART_REDACT,
            searchKeywords = listOf("smart redact", "pii", "auto redact", "sensitive data", "compliance"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 5, acceptedTypes = setOf(DocumentType.PDF)),
            executionMode = ExecutionMode.HYBRID,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.PRO
        ),

        // ================= H. AUTOMATION =================
        ToolDefinition(
            id = TOOL_WORKFLOW_BUILDER,
            displayName = "Workflow Builder",
            shortDescription = "Chain multiple PDF operations into a deterministic multi-step pipeline.",
            category = ToolCategory.AUTOMATION,
            capabilityGroup = ToolCapabilityGroup.AUTOMATION,
            iconKey = ToolIconKey.WORKFLOW_CHAIN,
            searchKeywords = listOf("workflow builder", "pipeline", "chain", "automate", "sequence"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 20, acceptedTypes = setOf(DocumentType.PDF)),
            executionMode = ExecutionMode.HYBRID,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.FREE,
            supportsWorkflowChaining = false
        ),
        ToolDefinition(
            id = TOOL_REUSABLE_WORKFLOWS,
            displayName = "Reusable Workflows",
            shortDescription = "Save, parameterize, and replay custom document pipelines with one tap.",
            category = ToolCategory.AUTOMATION,
            capabilityGroup = ToolCapabilityGroup.AUTOMATION,
            iconKey = ToolIconKey.WORKFLOW_CHAIN,
            searchKeywords = listOf("reusable workflows", "saved workflows", "blueprints", "macros"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 20, acceptedTypes = setOf(DocumentType.PDF)),
            executionMode = ExecutionMode.HYBRID,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.FREE,
            supportsWorkflowChaining = false
        ),
        ToolDefinition(
            id = TOOL_BATCH_PROCESSING,
            displayName = "Batch Processing",
            shortDescription = "Run a selected operation or workflow across dozens of PDF files in parallel.",
            category = ToolCategory.AUTOMATION,
            capabilityGroup = ToolCapabilityGroup.AUTOMATION,
            iconKey = ToolIconKey.BATCH,
            searchKeywords = listOf("batch", "batch processing", "bulk", "multiple files", "queue"),
            inputRequirements = ToolInputSpec(minFiles = 2, maxFiles = 100, acceptedTypes = setOf(DocumentType.PDF)),
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.PRO,
            supportsWorkflowChaining = false
        ),
        ToolDefinition(
            id = TOOL_WORKFLOW_TEMPLATES,
            displayName = "Workflow Templates",
            shortDescription = "Start from curated presets for legal packets, archival compression, and report distribution.",
            category = ToolCategory.AUTOMATION,
            capabilityGroup = ToolCapabilityGroup.AUTOMATION,
            iconKey = ToolIconKey.TEMPLATES,
            searchKeywords = listOf("workflow templates", "templates", "presets", "recipes", "automation"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 20, acceptedTypes = setOf(DocumentType.PDF)),
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.FREE,
            supportsWorkflowChaining = false
        ),
        ToolDefinition(
            id = TOOL_WORKFLOW_HISTORY,
            displayName = "Workflow History",
            shortDescription = "Audit past pipeline runs, verification summaries, and output artifacts.",
            category = ToolCategory.AUTOMATION,
            capabilityGroup = ToolCapabilityGroup.AUTOMATION,
            iconKey = ToolIconKey.HISTORY,
            searchKeywords = listOf("workflow history", "audit log", "job history", "runs"),
            inputRequirements = ToolInputSpec(minFiles = 1, maxFiles = 1, acceptedTypes = setOf(DocumentType.PDF)),
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.PLANNED,
            supportedPlatforms = emptySet(),
            tier = ToolTier.FREE,
            supportsWorkflowChaining = false
        )
    )
}
