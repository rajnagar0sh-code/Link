package com.example.foliodesk.core.shared.domain.validation

import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.model.ToolDefinition
import com.example.foliodesk.core.shared.domain.model.WorkflowDefinition
import com.example.foliodesk.core.shared.domain.registry.ToolRegistry

/**
 * Pure Kotlin input & integrity validation rules shared across all platforms.
 */
sealed interface ValidationResult {
    data object Valid : ValidationResult
    data class Invalid(val code: ValidationErrorCode, val message: String) : ValidationResult
}

enum class ValidationErrorCode {
    EMPTY_URI,
    UNSAFE_URI_SCHEME,
    EMPTY_FILENAME,
    UNSUPPORTED_TYPE,
    INVALID_PDF_HEADER,
    EMPTY_FILE,
    FILE_TOO_LARGE,
    INSUFFICIENT_INPUT_COUNT,
    EXCESSIVE_INPUT_COUNT,
    EMPTY_WORKFLOW_NAME,
    EMPTY_WORKFLOW_STEPS,
    UNKNOWN_TOOL_REFERENCE,
    NON_CHAINABLE_TOOL
}

object DocumentValidator {
    private val ALLOWED_URI_SCHEMES = setOf("content", "file")
    private val PDF_MAGIC_PREFIX = byteArrayOf('%'.code.toByte(), 'P'.code.toByte(), 'D'.code.toByte(), 'F'.code.toByte(), '-'.code.toByte())
    const val MAX_LOCAL_VIEWER_BYTES: Long = 250L * 1024L * 1024L // 250 MB safety cap

    fun validateUriScheme(uriString: String): ValidationResult {
        if (uriString.isBlank()) {
            return ValidationResult.Invalid(ValidationErrorCode.EMPTY_URI, "Document reference cannot be empty.")
        }
        val scheme = uriString.substringBefore(':', "").lowercase()
        if (scheme !in ALLOWED_URI_SCHEMES) {
            return ValidationResult.Invalid(
                ValidationErrorCode.UNSAFE_URI_SCHEME,
                "Unsupported document URI scheme."
            )
        }
        return ValidationResult.Valid
    }

    fun hasValidPdfHeader(leadingBytes: ByteArray): Boolean {
        if (leadingBytes.size < PDF_MAGIC_PREFIX.size) return false
        // Allow optional UTF-8 BOM or leading whitespace bytes within first 1024 bytes per PDF spec
        val searchLimit = minOf(leadingBytes.size - PDF_MAGIC_PREFIX.size, 1024)
        for (offset in 0..searchLimit) {
            var matched = true
            for (i in PDF_MAGIC_PREFIX.indices) {
                if (leadingBytes[offset + i] != PDF_MAGIC_PREFIX[i]) {
                    matched = false
                    break
                }
            }
            if (matched) return true
        }
        return false
    }

    fun validatePdfCandidate(
        uriString: String,
        fileName: String,
        sizeBytes: Long,
        leadingBytes: ByteArray?
    ): ValidationResult {
        val uriCheck = validateUriScheme(uriString)
        if (uriCheck is ValidationResult.Invalid) return uriCheck

        if (fileName.isBlank()) {
            return ValidationResult.Invalid(ValidationErrorCode.EMPTY_FILENAME, "File name is missing.")
        }
        if (sizeBytes <= 0L) {
            return ValidationResult.Invalid(ValidationErrorCode.EMPTY_FILE, "Selected file is empty (0 bytes).")
        }
        if (sizeBytes > MAX_LOCAL_VIEWER_BYTES) {
            return ValidationResult.Invalid(
                ValidationErrorCode.FILE_TOO_LARGE,
                "File exceeds the 250 MB local inspection limit."
            )
        }
        if (leadingBytes != null && !hasValidPdfHeader(leadingBytes)) {
            return ValidationResult.Invalid(
                ValidationErrorCode.INVALID_PDF_HEADER,
                "File does not contain a valid PDF header (%PDF-)."
            )
        }
        return ValidationResult.Valid
    }

    fun validateToolInputs(tool: ToolDefinition, inputs: List<DocumentItem>): ValidationResult {
        val spec = tool.inputRequirements
        if (inputs.size < spec.minFiles) {
            return ValidationResult.Invalid(
                ValidationErrorCode.INSUFFICIENT_INPUT_COUNT,
                "${tool.displayName} requires at least ${spec.minFiles} input file(s)."
            )
        }
        if (inputs.size > spec.maxFiles) {
            return ValidationResult.Invalid(
                ValidationErrorCode.EXCESSIVE_INPUT_COUNT,
                "${tool.displayName} supports up to ${spec.maxFiles} input file(s)."
            )
        }
        val maxBytes = spec.maxFileSizeMb.toLong() * 1024L * 1024L
        for (item in inputs) {
            if (item.metadata.type !in spec.acceptedTypes) {
                return ValidationResult.Invalid(
                    ValidationErrorCode.UNSUPPORTED_TYPE,
                    "File type ${item.metadata.type.displayLabel} is not accepted by ${tool.displayName}."
                )
            }
            if (item.metadata.sizeBytes > maxBytes) {
                return ValidationResult.Invalid(
                    ValidationErrorCode.FILE_TOO_LARGE,
                    "A selected file exceeds the ${spec.maxFileSizeMb} MB limit for ${tool.displayName}."
                )
            }
        }
        return ValidationResult.Valid
    }

    fun validateWorkflow(workflow: WorkflowDefinition, registry: ToolRegistry): ValidationResult {
        if (workflow.name.isBlank()) {
            return ValidationResult.Invalid(
                ValidationErrorCode.EMPTY_WORKFLOW_NAME,
                "Workflow blueprint requires a name."
            )
        }
        if (workflow.steps.isEmpty()) {
            return ValidationResult.Invalid(
                ValidationErrorCode.EMPTY_WORKFLOW_STEPS,
                "Add at least one registered tool step to the workflow."
            )
        }
        for (step in workflow.steps) {
            val tool = registry.getById(step.toolId)
                ?: return ValidationResult.Invalid(
                    ValidationErrorCode.UNKNOWN_TOOL_REFERENCE,
                    "Workflow references an unregistered tool (${step.toolId})."
                )
            if (!tool.supportsWorkflowChaining) {
                return ValidationResult.Invalid(
                    ValidationErrorCode.NON_CHAINABLE_TOOL,
                    "${tool.displayName} cannot be chained inside an automated workflow."
                )
            }
        }
        return ValidationResult.Valid
    }
}
