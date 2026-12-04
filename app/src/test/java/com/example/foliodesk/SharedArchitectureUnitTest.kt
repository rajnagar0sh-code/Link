package com.example.foliodesk

import com.example.foliodesk.core.shared.backend.BackendEnvironmentConfig
import com.example.foliodesk.core.shared.backend.BackendResult
import com.example.foliodesk.core.shared.backend.EnvironmentTier
import com.example.foliodesk.core.shared.backend.UnconfiguredBackendGateway
import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.domain.model.DocumentMetadata
import com.example.foliodesk.core.shared.domain.model.DocumentSource
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.model.ExecutionMode
import com.example.foliodesk.core.shared.domain.model.ToolAvailability
import com.example.foliodesk.core.shared.domain.model.ToolCapabilityGroup
import com.example.foliodesk.core.shared.domain.model.ToolCategory
import com.example.foliodesk.core.shared.domain.model.ToolDefinition
import com.example.foliodesk.core.shared.domain.model.ToolIconKey
import com.example.foliodesk.core.shared.domain.model.ToolInputSpec
import com.example.foliodesk.core.shared.domain.model.WorkflowDefinition
import com.example.foliodesk.core.shared.domain.model.WorkflowStep
import com.example.foliodesk.core.shared.domain.registry.DefaultToolRegistry
import com.example.foliodesk.core.shared.domain.registry.Phase1ToolCatalog
import com.example.foliodesk.core.shared.domain.validation.DocumentValidator
import com.example.foliodesk.core.shared.domain.validation.ValidationErrorCode
import com.example.foliodesk.core.shared.domain.validation.ValidationResult
import com.example.foliodesk.core.shared.processing.DefaultProcessingEngine
import com.example.foliodesk.core.shared.processing.EmptyLocalProcessingProvider
import com.example.foliodesk.core.shared.processing.LocalProcessingProvider
import com.example.foliodesk.core.shared.processing.OutputVerificationResult
import com.example.foliodesk.core.shared.processing.OutputVerificationSpec
import com.example.foliodesk.core.shared.processing.OutputVerifier
import com.example.foliodesk.core.shared.processing.PdfOperation
import com.example.foliodesk.core.shared.processing.ProcessingError
import com.example.foliodesk.core.shared.processing.ProcessingJob
import com.example.foliodesk.core.shared.processing.ProcessingProgress
import com.example.foliodesk.core.shared.processing.ProcessingRequest
import com.example.foliodesk.core.shared.processing.ProcessingResult
import com.example.foliodesk.core.shared.processing.ProcessingState
import com.example.foliodesk.core.shared.processing.RawOperationOutput
import com.example.foliodesk.core.shared.processing.UnconfiguredCloudProcessingProvider
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.core.shared.repository.ProcessingJobRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedArchitectureUnitTest {

    private val noOpLogger = object : DiagnosticLogger {
        override fun info(tag: String, message: String) = Unit
        override fun warn(tag: String, message: String) = Unit
        override fun error(tag: String, message: String) = Unit
    }

    private class InMemoryJobRepository : ProcessingJobRepository {
        val stateHistory = mutableListOf<ProcessingState>()
        private val jobsMap = LinkedHashMap<String, ProcessingJob>()
        private val flow = MutableStateFlow<List<ProcessingJob>>(emptyList())

        override fun observeJobs(): Flow<List<ProcessingJob>> = flow.asStateFlow()
        override suspend fun getJob(jobId: String): ProcessingJob? = jobsMap[jobId]
        override suspend fun upsertJob(job: ProcessingJob) {
            stateHistory.add(job.state)
            jobsMap[job.jobId] = job
            flow.value = jobsMap.values.toList()
        }

        override suspend fun clearTerminalJobs() {
            jobsMap.entries.removeIf { it.value.state.isTerminal }
            flow.value = jobsMap.values.toList()
        }
    }

    private fun samplePdf(id: String = "doc-1"): DocumentItem = DocumentItem(
        id = id,
        uriReference = "content://com.android.providers.downloads/document/$id",
        metadata = DocumentMetadata(
            fileName = "quarterly_brief_$id.pdf",
            sizeBytes = 48_000L,
            mimeType = "application/pdf",
            type = DocumentType.PDF,
            lastModifiedEpochMs = 1_700_000_000_000L
        ),
        source = DocumentSource.LOCAL_SAF
    )

    @Test
    fun `tool registry supports search across sample tools and dynamic expansion`() {
        val registry = DefaultToolRegistry()

        assertTrue(registry.search("merge").any { it.id == Phase1ToolCatalog.TOOL_MERGE_PDF })
        assertTrue(registry.search("compress").any { it.id == Phase1ToolCatalog.TOOL_COMPRESS_PDF })
        assertTrue(registry.search("ocr").any { it.id == Phase1ToolCatalog.TOOL_OCR_PDF })
        assertTrue(registry.search("summarizer").any { it.id == Phase1ToolCatalog.TOOL_PDF_SUMMARIZER })

        // Dynamically register a new future tool without changing any UI code
        val signTool = ToolDefinition(
            id = "tool.protect.sign_pdf",
            displayName = "Sign PDF",
            shortDescription = "Apply cryptographic digital signatures.",
            category = ToolCategory.PROTECT,
            capabilityGroup = ToolCapabilityGroup.PROTECT,
            iconKey = ToolIconKey.SIGN,
            searchKeywords = listOf("sign", "signature", "esign"),
            inputRequirements = ToolInputSpec(),
            executionMode = ExecutionMode.LOCAL,
            availability = ToolAvailability.PLANNED
        )
        registry.register(signTool)

        assertEquals(signTool, registry.getById("tool.protect.sign_pdf"))
        assertTrue(registry.search("esign").any { it.id == "tool.protect.sign_pdf" })
        assertTrue(registry.getByCategory(ToolCategory.PROTECT).any { it.id == "tool.protect.sign_pdf" })
    }

    @Test
    fun `document validator accepts valid PDF header and rejects invalid or unsafe candidates`() {
        val validHeader = "%PDF-1.7\n1 0 obj".toByteArray()
        assertTrue(DocumentValidator.hasValidPdfHeader(validHeader))

        val validResult = DocumentValidator.validatePdfCandidate(
            uriString = "content://provider/doc/1",
            fileName = "contract.pdf",
            sizeBytes = 2048L,
            leadingBytes = validHeader
        )
        assertEquals(ValidationResult.Valid, validResult)

        // Invalid header (e.g., plain text or corrupted file renamed to .pdf)
        val corruptResult = DocumentValidator.validatePdfCandidate(
            uriString = "content://provider/doc/2",
            fileName = "fake.pdf",
            sizeBytes = 128L,
            leadingBytes = "<html>not a pdf</html>".toByteArray()
        )
        assertTrue(corruptResult is ValidationResult.Invalid)
        assertEquals(ValidationErrorCode.INVALID_PDF_HEADER, (corruptResult as ValidationResult.Invalid).code)

        // Unsafe URI scheme
        val unsafeScheme = DocumentValidator.validateUriScheme("javascript://evil")
        assertTrue(unsafeScheme is ValidationResult.Invalid)
        assertEquals(ValidationErrorCode.UNSAFE_URI_SCHEME, (unsafeScheme as ValidationResult.Invalid).code)

        // Empty file
        val emptyFile = DocumentValidator.validatePdfCandidate(
            uriString = "content://provider/doc/3",
            fileName = "empty.pdf",
            sizeBytes = 0L,
            leadingBytes = ByteArray(0)
        )
        assertTrue(emptyFile is ValidationResult.Invalid)
        assertEquals(ValidationErrorCode.EMPTY_FILE, (emptyFile as ValidationResult.Invalid).code)
    }

    @Test
    fun `processing engine reports phase deferred honestly for unimplemented tools`() = runTest {
        val registry = DefaultToolRegistry()
        val jobRepo = InMemoryJobRepository()
        val engine = DefaultProcessingEngine(
            toolRegistry = registry,
            localProvider = EmptyLocalProcessingProvider(),
            cloudProvider = UnconfiguredCloudProcessingProvider(),
            outputVerifier = object : OutputVerifier {
                override suspend fun verify(outputUriReference: String, spec: OutputVerificationSpec) =
                    OutputVerificationResult.VerificationFailed("No output")
            },
            jobRepository = jobRepo,
            logger = noOpLogger
        )

        val request = ProcessingRequest(
            requestId = "job-deferred-1",
            toolId = Phase1ToolCatalog.TOOL_MERGE_PDF,
            inputs = listOf(samplePdf("a"), samplePdf("b")),
            createdEpochMs = 1_000L
        )
        val result = engine.submit(request)

        assertTrue(result is ProcessingResult.Failure)
        assertTrue((result as ProcessingResult.Failure).error is ProcessingError.NotImplementedInPhase)
        assertEquals(
            listOf(ProcessingState.QUEUED, ProcessingState.VALIDATING, ProcessingState.FAILED),
            jobRepo.stateHistory
        )
    }

    @Test
    fun `processing engine refuses to mark COMPLETED if output verification fails`() = runTest {
        val registry = DefaultToolRegistry()
        val jobRepo = InMemoryJobRepository()
        val fakeMergeOp = object : PdfOperation {
            override val toolId = Phase1ToolCatalog.TOOL_MERGE_PDF
            override val supportedExecutionModes = setOf(ExecutionMode.LOCAL)
            override suspend fun execute(
                request: ProcessingRequest,
                onProgress: suspend (ProcessingProgress) -> Unit
            ): RawOperationOutput {
                onProgress(ProcessingProgress(0.5f, "Merging pages"))
                return RawOperationOutput.Produced(listOf("file:///tmp/unreadable_output.pdf"))
            }
        }
        val localProvider = object : LocalProcessingProvider {
            override fun supports(toolId: String) = toolId == fakeMergeOp.toolId
            override fun getOperation(toolId: String) = if (toolId == fakeMergeOp.toolId) fakeMergeOp else null
        }

        val failingVerifier = object : OutputVerifier {
            override suspend fun verify(outputUriReference: String, spec: OutputVerificationSpec) =
                OutputVerificationResult.VerificationFailed("Output PDF failed header check")
        }

        val engine = DefaultProcessingEngine(
            toolRegistry = registry,
            localProvider = localProvider,
            cloudProvider = UnconfiguredCloudProcessingProvider(),
            outputVerifier = failingVerifier,
            jobRepository = jobRepo,
            logger = noOpLogger
        )

        val result = engine.submit(
            ProcessingRequest(
                requestId = "job-verify-fail",
                toolId = Phase1ToolCatalog.TOOL_MERGE_PDF,
                inputs = listOf(samplePdf("1"), samplePdf("2")),
                createdEpochMs = 1_000L
            )
        )

        assertTrue(result is ProcessingResult.Failure)
        assertTrue((result as ProcessingResult.Failure).error is ProcessingError.OutputVerificationFailed)
        assertFalse(jobRepo.stateHistory.contains(ProcessingState.COMPLETED))
        assertTrue(jobRepo.stateHistory.contains(ProcessingState.VERIFYING))
    }

    @Test
    fun `processing engine transitions through VERIFYING to COMPLETED when output verifies`() = runTest {
        val registry = DefaultToolRegistry()
        val jobRepo = InMemoryJobRepository()
        val fakeMergeOp = object : PdfOperation {
            override val toolId = Phase1ToolCatalog.TOOL_MERGE_PDF
            override val supportedExecutionModes = setOf(ExecutionMode.LOCAL)
            override suspend fun execute(
                request: ProcessingRequest,
                onProgress: suspend (ProcessingProgress) -> Unit
            ): RawOperationOutput = RawOperationOutput.Produced(listOf("file:///tmp/merged.pdf"))
        }
        val localProvider = object : LocalProcessingProvider {
            override fun supports(toolId: String) = toolId == fakeMergeOp.toolId
            override fun getOperation(toolId: String) = if (toolId == fakeMergeOp.toolId) fakeMergeOp else null
        }
        val passingVerifier = object : OutputVerifier {
            override suspend fun verify(outputUriReference: String, spec: OutputVerificationSpec) =
                OutputVerificationResult.Verified(outputUriReference, outputBytes = 102_400L, verifiedPageCount = 6)
        }

        val engine = DefaultProcessingEngine(
            toolRegistry = registry,
            localProvider = localProvider,
            cloudProvider = UnconfiguredCloudProcessingProvider(),
            outputVerifier = passingVerifier,
            jobRepository = jobRepo,
            logger = noOpLogger
        )

        val result = engine.submit(
            ProcessingRequest(
                requestId = "job-verify-pass",
                toolId = Phase1ToolCatalog.TOOL_MERGE_PDF,
                inputs = listOf(samplePdf("1"), samplePdf("2")),
                createdEpochMs = 1_000L
            )
        )

        assertTrue(result is ProcessingResult.Success)
        val success = result as ProcessingResult.Success
        assertEquals(102_400L, success.verifiedBytes)
        assertEquals(6, success.verifiedPageCount)
        assertEquals(
            listOf(
                ProcessingState.QUEUED,
                ProcessingState.VALIDATING,
                ProcessingState.PROCESSING,
                ProcessingState.VERIFYING,
                ProcessingState.COMPLETED
            ),
            jobRepo.stateHistory
        )
    }

    @Test
    fun `workflow validation enforces registered chainable tools`() {
        val registry = DefaultToolRegistry()
        val validWorkflow = WorkflowDefinition(
            id = "wf-1",
            name = "Client Pack",
            description = "Merge and compress",
            steps = listOf(
                WorkflowStep(0, Phase1ToolCatalog.TOOL_MERGE_PDF),
                WorkflowStep(1, Phase1ToolCatalog.TOOL_COMPRESS_PDF)
            ),
            createdEpochMs = 1L,
            updatedEpochMs = 1L
        )
        assertEquals(ValidationResult.Valid, DocumentValidator.validateWorkflow(validWorkflow, registry))

        val unknownToolWorkflow = validWorkflow.copy(
            steps = listOf(WorkflowStep(0, "tool.unknown.fake"))
        )
        val invalid = DocumentValidator.validateWorkflow(unknownToolWorkflow, registry)
        assertTrue(invalid is ValidationResult.Invalid)
        assertEquals(ValidationErrorCode.UNKNOWN_TOOL_REFERENCE, (invalid as ValidationResult.Invalid).code)
    }

    @Test
    fun `unconfigured backend gateway honestly reports NotConfigured without faking cloud success`() = runTest {
        val gateway = UnconfiguredBackendGateway(
            BackendEnvironmentConfig(tier = EnvironmentTier.STAGING, isProvisioned = false)
        )
        assertEquals(EnvironmentTier.STAGING, gateway.config.tier)
        assertTrue(gateway.auth.getCurrentSession() is BackendResult.NotConfigured)
        assertTrue(gateway.documentSync.pullRecentMetadata() is BackendResult.NotConfigured)
        assertTrue(gateway.aiOperations.requestDocumentAnalysis("j1", "summarize") is BackendResult.NotConfigured)
    }

    @Test
    fun `page range parser and split planner reject invalid or overlapping ranges and compute exact counts`() {
        val valid = com.example.foliodesk.core.shared.processing.PageRangeParser.parse("1-2, 4, 5-6", totalPages = 6)
        assertTrue(valid is com.example.foliodesk.core.shared.processing.PageRangeParseResult.Parsed)
        assertEquals(3, (valid as com.example.foliodesk.core.shared.processing.PageRangeParseResult.Parsed).ranges.size)

        val overlap = com.example.foliodesk.core.shared.processing.PageRangeParser.parse("1-3, 3-5", totalPages = 6, allowOverlapping = false)
        assertTrue(overlap is com.example.foliodesk.core.shared.processing.PageRangeParseResult.Invalid)

        val outOfBounds = com.example.foliodesk.core.shared.processing.PageRangeParser.parse("1-8", totalPages = 6)
        assertTrue(outOfBounds is com.example.foliodesk.core.shared.processing.PageRangeParseResult.Invalid)

        val plan = com.example.foliodesk.core.shared.processing.SplitOutputPlanner.plan(
            com.example.foliodesk.core.shared.processing.SplitMode.AtPositions(setOf(2, 4)),
            totalPages = 6
        )
        assertTrue(plan is com.example.foliodesk.core.shared.processing.SplitPlanResult.Planned)
        assertEquals(3, (plan as com.example.foliodesk.core.shared.processing.SplitPlanResult.Planned).parts.size)
    }

    @Test
    fun `all 15 implemented operations plus viewer are registered as AVAILABLE and 37 future tools remain PLANNED`() {
        val registry = DefaultToolRegistry()
        val allTools = registry.getAll()
        assertEquals(53, allTools.size)
        assertEquals("Tool IDs must be unique", 53, allTools.map { it.id }.toSet().size)

        val availableTools = allTools.filter { it.availability == ToolAvailability.AVAILABLE }
        val plannedTools = allTools.filter { it.availability == ToolAvailability.PLANNED }
        assertEquals(16, availableTools.size)
        assertEquals(37, plannedTools.size)

        val phase3AvailableIds = listOf(
            Phase1ToolCatalog.TOOL_PDF_VIEWER,
            Phase1ToolCatalog.TOOL_MERGE_PDF,
            Phase1ToolCatalog.TOOL_SPLIT_PDF,
            Phase1ToolCatalog.TOOL_REMOVE_PAGES,
            Phase1ToolCatalog.TOOL_EXTRACT_PAGES,
            Phase1ToolCatalog.TOOL_ORGANIZE_PAGES,
            Phase1ToolCatalog.TOOL_ROTATE_PDF,
            Phase1ToolCatalog.TOOL_COMPRESS_PDF,
            Phase1ToolCatalog.TOOL_OCR_PDF,
            Phase1ToolCatalog.TOOL_JPG_TO_PDF,
            Phase1ToolCatalog.TOOL_PNG_TO_PDF,
            Phase1ToolCatalog.TOOL_PDF_TO_JPG,
            Phase1ToolCatalog.TOOL_PDF_TO_PNG,
            Phase1ToolCatalog.TOOL_PDF_TO_TXT,
            Phase1ToolCatalog.TOOL_TXT_TO_PDF,
            Phase1ToolCatalog.TOOL_HTML_TO_PDF
        )
        for (id in phase3AvailableIds) {
            val tool = registry.getById(id)
            assertTrue("Missing $id", tool != null)
            assertEquals("$id should be AVAILABLE", ToolAvailability.AVAILABLE, tool?.availability)
            assertEquals(
                setOf(com.example.foliodesk.core.shared.domain.model.PlatformTarget.ANDROID),
                tool?.supportedPlatforms
            )
        }

        // All PLANNED tools must have empty supportedPlatforms (honest platform representation)
        for (planned in plannedTools) {
            assertTrue(
                "${planned.id} is PLANNED so supportedPlatforms must be empty",
                planned.supportedPlatforms.isEmpty()
            )
        }

        // All 7 categories must have registered tools
        for (cat in ToolCategory.entries) {
            assertTrue("Category $cat should not be empty", registry.getByCategory(cat).isNotEmpty())
        }

        // Verify newly added tools across all product groups are searchable
        assertTrue(registry.search("repair").any { it.id == Phase1ToolCatalog.TOOL_REPAIR_PDF })
        assertTrue(registry.search("pdf/a").any { it.id == Phase1ToolCatalog.TOOL_PDF_TO_PDFA })
        assertTrue(registry.search("powerpoint").any { it.id == Phase1ToolCatalog.TOOL_POWERPOINT_TO_PDF })
        assertTrue(registry.search("page numbers").any { it.id == Phase1ToolCatalog.TOOL_PAGE_NUMBERS })
        assertTrue(registry.search("redact").any { it.id == Phase1ToolCatalog.TOOL_REDACT_PDF })
        assertTrue(registry.search("compare").any { it.id == Phase1ToolCatalog.TOOL_COMPARE_PDF })
        assertTrue(registry.search("structured").any { it.id == Phase1ToolCatalog.TOOL_STRUCTURED_DATA })
        assertTrue(registry.search("batch").any { it.id == Phase1ToolCatalog.TOOL_BATCH_PROCESSING })
        assertTrue(registry.search("template").any { it.id == Phase1ToolCatalog.TOOL_WORKFLOW_TEMPLATES })
    }

    @Test
    fun `all AVAILABLE tools appear on top in directory, category filters, and search results`() {
        val registry = DefaultToolRegistry()

        val allTools = registry.getAll()
        val firstNonAvailableIndex = allTools.indexOfFirst { it.availability != ToolAvailability.AVAILABLE }
        assertEquals("All 16 AVAILABLE tools must appear before any PLANNED tool", 16, firstNonAvailableIndex)
        assertTrue(allTools.take(16).all { it.availability == ToolAvailability.AVAILABLE })
        assertTrue(allTools.drop(16).none { it.availability == ToolAvailability.AVAILABLE })

        for (cat in ToolCategory.entries) {
            val catTools = registry.getByCategory(cat)
            val firstPlanned = catTools.indexOfFirst { it.availability != ToolAvailability.AVAILABLE }
            if (firstPlanned >= 0) {
                assertTrue(
                    "Category $cat must list all AVAILABLE tools before PLANNED tools",
                    catTools.drop(firstPlanned).none { it.availability == ToolAvailability.AVAILABLE }
                )
            }
        }

        val searchResults = registry.search("pdf")
        val firstPlannedSearch = searchResults.indexOfFirst { it.availability != ToolAvailability.AVAILABLE }
        assertTrue("Search for 'pdf' must include AVAILABLE tools first", firstPlannedSearch > 0)
        assertTrue(
            "No AVAILABLE tool may appear after a PLANNED tool in search results",
            searchResults.drop(firstPlannedSearch).none { it.availability == ToolAvailability.AVAILABLE }
        )
    }

    @Test
    fun `greeting period covers morning, noon, afternoon, and evening accurately`() {
        for (h in 5..11) {
            assertEquals(
                "Hour $h should be MORNING",
                com.example.foliodesk.core.shared.domain.model.GreetingPeriod.MORNING,
                com.example.foliodesk.core.shared.domain.model.GreetingPeriod.forHourOfDay(h)
            )
        }
        assertEquals(
            "Hour 12 should be NOON",
            com.example.foliodesk.core.shared.domain.model.GreetingPeriod.NOON,
            com.example.foliodesk.core.shared.domain.model.GreetingPeriod.forHourOfDay(12)
        )
        for (h in 13..16) {
            assertEquals(
                "Hour $h should be AFTERNOON",
                com.example.foliodesk.core.shared.domain.model.GreetingPeriod.AFTERNOON,
                com.example.foliodesk.core.shared.domain.model.GreetingPeriod.forHourOfDay(h)
            )
        }
        for (h in 17..23) {
            assertEquals(
                "Hour $h should be EVENING",
                com.example.foliodesk.core.shared.domain.model.GreetingPeriod.EVENING,
                com.example.foliodesk.core.shared.domain.model.GreetingPeriod.forHourOfDay(h)
            )
        }
        for (h in 0..4) {
            assertEquals(
                "Hour $h should be EVENING",
                com.example.foliodesk.core.shared.domain.model.GreetingPeriod.EVENING,
                com.example.foliodesk.core.shared.domain.model.GreetingPeriod.forHourOfDay(h)
            )
        }

        // 11:58:00 -> 2 minutes (120_000 ms) until 12:00 NOON boundary
        val msToNoon = com.example.foliodesk.core.shared.domain.model.GreetingPeriod.millisUntilNextBoundary(
            hourOfDay = 11,
            minute = 58,
            second = 0
        )
        assertEquals(120_000L, msToNoon)
    }

    @Test
    fun `pdf viewport calculator computes zoom, fit width, double tap, and dynamic 2D pan bounds`() {
        val calc = com.example.foliodesk.core.shared.domain.viewer.PdfViewportCalculator
        val panZero = com.example.foliodesk.core.shared.domain.viewer.PdfPanOffset.Zero

        // At 1.0x (Fit Page), pan bounds must be 0 so page remains strictly centered
        val fitBounds = calc.calculatePanBounds(
            zoomScale = 1.0f,
            viewportWidthPx = 1080f,
            viewportHeightPx = 1600f,
            pageWidthPts = 595,
            pageHeightPts = 842
        )
        assertEquals(0f, fitBounds.maxPanX, 0.01f)
        assertEquals(0f, fitBounds.maxPanY, 0.01f)
        assertEquals(
            panZero,
            calc.clampPan(
                pan = com.example.foliodesk.core.shared.domain.viewer.PdfPanOffset(400f, -300f),
                zoomScale = 1.0f,
                viewportWidthPx = 1080f,
                viewportHeightPx = 1600f,
                pageWidthPts = 595,
                pageHeightPts = 842
            )
        )

        // At 2.0x zoom, both horizontal and vertical pan bounds must be positive and dynamic
        val zoomedBounds = calc.calculatePanBounds(
            zoomScale = 2.0f,
            viewportWidthPx = 1080f,
            viewportHeightPx = 1600f,
            pageWidthPts = 595,
            pageHeightPts = 842
        )
        assertTrue("maxPanX must be > 0 when zoomed in", zoomedBounds.maxPanX > 200f)
        assertTrue("maxPanY must be > 0 when zoomed in", zoomedBounds.maxPanY > 300f)

        // Panning within bounds is preserved; panning past edge is clamped so page never leaves screen
        val clampedEdge = calc.clampPan(
            pan = com.example.foliodesk.core.shared.domain.viewer.PdfPanOffset(9999f, -9999f),
            zoomScale = 2.0f,
            viewportWidthPx = 1080f,
            viewportHeightPx = 1600f,
            pageWidthPts = 595,
            pageHeightPts = 842
        )
        assertEquals(zoomedBounds.maxPanX, clampedEdge.x, 0.01f)
        assertEquals(-zoomedBounds.maxPanY, clampedEdge.y, 0.01f)

        // Double-tap toggles from 1.0x -> 2.0x and back to 1.0x
        val (zoomInTarget, panInTarget) = calc.computeDoubleTapTarget(
            currentZoom = 1.0f,
            tapXInViewport = 200f,
            tapYInViewport = 300f,
            viewportWidthPx = 1080f,
            viewportHeightPx = 1600f,
            pageWidthPts = 595,
            pageHeightPts = 842
        )
        assertEquals(2.0f, zoomInTarget, 0.01f)
        assertTrue(panInTarget.x > 0f)
        assertTrue(panInTarget.y > 0f)

        val (zoomOutTarget, panOutTarget) = calc.computeDoubleTapTarget(
            currentZoom = 2.0f,
            tapXInViewport = 200f,
            tapYInViewport = 300f,
            viewportWidthPx = 1080f,
            viewportHeightPx = 1600f,
            pageWidthPts = 595,
            pageHeightPts = 842
        )
        assertEquals(1.0f, zoomOutTarget, 0.01f)
        assertEquals(panZero, panOutTarget)
    }

    @Test
    fun `ocr language spec formatting, bounding box math, and spec validation work accurately`() {
        val catalog = com.example.foliodesk.core.shared.ocr.OcrLanguageCatalog
        val eng = catalog.findModel("eng")!!
        val hin = catalog.findModel("hin")!!
        val ben = catalog.findModel("ben")!!

        assertEquals(
            "eng+hin",
            catalog.formatTesseractSpec(listOf(eng, hin, eng))
        )
        assertEquals(
            "eng+ben",
            catalog.formatTesseractSpec(listOf(eng, ben))
        )
        assertEquals(
            listOf(eng, hin),
            catalog.resolveRecognitionModels(listOf("eng", "hin", "eng"))
        )
        assertEquals(
            listOf(ben),
            catalog.resolveRecognitionModels(listOf("ben"))
        )
        assertTrue(catalog.resolveRecognitionModels(listOf("unknown_code")).isEmpty())

        val boxA = com.example.foliodesk.core.shared.ocr.OcrBoundingBox.fromPixelRect(
            leftPx = 100, topPx = 200, rightPx = 300, bottomPx = 260,
            imageWidthPx = 1000, imageHeightPx = 1000
        )
        assertTrue(boxA != null && boxA.isValid)
        assertEquals(0.1f, boxA!!.left, 0.001f)
        assertEquals(0.2f, boxA.top, 0.001f)
        assertEquals(0.3f, boxA.right, 0.001f)
        assertEquals(0.26f, boxA.bottom, 0.001f)

        val boxB = com.example.foliodesk.core.shared.ocr.OcrBoundingBox(0.32f, 0.21f, 0.52f, 0.27f)
        val merged = com.example.foliodesk.core.shared.ocr.OcrBoundingBox.merge(listOf(boxA, boxB))!!
        assertEquals(0.1f, merged.left, 0.001f)
        assertEquals(0.2f, merged.top, 0.001f)
        assertEquals(0.52f, merged.right, 0.001f)
        assertEquals(0.27f, merged.bottom, 0.001f)

        // Default OcrPdfSpec is AUTO_DETECT and valid without manual codes
        val defaultAutoSpec = com.example.foliodesk.core.shared.processing.PdfOperationSpec.OcrPdfSpec()
        assertEquals(com.example.foliodesk.core.shared.ocr.OcrLanguageMode.AUTO_DETECT, defaultAutoSpec.languageMode)
        assertEquals(
            null,
            com.example.foliodesk.core.shared.processing.OperationSpecValidator.validateForSourcePageCount(
                spec = defaultAutoSpec,
                sourcePageCount = 2
            )
        )

        // Manual mode with empty language codes fails with EmptySelection
        val invalidManualEmptyLang = com.example.foliodesk.core.shared.processing.OperationSpecValidator.validateForSourcePageCount(
            spec = com.example.foliodesk.core.shared.processing.PdfOperationSpec.OcrPdfSpec(
                languageMode = com.example.foliodesk.core.shared.ocr.OcrLanguageMode.MANUAL,
                manualLanguageCodes = emptyList()
            ),
            sourcePageCount = 2
        )
        assertTrue(invalidManualEmptyLang is ProcessingError.EmptySelection)

        val invalidDpi = com.example.foliodesk.core.shared.processing.OperationSpecValidator.validateForSourcePageCount(
            spec = com.example.foliodesk.core.shared.processing.PdfOperationSpec.OcrPdfSpec(
                languageMode = com.example.foliodesk.core.shared.ocr.OcrLanguageMode.MANUAL,
                manualLanguageCodes = listOf("eng"),
                targetDpi = 40
            ),
            sourcePageCount = 2
        )
        assertTrue(invalidDpi is ProcessingError.ValidationFailed)

        val validManualOcrSpec = com.example.foliodesk.core.shared.processing.OperationSpecValidator.validateForSourcePageCount(
            spec = com.example.foliodesk.core.shared.processing.PdfOperationSpec.OcrPdfSpec(
                languageMode = com.example.foliodesk.core.shared.ocr.OcrLanguageMode.MANUAL,
                manualLanguageCodes = listOf("eng", "hin"),
                targetDpi = 220
            ),
            sourcePageCount = 2
        )
        assertEquals(null, validManualOcrSpec)
    }

    @Test
    fun `multilingual text search engine and selection helper resolve exact Unicode ranges and boxes`() {
        val box = { l: Float, t: Float, r: Float, b: Float ->
            com.example.foliodesk.core.shared.ocr.OcrBoundingBox(l, t, r, b)
        }
        val layer = com.example.foliodesk.core.shared.domain.viewer.PdfTextSelectionHelper.buildPageTextLayer(
            pageIndex = 0,
            source = com.example.foliodesk.core.shared.ocr.OcrTextSource.OCR,
            rawWords = listOf(
                "Invoice" to box(0.10f, 0.12f, 0.25f, 0.16f),
                "Summary" to box(0.27f, 0.12f, 0.45f, 0.16f),
                "हिन्दी" to box(0.10f, 0.45f, 0.24f, 0.49f),
                "दस्तावेज़" to box(0.26f, 0.45f, 0.44f, 0.49f),
                "বাংলা" to box(0.10f, 0.78f, 0.24f, 0.82f),
                "অনুসন্ধান" to box(0.26f, 0.78f, 0.48f, 0.82f)
            )
        )
        assertEquals(6, layer.words.size)
        assertEquals(3, layer.lines.size)

        // English case-insensitive search
        val engMatches = com.example.foliodesk.core.shared.domain.viewer.PdfTextSearchEngine.search(
            listOf(layer),
            "summary"
        )
        assertEquals(1, engMatches.size)
        assertEquals("Summary", engMatches.first().matchedText)
        assertEquals(1, engMatches.first().boundingBoxes.size)
        assertEquals(0.27f, engMatches.first().boundingBoxes.first().left, 0.002f)

        // Hindi (Devanagari) exact search
        val hinMatches = com.example.foliodesk.core.shared.domain.viewer.PdfTextSearchEngine.search(
            listOf(layer),
            "दस्तावेज़"
        )
        assertEquals(1, hinMatches.size)
        assertEquals("दस्तावेज़", hinMatches.first().matchedText)
        assertEquals(0.45f, hinMatches.first().primaryBoundingBox!!.top, 0.002f)

        // Bengali exact search
        val benMatches = com.example.foliodesk.core.shared.domain.viewer.PdfTextSearchEngine.search(
            listOf(layer),
            "অনুসন্ধান"
        )
        assertEquals(1, benMatches.size)
        assertEquals("অনুসন্ধান", benMatches.first().matchedText)
        assertEquals(0.78f, benMatches.first().primaryBoundingBox!!.top, 0.002f)

        // Multi-line search spans line 0 ("Summary") into line 1 ("हिन्दी") -> produces 2 line boxes
        val multiLineMatches = com.example.foliodesk.core.shared.domain.viewer.PdfTextSearchEngine.search(
            listOf(layer),
            "Summary\nहिन्दी"
        )
        assertEquals(1, multiLineMatches.size)
        assertEquals(2, multiLineMatches.first().boundingBoxes.size)

        // Text block grouping separates widely spaced paragraphs cleanly for native TextView selection
        assertEquals(3, layer.blocks.size)
        assertEquals("Invoice Summary", layer.blocks[0].text)
        assertEquals("हिन्दी दस्तावेज़", layer.blocks[1].text)
        assertEquals("বাংলা অনুসন্ধান", layer.blocks[2].text)
        assertEquals("हिन्दी", layer.words[2].text)
    }

    @Test
    fun `viewport calculator focuses off-center bounding box and maps viewport coordinates inversely`() {
        val calc = com.example.foliodesk.core.shared.domain.viewer.PdfViewportCalculator
        val lowerRightBox = com.example.foliodesk.core.shared.ocr.OcrBoundingBox(
            left = 0.65f, top = 0.78f, right = 0.88f, bottom = 0.83f
        )
        val (zoom, pan) = calc.computeFocusTargetForBox(
            targetBox = lowerRightBox,
            currentZoom = 1.0f,
            viewportWidthPx = 1080f,
            viewportHeightPx = 1600f,
            pageWidthPts = 595,
            pageHeightPts = 842
        )
        assertTrue("Focus zoom must magnify readable region", zoom >= 1.85f)
        assertTrue("Lower-page box must shift pan Y negative (scroll down)", pan.y < -100f)
        assertTrue("Right-side box must shift pan X negative (scroll right)", pan.x < -50f)

        // Inverse mapping: center of viewport after focusing should map near lowerRightBox center
        val mapped = calc.viewportPointToNormalizedPage(
            viewportX = 540f,
            viewportY = 800f,
            zoomScale = zoom,
            panOffset = pan,
            viewportWidthPx = 1080f,
            viewportHeightPx = 1600f,
            pageWidthPts = 595,
            pageHeightPts = 842
        )
        assertTrue(mapped != null)
        assertTrue("Mapped X should be near target right half", mapped!!.first > 0.55f)
        assertTrue("Mapped Y should be near target lower half", mapped.second > 0.65f)
    }
}
