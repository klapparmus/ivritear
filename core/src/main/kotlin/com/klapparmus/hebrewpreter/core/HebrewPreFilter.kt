package com.klapparmus.hebrewpreter.core

/**
 * Local Hebrew pre-filter and Gemma 4 AICore prompt/output contract.
 * Filters out non-Hebrew text locally before spending AICore quota, and enforces
 * the strict __IGNORE__ sentinel for phonetic leaks of English/Russian speech.
 */
object HebrewPreFilter {
    private val HEBREW_CHAR_REGEX = Regex("[\u05D0-\u05EA]")
    private val LETTER_REGEX = Regex("\\p{L}")

    fun containsHebrew(text: String): Boolean = HEBREW_CHAR_REGEX.containsMatchIn(text)

    fun hebrewLetterRatio(text: String): Double {
        val totalLetters = LETTER_REGEX.findAll(text).count()
        if (totalLetters == 0) return 0.0
        val hebrewLetters = HEBREW_CHAR_REGEX.findAll(text).count()
        return hebrewLetters.toDouble() / totalLetters.toDouble()
    }

    /**
     * Requires at least 2 Hebrew letters and >= 60% Hebrew letters among all letters
     * so stray Latin/Cyrillic speech or noise never consumes AICore inference quota.
     */
    fun isCandidateHebrewPhrase(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        val hebrewCount = HEBREW_CHAR_REGEX.findAll(trimmed).count()
        if (hebrewCount < 2) return false
        return hebrewLetterRatio(trimmed) >= 0.60
    }
}

object TranslationPromptContract {
    const val IGNORE_SENTINEL = "__IGNORE__"

    private val REFUSAL_PATTERNS = listOf(
        "i cannot",
        "i can't",
        "as an ai",
        "not hebrew",
        "cannot translate",
        "unable to translate",
        "не могу перевести",
        "это не иврит",
    )

    fun buildPrompt(hebrewChunk: String, targetLanguage: TargetLanguage): String {
        val targetName = targetLanguage.displayName
        return buildString {
            appendLine("You are a real-time spoken Hebrew to $targetName interpreter.")
            appendLine("Rules:")
            appendLine("1. Verify the input is genuine spoken Hebrew (not English/Russian transliterated into Hebrew letters, gibberish, or noise).")
            appendLine("2. If it is NOT genuine Hebrew, output ONLY: $IGNORE_SENTINEL")
            appendLine("3. If it IS genuine Hebrew, output ONLY the natural spoken $targetName translation. Preserve exact numbers, times, prices, and negations.")
            appendLine("4. No quotes, no explanations, no Hebrew characters in the output.")
            append("Hebrew: ")
            append(hebrewChunk.trim())
            append("\n$targetName:")
        }
    }

    /**
     * Validates and cleans Gemma 4 output. Returns null when the utterance must be suppressed.
     */
    fun parseTranslationOutput(rawOutput: String?): String? {
        if (rawOutput.isNullOrBlank()) return null
        val cleaned = rawOutput
            .trim()
            .removeSurrounding("\"")
            .removeSurrounding("'")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (cleaned.isEmpty()) return null
        if (cleaned.contains(IGNORE_SENTINEL, ignoreCase = true)) return null
        // Reject untranslated Hebrew leakage
        if (HebrewPreFilter.containsHebrew(cleaned)) return null
        val lower = cleaned.lowercase()
        if (REFUSAL_PATTERNS.any { lower.contains(it) }) return null
        // Must contain at least one letter or digit
        if (!cleaned.any { it.isLetterOrDigit() }) return null
        return cleaned
    }
}
