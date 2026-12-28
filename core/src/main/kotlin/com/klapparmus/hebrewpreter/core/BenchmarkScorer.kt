package com.klapparmus.hebrewpreter.core

import kotlin.math.ceil

data class BenchmarkObservation(
    val phraseId: String,
    val isHebrew: Boolean,
    val sourceStartMs: Long,
    val sourceEndMs: Long,
    val asrDoneMs: Long?,
    val translationDoneMs: Long?,
    val playbackOnsetMs: Long?,
    val translatedText: String?,
)

data class BenchmarkSummary(
    val totalHebrew: Int,
    val coveredHebrew: Int,
    val totalNonHebrew: Int,
    val falsePlaybacks: Int,
    val medianEndToStartDelayMs: Long,
    val p95EndToStartDelayMs: Long,
    val medianAsrMs: Long,
    val medianTranslateMs: Long,
    val medianTtsOnsetMs: Long,
    val firstTwoMinMedianMs: Long,
    val lastTwoMinMedianMs: Long,
    val driftMs: Long,
    val skippedCount: Int,
    val passDelay: Boolean,
    val passDrift: Boolean,
    val passCoverage: Boolean,
    val passFiltering: Boolean,
)

object BenchmarkScorer {
    fun score(
        observations: List<BenchmarkObservation>,
        totalDurationMs: Long = 600_000L,
        skippedCount: Int = 0,
    ): BenchmarkSummary {
        val hebrewObs = observations.filter { it.isHebrew }
        val nonHebrewObs = observations.filter { !it.isHebrew }

        val matchedHebrew = hebrewObs.filter { it.playbackOnsetMs != null }
        val endToStartDelays = matchedHebrew.map { (it.playbackOnsetMs!! - it.sourceEndMs).coerceAtLeast(0L) }

        val asrDelays = matchedHebrew.mapNotNull { o ->
            o.asrDoneMs?.let { (it - o.sourceEndMs).coerceAtLeast(0L) }
        }
        val translateDelays = matchedHebrew.mapNotNull { o ->
            if (o.asrDoneMs != null && o.translationDoneMs != null) {
                (o.translationDoneMs - o.asrDoneMs).coerceAtLeast(0L)
            } else {
                null
            }
        }
        val ttsDelays = matchedHebrew.mapNotNull { o ->
            if (o.translationDoneMs != null && o.playbackOnsetMs != null) {
                (o.playbackOnsetMs - o.translationDoneMs).coerceAtLeast(0L)
            } else {
                null
            }
        }

        val firstWindowCutoff = minOf(120_000L, totalDurationMs / 3L)
        val lastWindowStart = maxOf(0L, totalDurationMs - 120_000L)

        val firstWindowDelays = matchedHebrew
            .filter { it.sourceEndMs <= firstWindowCutoff }
            .map { (it.playbackOnsetMs!! - it.sourceEndMs).coerceAtLeast(0L) }
        val lastWindowDelays = matchedHebrew
            .filter { it.sourceEndMs >= lastWindowStart }
            .map { (it.playbackOnsetMs!! - it.sourceEndMs).coerceAtLeast(0L) }

        val medianDelay = percentile(endToStartDelays, 0.50)
        val p95Delay = percentile(endToStartDelays, 0.95)
        val firstMedian = percentile(firstWindowDelays, 0.50)
        val lastMedian = percentile(lastWindowDelays, 0.50)
        val drift = (lastMedian - firstMedian).coerceAtLeast(0L)

        val falsePlaybacks = nonHebrewObs.count { it.playbackOnsetMs != null }
        val coverageRatio = if (hebrewObs.isEmpty()) 0.0 else matchedHebrew.size.toDouble() / hebrewObs.size.toDouble()

        return BenchmarkSummary(
            totalHebrew = hebrewObs.size,
            coveredHebrew = matchedHebrew.size,
            totalNonHebrew = nonHebrewObs.size,
            falsePlaybacks = falsePlaybacks,
            medianEndToStartDelayMs = medianDelay,
            p95EndToStartDelayMs = p95Delay,
            medianAsrMs = percentile(asrDelays, 0.50),
            medianTranslateMs = percentile(translateDelays, 0.50),
            medianTtsOnsetMs = percentile(ttsDelays, 0.50),
            firstTwoMinMedianMs = firstMedian,
            lastTwoMinMedianMs = lastMedian,
            driftMs = drift,
            skippedCount = skippedCount,
            passDelay = matchedHebrew.isNotEmpty() && medianDelay <= 2000L && p95Delay <= 4000L,
            passDrift = matchedHebrew.isNotEmpty() && drift <= 500L && skippedCount == 0,
            passCoverage = coverageRatio >= 0.95,
            passFiltering = falsePlaybacks <= 1,
        )
    }

    fun percentile(values: List<Long>, p: Double): Long {
        if (values.isEmpty()) return 0L
        val sorted = values.sorted()
        val rank = ceil(p * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1]
    }
}
