package com.klapparmus.hebrewpreter.core

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * Extracts deduplicated Hebrew vocabulary cards from recorded conversation turns
 * and exports transcripts / Anki-ready CSV / Markdown / JSON completely offline.
 */
object VocabularyExtractor {
    private val NIKUD_REGEX = Regex("[\u0591-\u05C7]")
    private val NON_HEBREW_TRIM = Regex("^[^\u05D0-\u05EA]+|[^\u05D0-\u05EA]+$")
    private val HEBREW_WORD_REGEX = Regex("[\u05D0-\u05EA]{2,}")

    fun normalizeWord(raw: String): String =
        raw.replace(NIKUD_REGEX, "").replace(NON_HEBREW_TRIM, "").trim()

    fun extractFromTurns(
        turns: List<RecordedTurn>,
        bookmarkedKeys: Set<String> = emptySet(),
    ): List<VocabularyEntry> {
        val grouped = LinkedHashMap<String, MutableList<RecordedTurn>>()
        val surfaceForm = HashMap<String, String>()

        for (turn in turns) {
            val tokens = turn.hebrewText.split(Regex("\\s+"))
            val seenInTurn = HashSet<String>()
            for (token in tokens) {
                val clean = normalizeWord(token)
                if (!HEBREW_WORD_REGEX.matches(clean)) continue
                if (!seenInTurn.add(clean)) continue
                surfaceForm.putIfAbsent(clean, clean)
                grouped.getOrPut(clean) { mutableListOf() }.add(turn)
            }
        }

        return grouped.entries.map { (key, matchingTurns) ->
            val latest = matchingTurns.maxBy { it.epochMs }
            VocabularyEntry(
                hebrewWord = surfaceForm[key] ?: key,
                normalizedKey = key,
                sampleHebrewPhrase = latest.hebrewText,
                sampleTranslation = latest.translatedText,
                targetLanguage = latest.targetLanguage,
                occurrences = matchingTurns.size,
                bookmarked = key in bookmarkedKeys,
                lastSeenEpochMs = latest.epochMs,
            )
        }.sortedWith(
            compareByDescending<VocabularyEntry> { it.bookmarked }
                .thenByDescending { it.occurrences }
                .thenByDescending { it.lastSeenEpochMs },
        )
    }
}

object ConversationExporter {
    private val ISO_FORMATTER: DateTimeFormatter = DateTimeFormatter.ISO_INSTANT

    /**
     * Generates an Anki / Excel / Google Sheets compatible UTF-8 BOM CSV of vocabulary entries.
     */
    fun exportVocabularyCsv(entries: List<VocabularyEntry>): String = buildString {
        append('\uFEFF')
        appendLine("hebrew_word,sample_hebrew_phrase,translation,target_language,occurrences,bookmarked,last_seen_utc")
        for (e in entries) {
            append(csvEscape(e.hebrewWord)).append(',')
            append(csvEscape(e.sampleHebrewPhrase)).append(',')
            append(csvEscape(e.sampleTranslation)).append(',')
            append(csvEscape(e.targetLanguage.shortCode)).append(',')
            append(e.occurrences).append(',')
            append(e.bookmarked).append(',')
            appendLine(csvEscape(formatIso(e.lastSeenEpochMs)))
        }
    }

    /**
     * Generates a readable Markdown transcript for reviewing or sharing a recorded session.
     */
    fun exportSessionMarkdown(
        meta: ConversationSessionMeta,
        turns: List<RecordedTurn>,
    ): String = buildString {
        appendLine("# Hebrewpreter Conversation — ${meta.sessionId}")
        appendLine()
        appendLine("- **Started (UTC):** ${formatIso(meta.startedAtEpochMs)}")
        if (meta.endedAtEpochMs != null) {
            appendLine("- **Ended (UTC):** ${formatIso(meta.endedAtEpochMs)}")
        }
        appendLine("- **Target Language:** ${meta.targetLanguage.displayName}")
        appendLine("- **Recorded Phrases:** ${turns.size}")
        if (!meta.audioFileName.isNullOrBlank()) {
            appendLine("- **Local Audio File:** `${meta.audioFileName}`")
        }
        appendLine()
        appendLine("## Transcript")
        appendLine()
        for (t in turns) {
            appendLine("- `[${formatIso(t.epochMs)}]` **HE:** ${t.hebrewText}")
            appendLine("  - **${t.targetLanguage.shortCode}:** ${t.translatedText}")
        }
        val vocab = VocabularyExtractor.extractFromTurns(turns)
        if (vocab.isNotEmpty()) {
            appendLine()
            appendLine("## Vocabulary (${vocab.size} unique Hebrew words)")
            appendLine()
            appendLine("| Hebrew | Context | Translation | Count |")
            appendLine("| --- | --- | --- | ---: |")
            for (v in vocab) {
                appendLine("| ${v.hebrewWord} | ${v.sampleHebrewPhrase} | ${v.sampleTranslation} | ${v.occurrences} |")
            }
        }
    }

    /**
     * Generates a clean JSON export without external serialization libraries.
     */
    fun exportSessionJson(
        meta: ConversationSessionMeta,
        turns: List<RecordedTurn>,
    ): String = buildString {
        appendLine("{")
        appendLine("  \"sessionId\": ${jsonStr(meta.sessionId)},")
        appendLine("  \"startedAtUtc\": ${jsonStr(formatIso(meta.startedAtEpochMs))},")
        appendLine("  \"targetLanguage\": ${jsonStr(meta.targetLanguage.shortCode)},")
        appendLine("  \"audioFileName\": ${meta.audioFileName?.let(::jsonStr) ?: "null"},")
        appendLine("  \"turns\": [")
        turns.forEachIndexed { idx, t ->
            val comma = if (idx < turns.lastIndex) "," else ""
            appendLine(
                "    {\"seqNo\": ${t.seqNo}, \"epochMs\": ${t.epochMs}, \"hebrew\": ${jsonStr(t.hebrewText)}, \"translation\": ${jsonStr(t.translatedText)}, \"targetLanguage\": ${jsonStr(t.targetLanguage.shortCode)}}$comma",
            )
        }
        appendLine("  ]")
        append("}")
    }

    private fun formatIso(epochMs: Long): String =
        ISO_FORMATTER.format(Instant.ofEpochMilli(epochMs).atOffset(ZoneOffset.UTC))

    private fun csvEscape(value: String): String {
        val escaped = value.replace("\"", "\"\"")
        return "\"$escaped\""
    }

    private fun jsonStr(value: String): String = buildString {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
        append('"')
    }
}
