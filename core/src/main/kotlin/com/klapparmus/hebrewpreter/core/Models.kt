package com.klapparmus.hebrewpreter.core

fun interface MonotonicClock {
    fun nowMs(): Long
}

object SystemMonotonicClock : MonotonicClock {
    override fun nowMs(): Long = System.nanoTime() / 1_000_000L
}

enum class TargetLanguage(
    val localeTag: String,
    val displayName: String,
    val shortCode: String,
) {
    RUSSIAN("ru-RU", "Russian", "RU"),
    ENGLISH("en-US", "English", "EN"),
}

data class PhraseChunk(
    val sessionId: Long,
    val seqNo: Long,
    val sourceStartMs: Long,
    val sourceEndMs: Long,
    val hebrewText: String,
    val targetLanguage: TargetLanguage,
)

data class TranslatedPhrase(
    val chunk: PhraseChunk,
    val translatedText: String,
    val asrDoneMs: Long,
    val translationDoneMs: Long,
)

data class PlaybackRateDecision(
    val rate: Float,
    val isBehind: Boolean,
    val estimatedLagMs: Long,
)

enum class AlwaysOnMode {
    OFF,
    LISTENING,
    EARBUD_STANDBY,
}

data class RecordedTurn(
    val id: String,
    val sessionId: String,
    val seqNo: Long,
    val epochMs: Long,
    val sourceStartMs: Long,
    val sourceEndMs: Long,
    val hebrewText: String,
    val translatedText: String,
    val targetLanguage: TargetLanguage,
)

data class VocabularyEntry(
    val hebrewWord: String,
    val normalizedKey: String,
    val sampleHebrewPhrase: String,
    val sampleTranslation: String,
    val targetLanguage: TargetLanguage,
    val occurrences: Int,
    val bookmarked: Boolean = false,
    val lastSeenEpochMs: Long,
)

data class ConversationSessionMeta(
    val sessionId: String,
    val startedAtEpochMs: Long,
    val endedAtEpochMs: Long? = null,
    val targetLanguage: TargetLanguage,
    val turnCount: Int = 0,
    val audioFileName: String? = null,
)
