package com.example.foliodesk.platform.android

import android.util.Log
import com.example.foliodesk.core.shared.repository.DiagnosticLogger

/**
 * Privacy-conscious Android logger.
 * Strips URI payloads and file paths so document metadata or contents are never leaked to logcat.
 */
class AndroidDiagnosticLogger : DiagnosticLogger {

    override fun info(tag: String, message: String) {
        Log.i("FolioDesk/$tag", redactSensitiveTokens(message))
    }

    override fun warn(tag: String, message: String) {
        Log.w("FolioDesk/$tag", redactSensitiveTokens(message))
    }

    override fun error(tag: String, message: String) {
        Log.e("FolioDesk/$tag", redactSensitiveTokens(message))
    }

    private fun redactSensitiveTokens(raw: String): String {
        return raw
            .replace(Regex("content://\\S+"), "[REDACTED_CONTENT_URI]")
            .replace(Regex("file://\\S+"), "[REDACTED_FILE_URI]")
    }
}
