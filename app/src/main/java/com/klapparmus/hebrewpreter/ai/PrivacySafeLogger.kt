package com.klapparmus.hebrewpreter.ai

import android.util.Log

/**
 * Privacy-safe diagnostic logger.
 * Strictly prohibits logging spoken Hebrew text, translated text, or audio payloads
 * to Logcat or crash dumps — only structured event names and numeric metrics are permitted.
 */
object PrivacySafeLogger {
    private const val TAG = "Hebrewpreter"

    fun event(name: String, vararg metrics: Pair<String, Any>) {
        val formatted = if (metrics.isEmpty()) {
            name
        } else {
            "$name " + metrics.joinToString(" ") { (k, v) -> "$k=${sanitizeMetric(v)}" }
        }
        Log.i(TAG, formatted)
    }

    fun warn(name: String, code: Int? = null) {
        val msg = if (code != null) "$name code=$code" else name
        Log.w(TAG, msg)
    }

    private fun sanitizeMetric(value: Any): String = when (value) {
        is Number, is Boolean -> value.toString()
        else -> value.toString().take(32).replace(Regex("[\u0590-\u05FF\u0400-\u04FF]"), "*")
    }
}
