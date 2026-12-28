package com.klapparmus.hebrewpreter.core

data class ChunkerConfig(
    val minWordsForClauseCommit: Int = 2,
    val maxUncommittedWords: Int = 5,
    val maxChunkDurationMs: Long = 1800L,
)

/**
 * LocalAgreement-2 live incremental clause chunker.
 *
 * Commits stable shared prefixes across consecutive partial transcripts without waiting for
 * end-of-sentence: triggers on punctuation/clause breaks OR once [ChunkerConfig.maxUncommittedWords]
 * (or [ChunkerConfig.maxChunkDurationMs]) confirmed words accumulate. Flushes any remaining tail
 * on final results or 350ms pause, while maintaining a monotonic cursor so overlapping partials
 * never repeat already-committed words.
 */
class LiveClauseChunker(
    private val config: ChunkerConfig = ChunkerConfig(),
) {
    private var activeSessionId: Long = 0L
    private var nextSeqNo: Long = 1L
    private var utteranceStartMs: Long = 0L
    private var lastCommittedEndMs: Long = 0L
    private var committedWordCount: Int = 0
    private var previousPartialWords: List<String> = emptyList()
    private var uncommittedSinceMs: Long = 0L

    fun resetSession(sessionId: Long, nowMs: Long = 0L) {
        activeSessionId = sessionId
        nextSeqNo = 1L
        lastCommittedEndMs = nowMs
        startNewUtterance(nowMs)
    }

    /**
     * Resets per-utterance word cursor when ASR starts a fresh utterance after a pause.
     * Allows identical words spoken later in time to be committed and played again.
     */
    fun startNewUtterance(nowMs: Long) {
        utteranceStartMs = nowMs
        uncommittedSinceMs = nowMs
        committedWordCount = 0
        previousPartialWords = emptyList()
    }

    fun onPartialTranscript(
        transcript: String,
        nowMs: Long,
        targetLanguage: TargetLanguage,
    ): PhraseChunk? {
        val words = tokenize(transcript)
        if (words.isEmpty()) return null

        // If ASR revised earlier words and shrank below our committed cursor, clamp cleanly
        if (words.size < committedWordCount) {
            previousPartialWords = words
            return null
        }

        val currentUncommitted = words.drop(committedWordCount)
        val prevUncommitted = if (previousPartialWords.size >= committedWordCount) {
            previousPartialWords.drop(committedWordCount)
        } else {
            emptyList()
        }

        if (uncommittedSinceMs == 0L || prevUncommitted.isEmpty()) {
            uncommittedSinceMs = nowMs
        }

        // LocalAgreement-2: longest shared prefix between consecutive uncommitted transcripts
        val sharedPrefix = longestSharedPrefix(prevUncommitted, currentUncommitted)
        previousPartialWords = words

        if (sharedPrefix.isEmpty()) return null

        val clauseEndIdx = findLastClauseBreakIndex(sharedPrefix)
        val elapsedUncommittedMs = (nowMs - uncommittedSinceMs).coerceAtLeast(0L)

        val commitCount = when {
            clauseEndIdx >= 0 && (clauseEndIdx + 1) >= config.minWordsForClauseCommit -> clauseEndIdx + 1
            sharedPrefix.size >= config.maxUncommittedWords -> sharedPrefix.size
            elapsedUncommittedMs >= config.maxChunkDurationMs && sharedPrefix.size >= config.minWordsForClauseCommit -> sharedPrefix.size
            else -> 0
        }

        if (commitCount <= 0) return null

        val committedWords = sharedPrefix.take(commitCount)
        return emitChunk(committedWords, nowMs, targetLanguage)
    }

    /**
     * Called on ASR onResults() or a 350ms pause timeout to flush remaining uncommitted tail once.
     */
    fun onFinalOrPauseFlush(
        transcript: String,
        nowMs: Long,
        targetLanguage: TargetLanguage,
    ): PhraseChunk? {
        val words = tokenize(transcript)
        val remaining = if (words.size > committedWordCount) {
            words.drop(committedWordCount)
        } else {
            emptyList()
        }
        val emitted = if (remaining.isNotEmpty()) {
            emitChunk(remaining, nowMs, targetLanguage)
        } else {
            null
        }
        startNewUtterance(nowMs)
        return emitted
    }

    private fun emitChunk(
        words: List<String>,
        nowMs: Long,
        targetLanguage: TargetLanguage,
    ): PhraseChunk? {
        val text = words.joinToString(" ").trim()
        committedWordCount += words.size
        val chunkStartMs = maxOf(utteranceStartMs, lastCommittedEndMs, uncommittedSinceMs)
        val chunkEndMs = maxOf(chunkStartMs, nowMs)
        lastCommittedEndMs = chunkEndMs
        uncommittedSinceMs = chunkEndMs

        if (!HebrewPreFilter.isCandidateHebrewPhrase(text)) {
            return null
        }

        val seq = nextSeqNo++
        return PhraseChunk(
            sessionId = activeSessionId,
            seqNo = seq,
            sourceStartMs = chunkStartMs,
            sourceEndMs = chunkEndMs,
            hebrewText = text,
            targetLanguage = targetLanguage,
        )
    }

    private fun tokenize(text: String): List<String> =
        text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }

    private fun longestSharedPrefix(a: List<String>, b: List<String>): List<String> {
        val limit = minOf(a.size, b.size)
        val result = ArrayList<String>(limit)
        for (i in 0 until limit) {
            if (normalizeForAgreement(a[i]) == normalizeForAgreement(b[i])) {
                result.add(b[i])
            } else {
                break
            }
        }
        return result
    }

    private fun normalizeForAgreement(word: String): String =
        word.trim().trim(',', '.', '?', '!', ';', ':', '—', '-', '"', '\'')

    private fun findLastClauseBreakIndex(words: List<String>): Int {
        for (i in words.indices.reversed()) {
            val w = words[i]
            if (w.endsWith(",") || w.endsWith(".") || w.endsWith("?") || w.endsWith("!") || w.endsWith(";") || w.endsWith(":")) {
                return i
            }
        }
        return -1
    }
}
