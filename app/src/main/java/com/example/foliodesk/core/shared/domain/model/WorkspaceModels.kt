package com.example.foliodesk.core.shared.domain.model

/**
 * Pure Kotlin workflow, activity, greeting, and preference models.
 * Zero Android dependencies for clean KMP extraction.
 */
data class WorkflowStep(
    val stepIndex: Int,
    val toolId: String,
    val parameters: Map<String, String> = emptyMap()
)

enum class WorkflowStatus(val label: String) {
    DRAFT("Blueprint"),
    READY("Saved"),
    INVALID("Needs Review")
}

data class WorkflowDefinition(
    val id: String,
    val name: String,
    val description: String,
    val steps: List<WorkflowStep>,
    val status: WorkflowStatus = WorkflowStatus.DRAFT,
    val createdEpochMs: Long,
    val updatedEpochMs: Long
)

enum class ActivityType(val label: String) {
    DOCUMENT_OPENED("Opened"),
    DOCUMENT_IMPORTED("Imported"),
    DOCUMENT_SHARED("Shared"),
    DOCUMENT_RENAMED("Renamed"),
    DOCUMENT_COPIED("Saved Copy"),
    DOCUMENT_PRINTED("Printed"),
    TOOL_INSPECTED("Inspected"),
    WORKFLOW_SAVED("Workflow Saved"),
    CACHE_CLEANED("Cache Cleaned"),
    JOB_RECORDED("Job Logged")
}

data class WorkspaceActivity(
    val id: String,
    val type: ActivityType,
    val title: String,
    val detail: String,
    val timestampEpochMs: Long
)

enum class AppThemeMode(val label: String) {
    SYSTEM("System"),
    LIGHT("Light"),
    DARK("Dark")
}

enum class ToolLayoutMode(val label: String) {
    LIST("List"),
    GRID("Grid")
}

/**
 * PDF reader page layout modes. Default is [CONTINUOUS_VERTICAL] (Google Drive-style vertical scroll).
 */
enum class PdfPageLayoutMode(
    val label: String,
    val shortLabel: String
) {
    CONTINUOUS_VERTICAL("Continuous vertical", "Vertical"),
    SINGLE_PAGE("Single page", "Single"),
    TWO_PAGE_SPREAD("Two-page spread", "Two-page"),
    CONTINUOUS_HORIZONTAL("Continuous horizontal", "Horizontal")
}

/**
 * Deterministic time-based greeting periods:
 * - 05:00–11:59 -> MORNING ("Good morning")
 * - 12:00–12:59 -> NOON ("Good noon")
 * - 13:00–16:59 -> AFTERNOON ("Good afternoon")
 * - 17:00–04:59 -> EVENING ("Good evening")
 */
enum class GreetingPeriod(val defaultEnglishText: String) {
    MORNING("Good morning"),
    NOON("Good noon"),
    AFTERNOON("Good afternoon"),
    EVENING("Good evening");

    companion object {
        fun forHourOfDay(hourOfDay: Int): GreetingPeriod {
            val normalizedHour = ((hourOfDay % 24) + 24) % 24
            return when (normalizedHour) {
                in 5..11 -> MORNING
                12 -> NOON
                in 13..16 -> AFTERNOON
                else -> EVENING
            }
        }

        /**
         * Computes milliseconds remaining until the next greeting period boundary
         * given the current local time components (`hourOfDay` 0..23, `minute` 0..59,
         * `second` 0..59, `millis` 0..999).
         */
        fun millisUntilNextBoundary(
            hourOfDay: Int,
            minute: Int,
            second: Int = 0,
            millis: Int = 0
        ): Long {
            val normalizedHour = ((hourOfDay % 24) + 24) % 24
            val nextBoundaryHour = when (normalizedHour) {
                in 0..4 -> 5
                in 5..11 -> 12
                12 -> 13
                in 13..16 -> 17
                else -> 29 // 05:00 next day (24 + 5)
            }
            val hoursDelta = nextBoundaryHour - normalizedHour
            val totalSecondsRemaining = (hoursDelta * 3600L) - (minute * 60L) - second
            val totalMillis = (totalSecondsRemaining * 1000L) - millis
            return totalMillis.coerceAtLeast(1_000L)
        }
    }
}

data class StorageUsageBreakdown(
    val tempCacheBytes: Long = 0L,
    val ocrModelsBytes: Long = 0L,
    val workspaceDatabaseBytes: Long = 0L,
    val appManagedExportsBytes: Long = 0L
) {
    val totalAppOwnedBytes: Long
        get() = (tempCacheBytes.coerceAtLeast(0L) +
            ocrModelsBytes.coerceAtLeast(0L) +
            workspaceDatabaseBytes.coerceAtLeast(0L) +
            appManagedExportsBytes.coerceAtLeast(0L))
}

data class UserPreferences(
    val themeMode: AppThemeMode = AppThemeMode.SYSTEM,
    val compactDensity: Boolean = false,
    val preferredExecutionMode: ExecutionMode = ExecutionMode.LOCAL,
    val backendEnvironmentId: String = "development",
    val toolLayoutMode: ToolLayoutMode = ToolLayoutMode.LIST,
    val pdfPageLayoutMode: PdfPageLayoutMode = PdfPageLayoutMode.CONTINUOUS_VERTICAL,
    val defaultPdfFitMode: com.example.foliodesk.core.shared.domain.viewer.PdfFitMode =
        com.example.foliodesk.core.shared.domain.viewer.PdfFitMode.FIT_PAGE,
    val acknowledgedPrivacyPolicyVersion: String? = null,
    val privacyAcknowledgedEpochMs: Long? = null
) {
    fun requiresPrivacyAcknowledgement(requiredPolicyVersion: String): Boolean =
        acknowledgedPrivacyPolicyVersion != requiredPolicyVersion
}
