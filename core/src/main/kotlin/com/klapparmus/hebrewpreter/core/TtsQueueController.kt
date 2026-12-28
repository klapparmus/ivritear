package com.klapparmus.hebrewpreter.core

interface TtsEnginePort {
    fun speak(utteranceId: String, text: String, language: TargetLanguage, rate: Float): Boolean
    fun stop()
}

data class PlaybackTelemetry(
    val activeSessionId: Long,
    val currentRate: Float = 1.00f,
    val isBehind: Boolean = false,
    val lastEstimatedLagMs: Long = 0L,
    val estimatedStartupMs: Long = 180L,
    val playedCount: Int = 0,
    val skippedCount: Int = 0,
    val missCount: Int = 0,
    val queueSize: Int = 0,
)

/**
 * App-owned ordered TTS playback queue with monotonic clock, session generation fencing,
 * adaptive catch-up speed, >8.0s overload skipping without cutting off active speech,
 * and timeout/error recovery.
 */
class TtsQueueController(
    private val clock: MonotonicClock,
    private val ttsEngine: TtsEnginePort,
    private val config: PlaybackPolicyConfig = PlaybackPolicyConfig(),
    private val onUtteranceStarted: ((TranslatedPhrase, Long, Float) -> Unit)? = null,
) {
    private val queue = ArrayDeque<TranslatedPhrase>()
    private var activeSessionId: Long = 0L
    private var outputAllowed: Boolean = true

    private var inFlightUtteranceId: String? = null
    private var inFlightPhrase: TranslatedPhrase? = null
    private var inFlightSubmittedMs: Long = 0L
    private var inFlightRate: Float = 1.00f

    private var estimatedStartupMs: Long = config.initialTtsStartupMs
    private var currentRate: Float = 1.00f
    private var isBehind: Boolean = false
    private var lastEstimatedLagMs: Long = 0L
    private var playedCount: Int = 0
    private var skippedCount: Int = 0
    private var missCount: Int = 0

    fun setSession(sessionId: Long, allowOutput: Boolean) {
        activeSessionId = sessionId
        outputAllowed = allowOutput
        clearQueueAndStopActive()
    }

    fun setOutputAllowed(allowOutput: Boolean) {
        outputAllowed = allowOutput
        if (!allowOutput) {
            clearQueueAndStopActive()
        } else {
            pumpNext()
        }
    }

    fun clearQueueAndStopActive() {
        queue.clear()
        inFlightUtteranceId = null
        inFlightPhrase = null
        inFlightSubmittedMs = 0L
        currentRate = 1.00f
        isBehind = false
        ttsEngine.stop()
    }

    fun enqueue(phrase: TranslatedPhrase) {
        if (phrase.chunk.sessionId != activeSessionId) return
        if (!outputAllowed) return
        queue.addLast(phrase)
        pumpNext()
    }

    fun onUtteranceStart(utteranceId: String) {
        if (!isCurrentUtterance(utteranceId)) return
        val nowMs = clock.nowMs()
        val observedStartup = (nowMs - inFlightSubmittedMs).coerceIn(0L, 2000L)
        estimatedStartupMs = ((estimatedStartupMs * 3L) + observedStartup) / 4L
        inFlightPhrase?.let { phrase ->
            onUtteranceStarted?.invoke(phrase, nowMs, inFlightRate)
        }
    }

    fun onUtteranceDone(utteranceId: String) {
        if (!isCurrentUtterance(utteranceId)) return
        playedCount++
        clearInFlight()
        pumpNext()
    }

    fun onUtteranceError(utteranceId: String) {
        if (!isCurrentUtterance(utteranceId)) return
        ttsEngine.stop()
        missCount++
        clearInFlight()
        pumpNext()
    }

    /**
     * Checks whether the active utterance has wedged past [PlaybackPolicyConfig.utteranceTimeoutMs].
     */
    fun checkWatchdog() {
        val activeId = inFlightUtteranceId ?: return
        if ((clock.nowMs() - inFlightSubmittedMs) >= config.utteranceTimeoutMs) {
            onUtteranceError(activeId)
        }
    }

    fun telemetry(): PlaybackTelemetry = PlaybackTelemetry(
        activeSessionId = activeSessionId,
        currentRate = currentRate,
        isBehind = isBehind,
        lastEstimatedLagMs = lastEstimatedLagMs,
        estimatedStartupMs = estimatedStartupMs,
        playedCount = playedCount,
        skippedCount = skippedCount,
        missCount = missCount,
        queueSize = queue.size,
    )

    private fun pumpNext() {
        if (!outputAllowed) return
        if (inFlightUtteranceId != null) return

        while (queue.isNotEmpty()) {
            val next = queue.removeFirst()
            if (next.chunk.sessionId != activeSessionId) {
                continue
            }

            val nowMs = clock.nowMs()
            if (PlaybackRatePolicy.isExpired(nowMs, next.chunk.sourceEndMs, config.maxQueueLagMs)) {
                skippedCount++
                missCount++
                continue
            }

            val decision = PlaybackRatePolicy.chooseRate(
                nowMs = nowMs,
                sourceEndMs = next.chunk.sourceEndMs,
                estimatedTtsStartupMs = estimatedStartupMs,
            )
            currentRate = decision.rate
            isBehind = decision.isBehind
            lastEstimatedLagMs = decision.estimatedLagMs

            val utteranceId = formatUtteranceId(next.chunk.sessionId, next.chunk.seqNo)
            inFlightUtteranceId = utteranceId
            inFlightPhrase = next
            inFlightSubmittedMs = nowMs
            inFlightRate = decision.rate

            val accepted = ttsEngine.speak(
                utteranceId = utteranceId,
                text = next.translatedText,
                language = next.chunk.targetLanguage,
                rate = decision.rate,
            )
            if (!accepted) {
                missCount++
                clearInFlight()
                continue
            }
            return
        }
    }

    private fun clearInFlight() {
        inFlightUtteranceId = null
        inFlightPhrase = null
        inFlightSubmittedMs = 0L
    }

    private fun isCurrentUtterance(utteranceId: String): Boolean {
        val expected = inFlightUtteranceId ?: return false
        if (utteranceId != expected) return false
        val sessionPrefix = "$activeSessionId:"
        return utteranceId.startsWith(sessionPrefix)
    }

    companion object {
        fun formatUtteranceId(sessionId: Long, seqNo: Long): String = "$sessionId:$seqNo"
    }
}
