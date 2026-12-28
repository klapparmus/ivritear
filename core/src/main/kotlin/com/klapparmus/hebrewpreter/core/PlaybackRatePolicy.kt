package com.klapparmus.hebrewpreter.core

data class PlaybackPolicyConfig(
    val maxQueueLagMs: Long = 8000L,
    val initialTtsStartupMs: Long = 180L,
    val utteranceTimeoutMs: Long = 12000L,
)

/**
 * Adaptive playback speed ladder and overload expiry policy.
 *
 * Lag = now - sourceEndMs + estimatedTtsStartupMs:
 *   < 2000 ms         -> 1.00x
 *   2000 ..< 3000 ms  -> 1.10x
 *   3000 ..< 5000 ms  -> 1.25x
 *   >= 5000 ms        -> 1.40x ("Behind")
 *
 * Overload expiry: waiting unplayed phrase strictly > maxQueueLagMs (default 8000 ms) past
 * sourceEndMs is skipped whole and counted as a miss (never interrupts active speech).
 */
object PlaybackRatePolicy {
    fun chooseRate(
        nowMs: Long,
        sourceEndMs: Long,
        estimatedTtsStartupMs: Long = 0L,
    ): PlaybackRateDecision {
        val estimatedLagMs = (nowMs - sourceEndMs + estimatedTtsStartupMs).coerceAtLeast(0L)
        return when {
            estimatedLagMs < 2000L -> PlaybackRateDecision(1.00f, isBehind = false, estimatedLagMs)
            estimatedLagMs < 3000L -> PlaybackRateDecision(1.10f, isBehind = false, estimatedLagMs)
            estimatedLagMs < 5000L -> PlaybackRateDecision(1.25f, isBehind = false, estimatedLagMs)
            else -> PlaybackRateDecision(1.40f, isBehind = true, estimatedLagMs)
        }
    }

    fun isExpired(
        nowMs: Long,
        sourceEndMs: Long,
        maxQueueLagMs: Long = 8000L,
    ): Boolean = (nowMs - sourceEndMs) > maxQueueLagMs
}
