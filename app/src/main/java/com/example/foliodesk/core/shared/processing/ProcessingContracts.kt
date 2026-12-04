package com.example.foliodesk.core.shared.processing

import com.example.foliodesk.core.shared.domain.model.ExecutionMode
import com.example.foliodesk.core.shared.domain.registry.ToolRegistry
import com.example.foliodesk.core.shared.domain.validation.DocumentValidator
import com.example.foliodesk.core.shared.domain.validation.ValidationResult
import com.example.foliodesk.core.shared.ocr.OcrJobSummary
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.core.shared.repository.ProcessingJobRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Pure Kotlin processing architecture interfaces and dispatcher.
 * Guarantees:
 * - Real cancellation & duplicate-tap protection.
 * - Mandatory post-execution output verification (existence, readability, page counts, rotations, dimensions).
 * - Cleanup of incomplete/failed output artifacts.
 */
data class ProducedArtifactCandidate(
    val uriReference: String,
    val fileName: String,
    val extension: String = fileName.substringAfterLast('.', "pdf").lowercase(),
    val format: ArtifactFormat = ArtifactFormat.fromExtensionOrMime(extension, null),
    val mimeType: String = format.mimeType,
    val pageNumber: Int? = null,
    val sourceDocumentUri: String? = null,
    val createdEpochMs: Long = System.currentTimeMillis()
)

sealed interface RawOperationOutput {
    data class Produced(
        val outputUriReferences: List<String>,
        val candidates: List<ProducedArtifactCandidate> = outputUriReferences.mapIndexed { idx, uri ->
            ProducedArtifactCandidate(uriReference = uri, fileName = "output_${idx + 1}.pdf")
        },
        val resolvedVerificationSpec: OutputVerificationSpec? = null,
        val compressionSummary: CompressionSummary? = null,
        val ocrSummary: OcrJobSummary? = null,
        val conversionSummary: ConversionSummary? = null,
        val cleanupOnVerificationFailure: (suspend () -> Unit)? = null
    ) : RawOperationOutput

    data class Failed(val error: ProcessingError) : RawOperationOutput
}

/**
 * Generic offline/hybrid document operation contract shared across PDF tools and multi-format converters.
 */
interface DocumentOperation {
    val toolId: String
    val supportedExecutionModes: Set<ExecutionMode>

    suspend fun execute(
        request: ProcessingRequest,
        onProgress: suspend (ProcessingProgress) -> Unit
    ): RawOperationOutput
}

interface PdfOperation : DocumentOperation

interface OutputVerifier {
    suspend fun verify(
        outputUriReference: String,
        spec: OutputVerificationSpec
    ): OutputVerificationResult

    suspend fun verifyArtifact(
        outputUriReference: String,
        spec: OutputVerificationSpec,
        expectedCheck: ExpectedOutputCheck?
    ): OutputVerificationResult = verify(outputUriReference, spec)

    suspend fun verifyCandidate(
        candidate: ProducedArtifactCandidate,
        spec: OutputVerificationSpec,
        expectedCheck: ExpectedOutputCheck?
    ): OutputVerificationResult = verifyArtifact(candidate.uriReference, spec, expectedCheck)
}

interface LocalProcessingProvider {
    fun supports(toolId: String): Boolean
    fun getOperation(toolId: String): PdfOperation?
}

interface CloudProcessingProvider {
    val isConfigured: Boolean
    fun supports(toolId: String): Boolean
    fun getOperation(toolId: String): PdfOperation?
}

interface ProcessingEngine {
    fun observeJobs(): Flow<List<ProcessingJob>>
    suspend fun submit(request: ProcessingRequest): ProcessingResult
    suspend fun cancel(jobId: String): Boolean
}

class EmptyLocalProcessingProvider : LocalProcessingProvider {
    override fun supports(toolId: String): Boolean = false
    override fun getOperation(toolId: String): PdfOperation? = null
}

class UnconfiguredCloudProcessingProvider : CloudProcessingProvider {
    override val isConfigured: Boolean = false
    override fun supports(toolId: String): Boolean = false
    override fun getOperation(toolId: String): PdfOperation? = null
}

/**
 * Coordinates the full processing state machine:
 * QUEUED -> VALIDATING -> PROCESSING -> VERIFYING -> COMPLETED | FAILED | CANCELLED.
 */
class DefaultProcessingEngine(
    private val toolRegistry: ToolRegistry,
    private val localProvider: LocalProcessingProvider,
    private val cloudProvider: CloudProcessingProvider,
    private val outputVerifier: OutputVerifier,
    private val jobRepository: ProcessingJobRepository,
    private val logger: DiagnosticLogger,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) : ProcessingEngine {

    private val lock = Mutex()
    private val activeJobs = mutableMapOf<String, Job>()
    private val cancelledJobIds = mutableSetOf<String>()

    override fun observeJobs(): Flow<List<ProcessingJob>> = jobRepository.observeJobs()

    override suspend fun cancel(jobId: String): Boolean {
        val activeJob = lock.withLock {
            cancelledJobIds.add(jobId)
            activeJobs[jobId]
        }
        activeJob?.cancel(CancellationException("Cancelled by user"))

        val existing = jobRepository.getJob(jobId) ?: return activeJob != null
        if (existing.state.isTerminal) return false
        jobRepository.upsertJob(
            existing.copy(
                state = ProcessingState.CANCELLED,
                progress = existing.progress.copy(stageLabel = ProcessingState.CANCELLED.displayLabel),
                updatedEpochMs = clockMs(),
                errorMessage = ProcessingError.Cancelled().userMessage
            )
        )
        logger.info("ProcessingEngine", "Job cancelled: id=$jobId")
        return true
    }

    override suspend fun submit(request: ProcessingRequest): ProcessingResult {
        val startedAt = clockMs()
        val callerJob = currentCoroutineContext()[Job]

        val isDuplicate = lock.withLock {
            if (activeJobs.containsKey(request.requestId)) {
                true
            } else {
                if (callerJob != null) {
                    activeJobs[request.requestId] = callerJob
                }
                false
            }
        }
        if (isDuplicate) {
            return ProcessingResult.Failure(
                error = ProcessingError.ValidationFailed("Operation is already running."),
                durationMs = 0L
            )
        }

        val tool = toolRegistry.getById(request.toolId)
        val toolName = tool?.displayName ?: request.toolId
        val executionMode = tool?.executionMode ?: request.configuration.preferredExecutionMode

        suspend fun recordState(
            state: ProcessingState,
            fraction: Float,
            stageLabel: String = state.displayLabel,
            outputUri: String? = null,
            errorMessage: String? = null,
            processedUnits: Int = 0,
            totalUnits: Int = 0
        ) {
            jobRepository.upsertJob(
                ProcessingJob(
                    jobId = request.requestId,
                    toolId = request.toolId,
                    toolDisplayName = toolName,
                    inputCount = request.inputs.size,
                    executionMode = executionMode,
                    state = state,
                    progress = ProcessingProgress(
                        fraction = fraction.coerceIn(0f, 1f),
                        stageLabel = stageLabel,
                        processedUnits = processedUnits,
                        totalUnits = totalUnits
                    ),
                    createdEpochMs = startedAt,
                    updatedEpochMs = clockMs(),
                    outputUriReference = outputUri,
                    errorMessage = errorMessage
                )
            )
        }

        suspend fun isCancelled(): Boolean = lock.withLock { request.requestId in cancelledJobIds }

        try {
            // 1. QUEUED
            recordState(ProcessingState.QUEUED, 0.0f)
            if (isCancelled()) {
                return failWith(ProcessingError.Cancelled(), startedAt, ::recordState, ProcessingState.CANCELLED)
            }

            // 2. VALIDATING
            recordState(ProcessingState.VALIDATING, 0.05f, "Validating inputs")
            if (tool == null) {
                return failWith(
                    ProcessingError.ValidationFailed("Unregistered tool identifier: ${request.toolId}"),
                    startedAt,
                    ::recordState
                )
            }

            val hasInlineTextContent = when (val spec = request.operationSpec) {
                is TxtToPdfSpec -> spec.inlineText != null
                is HtmlToPdfSpec -> spec.inlineHtml != null
                else -> false
            }

            if (request.inputs.isEmpty() && hasInlineTextContent) {
                val inlineValue = when (val spec = request.operationSpec) {
                    is TxtToPdfSpec -> spec.inlineText.orEmpty()
                    is HtmlToPdfSpec -> spec.inlineHtml.orEmpty()
                    else -> ""
                }
                if (inlineValue.isBlank()) {
                    return failWith(
                        ProcessingError.EmptySelection("Enter or import content before starting conversion."),
                        startedAt,
                        ::recordState
                    )
                }
            } else {
                val inputValidation = DocumentValidator.validateToolInputs(tool, request.inputs)
                if (inputValidation is ValidationResult.Invalid) {
                    return failWith(
                        ProcessingError.ValidationFailed(inputValidation.message),
                        startedAt,
                        ::recordState
                    )
                }
            }

            // Resolve provider honestly (never fake unimplemented tools)
            val operation = resolveOperation(tool.id, executionMode)
                ?: return failWith(
                    ProcessingError.NotImplementedInPhase(tool.id),
                    startedAt,
                    ::recordState
                )

            // 3. PROCESSING
            recordState(ProcessingState.PROCESSING, 0.10f, "Starting ${tool.displayName}")
            val rawOutput = operation.execute(request) { progress ->
                currentCoroutineContext().ensureActive()
                if (isCancelled()) {
                    throw CancellationException("Cancelled by user")
                }
                val scaled = 0.10f + (progress.fraction * 0.75f)
                recordState(
                    state = ProcessingState.PROCESSING,
                    fraction = scaled.coerceIn(0.10f, 0.85f),
                    stageLabel = progress.stageLabel,
                    processedUnits = progress.processedUnits,
                    totalUnits = progress.totalUnits
                )
            }

            if (isCancelled()) {
                if (rawOutput is RawOperationOutput.Produced) {
                    runCatching { rawOutput.cleanupOnVerificationFailure?.invoke() }
                }
                return failWith(ProcessingError.Cancelled(), startedAt, ::recordState, ProcessingState.CANCELLED)
            }

            return when (rawOutput) {
                is RawOperationOutput.Failed -> {
                    failWith(rawOutput.error, startedAt, ::recordState)
                }

                is RawOperationOutput.Produced -> {
                    val candidates = rawOutput.candidates
                    if (candidates.isEmpty()) {
                        return failWith(
                            ProcessingError.OutputVerificationFailed("Operation produced no output artifacts."),
                            startedAt,
                            ::recordState
                        )
                    }

                    val effectiveSpec = rawOutput.resolvedVerificationSpec ?: request.verificationSpec

                    // 4. VERIFYING (Mandatory before COMPLETED)
                    recordState(ProcessingState.VERIFYING, 0.88f, "Verifying ${candidates.size} output file(s)")

                    val expectedFileCount = effectiveSpec.expectedOutputFileCount
                    if (expectedFileCount != null && candidates.size != expectedFileCount) {
                        runCatching { rawOutput.cleanupOnVerificationFailure?.invoke() }
                        return failWith(
                            ProcessingError.OutputVerificationFailed(
                                "Expected $expectedFileCount output file(s), but produced ${candidates.size}."
                            ),
                            startedAt,
                            ::recordState
                        )
                    }

                    var totalVerifiedBytes = 0L
                    var verifiedPagesTotal: Int? = null
                    val verifiedArtifacts = mutableListOf<ProcessingArtifact>()

                    for ((idx, candidate) in candidates.withIndex()) {
                        currentCoroutineContext().ensureActive()
                        if (isCancelled()) {
                            runCatching { rawOutput.cleanupOnVerificationFailure?.invoke() }
                            return failWith(ProcessingError.Cancelled(), startedAt, ::recordState, ProcessingState.CANCELLED)
                        }

                        val check = effectiveSpec.perOutputChecks.getOrNull(idx)
                        when (val verification = outputVerifier.verifyCandidate(candidate, effectiveSpec, check)) {
                            is OutputVerificationResult.VerificationFailed -> {
                                runCatching { rawOutput.cleanupOnVerificationFailure?.invoke() }
                                return failWith(
                                    ProcessingError.OutputVerificationFailed(verification.reason),
                                    startedAt,
                                    ::recordState
                                )
                            }

                            is OutputVerificationResult.Verified -> {
                                totalVerifiedBytes += verification.outputBytes
                                if (verification.verifiedPageCount != null) {
                                    verifiedPagesTotal = (verifiedPagesTotal ?: 0) + verification.verifiedPageCount
                                }
                                val resolvedFormat = verification.verifiedFormat
                                verifiedArtifacts.add(
                                    ProcessingArtifact(
                                        uriReference = verification.outputUriReference,
                                        fileName = candidate.fileName,
                                        sizeBytes = verification.outputBytes,
                                        pageCount = verification.verifiedPageCount,
                                        pageRotations = verification.verifiedRotations,
                                        pageDimensions = verification.verifiedDimensions,
                                        extension = candidate.extension.ifBlank { resolvedFormat.extension },
                                        mimeType = candidate.mimeType.ifBlank { resolvedFormat.mimeType },
                                        format = resolvedFormat,
                                        pageNumber = candidate.pageNumber,
                                        imageWidthPx = verification.imageWidthPx,
                                        imageHeightPx = verification.imageHeightPx,
                                        sourceDocumentUri = candidate.sourceDocumentUri ?: request.inputs.firstOrNull()?.uriReference,
                                        createdEpochMs = if (candidate.createdEpochMs > 0L) candidate.createdEpochMs else clockMs()
                                    )
                                )
                            }
                        }
                    }

                    // Recompute exact verified compressed bytes if compression summary is attached
                    val verifiedCompressionSummary = rawOutput.compressionSummary?.copy(
                        compressedBytes = totalVerifiedBytes
                    )

                    val primaryFormatLabel = verifiedArtifacts.firstOrNull()?.format?.displayLabel ?: "file"
                    val allSameFormat = verifiedArtifacts.map { it.format }.distinct().size == 1
                    val summaryText = buildString {
                        if (allSameFormat) {
                            append("Verified ${verifiedArtifacts.size} $primaryFormatLabel file(s)")
                        } else {
                            append("Verified ${verifiedArtifacts.size} output file(s)")
                        }
                        verifiedPagesTotal?.let { append(" · $it page(s)") }
                    }

                    // 5. COMPLETED (Only reachable after ALL outputs pass verification!)
                    recordState(
                        state = ProcessingState.COMPLETED,
                        fraction = 1.0f,
                        stageLabel = summaryText,
                        outputUri = verifiedArtifacts.firstOrNull()?.uriReference,
                        processedUnits = verifiedArtifacts.size,
                        totalUnits = verifiedArtifacts.size
                    )
                    logger.info(
                        "ProcessingEngine",
                        "Job completed & verified: id=${request.requestId}, files=${verifiedArtifacts.size}, bytes=$totalVerifiedBytes"
                    )
                    ProcessingResult.Success(
                        outputUriReferences = verifiedArtifacts.map { it.uriReference },
                        verifiedBytes = totalVerifiedBytes,
                        verifiedPageCount = verifiedPagesTotal,
                        durationMs = (clockMs() - startedAt).coerceAtLeast(0L),
                        artifacts = verifiedArtifacts,
                        compressionSummary = verifiedCompressionSummary,
                        ocrSummary = rawOutput.ocrSummary,
                        conversionSummary = rawOutput.conversionSummary,
                        verificationSummary = summaryText
                    )
                }
            }
        } catch (_: CancellationException) {
            return failWith(ProcessingError.Cancelled(), startedAt, ::recordState, ProcessingState.CANCELLED)
        } catch (t: Throwable) {
            logger.error("ProcessingEngine", "Unexpected error in job ${request.requestId}: ${t::class.simpleName}")
            return failWith(
                ProcessingError.ExecutionFailure("Processing failed unexpectedly: ${t.message ?: t::class.simpleName}"),
                startedAt,
                ::recordState
            )
        } finally {
            lock.withLock {
                activeJobs.remove(request.requestId)
                cancelledJobIds.remove(request.requestId)
            }
        }
    }

    private fun resolveOperation(toolId: String, mode: ExecutionMode): PdfOperation? =
        when (mode) {
            ExecutionMode.LOCAL -> localProvider.getOperation(toolId)
            ExecutionMode.CLOUD -> if (cloudProvider.isConfigured) cloudProvider.getOperation(toolId) else null
            ExecutionMode.HYBRID -> localProvider.getOperation(toolId)
                ?: if (cloudProvider.isConfigured) cloudProvider.getOperation(toolId) else null
        }

    private suspend fun failWith(
        error: ProcessingError,
        startedAt: Long,
        recordState: suspend (ProcessingState, Float, String, String?, String?, Int, Int) -> Unit,
        terminalState: ProcessingState = ProcessingState.FAILED
    ): ProcessingResult.Failure {
        recordState(terminalState, 1.0f, terminalState.displayLabel, null, error.userMessage, 0, 0)
        return ProcessingResult.Failure(
            error = error,
            durationMs = (clockMs() - startedAt).coerceAtLeast(0L)
        )
    }
}
