package com.example.foliodesk.presentation.components

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Assignment
import androidx.compose.material.icons.outlined.BorderClear
import androidx.compose.material.icons.outlined.BrandingWatermark
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Compare
import androidx.compose.material.icons.outlined.Compress
import androidx.compose.material.icons.outlined.ContentCut
import androidx.compose.material.icons.outlined.Crop
import androidx.compose.material.icons.outlined.DataObject
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.DocumentScanner
import androidx.compose.material.icons.outlined.Draw
import androidx.compose.material.icons.outlined.DynamicFeed
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.FactCheck
import androidx.compose.material.icons.outlined.FileCopy
import androidx.compose.material.icons.outlined.FormatListNumbered
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.LayersClear
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.MergeType
import androidx.compose.material.icons.outlined.NoteAdd
import androidx.compose.material.icons.outlined.Notes
import androidx.compose.material.icons.outlined.PictureAsPdf
import androidx.compose.material.icons.outlined.PrivacyTip
import androidx.compose.material.icons.outlined.QuestionAnswer
import androidx.compose.material.icons.outlined.RateReview
import androidx.compose.material.icons.outlined.RotateRight
import androidx.compose.material.icons.outlined.Scanner
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.outlined.TableChart
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.ui.graphics.vector.ImageVector
import com.example.foliodesk.core.shared.domain.model.ToolCategory
import com.example.foliodesk.core.shared.domain.model.ToolIconKey
import java.text.DateFormat
import java.util.Date
import java.util.Locale

fun formatByteSize(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    return when {
        bytes < 1024L -> "$bytes B"
        bytes < mb.toLong() -> String.format(Locale.US, "%.1f KB", bytes / kb)
        bytes < gb.toLong() -> String.format(Locale.US, "%.1f MB", bytes / mb)
        else -> String.format(Locale.US, "%.2f GB", bytes / gb)
    }
}

fun formatRelativeTimestamp(epochMs: Long, nowMs: Long = System.currentTimeMillis()): String {
    if (epochMs <= 0L) return "Unknown"
    val diff = (nowMs - epochMs).coerceAtLeast(0L)
    val minutes = diff / 60_000L
    val hours = minutes / 60L
    val days = hours / 24L
    return when {
        minutes < 1L -> "Just now"
        minutes < 60L -> "${minutes}m ago"
        hours < 24L -> "${hours}h ago"
        days < 7L -> "${days}d ago"
        else -> DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(epochMs))
    }
}

fun formatExactDate(epochMs: Long?): String {
    if (epochMs == null || epochMs <= 0L) return "Not available"
    return DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(epochMs))
}

fun toolIconVector(iconKey: ToolIconKey): ImageVector = when (iconKey) {
    ToolIconKey.VIEWER -> Icons.Outlined.PictureAsPdf
    ToolIconKey.MERGE -> Icons.Outlined.MergeType
    ToolIconKey.SPLIT -> Icons.Outlined.ContentCut
    ToolIconKey.REMOVE_PAGES -> Icons.Outlined.DeleteSweep
    ToolIconKey.EXTRACT_PAGES -> Icons.Outlined.FileCopy
    ToolIconKey.ORGANIZE_PAGES -> Icons.Outlined.GridView
    ToolIconKey.ROTATE -> Icons.Outlined.RotateRight
    ToolIconKey.SCAN -> Icons.Outlined.Scanner
    ToolIconKey.COMPRESS -> Icons.Outlined.Compress
    ToolIconKey.REPAIR -> Icons.Outlined.Build
    ToolIconKey.OCR -> Icons.Outlined.DocumentScanner
    ToolIconKey.IMAGE_TO_PDF -> Icons.Outlined.Image
    ToolIconKey.OFFICE_TO_PDF -> Icons.Outlined.Description
    ToolIconKey.CODE_TO_PDF -> Icons.Outlined.Code
    ToolIconKey.PDF_TO_IMAGE -> Icons.Outlined.Image
    ToolIconKey.PDF_TO_WORD -> Icons.Outlined.Description
    ToolIconKey.PDF_TO_OFFICE -> Icons.Outlined.TableChart
    ToolIconKey.PDF_TO_ARCHIVAL -> Icons.Outlined.Inventory2
    ToolIconKey.PDF_TO_TEXT -> Icons.Outlined.Notes
    ToolIconKey.EDIT_CONTENT -> Icons.Outlined.EditNote
    ToolIconKey.PAGE_NUMBERS -> Icons.Outlined.FormatListNumbered
    ToolIconKey.WATERMARK -> Icons.Outlined.BrandingWatermark
    ToolIconKey.CROP -> Icons.Outlined.Crop
    ToolIconKey.FORMS -> Icons.Outlined.FactCheck
    ToolIconKey.ANNOTATE -> Icons.Outlined.RateReview
    ToolIconKey.FLATTEN -> Icons.Outlined.LayersClear
    ToolIconKey.UNLOCK -> Icons.Outlined.LockOpen
    ToolIconKey.PROTECT -> Icons.Outlined.Lock
    ToolIconKey.SIGN -> Icons.Outlined.Draw
    ToolIconKey.REDACT -> Icons.Outlined.PrivacyTip
    ToolIconKey.COMPARE -> Icons.Outlined.Compare
    ToolIconKey.METADATA -> Icons.Outlined.BorderClear
    ToolIconKey.SUMMARIZE -> Icons.Outlined.AutoAwesome
    ToolIconKey.TRANSLATE -> Icons.Outlined.Translate
    ToolIconKey.ASK_DOCUMENT -> Icons.Outlined.QuestionAnswer
    ToolIconKey.EXTRACT_TEXT -> Icons.Outlined.Notes
    ToolIconKey.EXTRACT_TABLES -> Icons.Outlined.TableChart
    ToolIconKey.STRUCTURED_DATA -> Icons.Outlined.DataObject
    ToolIconKey.SMART_SPLIT -> Icons.Outlined.ContentCut
    ToolIconKey.SMART_REDACT -> Icons.Outlined.PrivacyTip
    ToolIconKey.WORKFLOW_CHAIN -> Icons.Outlined.Hub
    ToolIconKey.BATCH -> Icons.Outlined.DynamicFeed
    ToolIconKey.TEMPLATES -> Icons.Outlined.Assignment
    ToolIconKey.HISTORY -> Icons.Outlined.History
}

fun categoryIconVector(category: ToolCategory): ImageVector = when (category) {
    ToolCategory.CREATE -> Icons.Outlined.NoteAdd
    ToolCategory.TRANSFORM -> Icons.Outlined.SwapHoriz
    ToolCategory.ORGANIZE -> Icons.Outlined.Layers
    ToolCategory.EDIT -> Icons.Outlined.EditNote
    ToolCategory.PROTECT -> Icons.Outlined.Security
    ToolCategory.UNDERSTAND -> Icons.Outlined.AutoAwesome
    ToolCategory.AUTOMATION -> Icons.Outlined.AccountTree
}
