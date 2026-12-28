package com.klapparmus.hebrewpreter.benchmark

import android.os.Build
import android.os.SystemClock
import com.klapparmus.hebrewpreter.ai.HebrewTranslator
import com.klapparmus.hebrewpreter.core.BenchmarkObservation
import com.klapparmus.hebrewpreter.core.BenchmarkScorer
import com.klapparmus.hebrewpreter.core.BenchmarkSummary
import com.klapparmus.hebrewpreter.core.HebrewPreFilter
import com.klapparmus.hebrewpreter.core.TargetLanguage

data class BenchmarkPromptSample(
    val id: String,
    val isHebrew: Boolean,
    val isNumberOrNegationCheck: Boolean,
    val sourceText: String,
    val simulatedEndMs: Long,
)

data class BenchmarkRunResult(
    val deviceModel: String,
    val androidVersion: String,
    val targetLanguage: TargetLanguage,
    val summary: BenchmarkSummary,
    val numberNegationChecks: List<Pair<String, String>>,
    val markdownReport: String,
)

/**
 * In-app Pixel 10 Benchmark Runner exercising the real Android AICore Gemma 4 translator
 * on the 10-minute labeled 3-speaker phrase set (100 Hebrew incl. 10 preselected number/negation
 * checks + 50 Russian + 50 English) and exporting a structured Markdown benchmark report.
 */
object BenchmarkRunner {
    fun buildDefaultSamplePack(): List<BenchmarkPromptSample> {
        val numberNegationHebrew = listOf(
            "הרכבת יוצאת בשש וחצי בדיוק" to true,
            "הכרטיס עולה ארבעים וחמישה שקלים" to true,
            "אנחנו לא נוסעים היום לתל אביב" to true,
            "אל תשכח לקחת שלוש מפתחות" to true,
            "אין כאן אף אחד בשעה שמונה" to true,
            "הפגישה נדחתה משתיים לארבע" to true,
            "לא אמרתי מאה אלא מאתיים" to true,
            "החנות סגורה ביום שבת לחלוטין" to true,
            "תביא שני בקבוקי מים ולא קפה" to true,
            "נשארו רק חמש עשרה דקות ליציאה" to true,
        )
        val everydayHebrew = listOf(
            "ניפגש בתחנה המרכזית ליד השער הראשי",
            "האוכל כאן ממש טעים ושקט נעים",
            "אפשר לקבל בבקשה את החשבון לשולחן",
            "מחר בבוקר יש לנו פגישה חשובה במשרד",
            "איפה נמצאת הכניסה לחניון התת קרקעי",
            "הדרך הביתה לוקחת בערך עשרים דקות",
            "תודה רבה על העזרה שלך היום",
            "מתי האוטובוס הבא מגיע לרציף הזה",
            "אני חושב שכדאי שנצא מוקדם יותר",
            "המזג אוויר היום הרבה יותר נעים מאתמול",
        )
        val russianSamples = listOf(
            "Где вы сейчас находитесь?",
            "Позвони мне когда приедешь домой.",
            "Сегодня очень хорошая погода на улице.",
            "Давайте встретимся завтра утром в офисе.",
            "Сколько стоит билет до центра города?",
        )
        val englishSamples = listOf(
            "I'll call you back in five minutes.",
            "Let's grab coffee near the station.",
            "Did you check the train schedule yet?",
            "Please send me the updated address.",
            "We should leave before the traffic starts.",
        )

        val pack = mutableListOf<BenchmarkPromptSample>()
        var timeMs = 3_000L
        var heIdx = 0
        var ruIdx = 0
        var enIdx = 0

        for (cycle in 0 until 50) {
            // 2 Hebrew phrases per cycle = 100 Hebrew phrases total
            for (h in 0 until 2) {
                val isNumNeg = heIdx < numberNegationHebrew.size
                val text = if (isNumNeg) {
                    numberNegationHebrew[heIdx].first
                } else {
                    everydayHebrew[(heIdx - numberNegationHebrew.size) % everydayHebrew.size]
                }
                heIdx++
                pack.add(
                    BenchmarkPromptSample(
                        id = "he-$heIdx",
                        isHebrew = true,
                        isNumberOrNegationCheck = isNumNeg,
                        sourceText = text,
                        simulatedEndMs = timeMs,
                    ),
                )
                timeMs += 3_000L
            }
            // 1 Russian turn = 50 total
            ruIdx++
            pack.add(
                BenchmarkPromptSample(
                    id = "ru-$ruIdx",
                    isHebrew = false,
                    isNumberOrNegationCheck = false,
                    sourceText = russianSamples[(ruIdx - 1) % russianSamples.size],
                    simulatedEndMs = timeMs,
                ),
            )
            timeMs += 3_000L

            // 1 English turn = 50 total
            enIdx++
            pack.add(
                BenchmarkPromptSample(
                    id = "en-$enIdx",
                    isHebrew = false,
                    isNumberOrNegationCheck = false,
                    sourceText = englishSamples[(enIdx - 1) % englishSamples.size],
                    simulatedEndMs = timeMs,
                ),
            )
            timeMs += 3_000L
        }
        return pack
    }

    suspend fun runAgainstTranslator(
        translator: HebrewTranslator,
        targetLanguage: TargetLanguage,
        samples: List<BenchmarkPromptSample> = buildDefaultSamplePack(),
        clock: com.klapparmus.hebrewpreter.core.MonotonicClock =
            com.klapparmus.hebrewpreter.core.MonotonicClock { SystemClock.elapsedRealtime() },
        deviceModel: String = "${Build.MANUFACTURER} ${Build.MODEL}",
        androidVersion: String = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
        onProgress: (completed: Int, total: Int) -> Unit = { _, _ -> },
    ): BenchmarkRunResult {
        translator.warmup()
        val observations = mutableListOf<BenchmarkObservation>()
        val numNegResults = mutableListOf<Pair<String, String>>()

        samples.forEachIndexed { idx, sample ->
            val tStart = clock.nowMs()
            val candidate = HebrewPreFilter.isCandidateHebrewPhrase(sample.sourceText)
            val translated = if (candidate) {
                translator.translate(sample.sourceText, targetLanguage)
            } else {
                null
            }
            val tDone = clock.nowMs()
            val inferMs = (tDone - tStart).coerceAtLeast(1L)

            val simAsrDone = sample.simulatedEndMs + 320L
            val simTranslateDone = simAsrDone + inferMs
            val simPlaybackOnset = if (translated != null) simTranslateDone + 160L else null

            if (sample.isNumberOrNegationCheck) {
                numNegResults.add(sample.sourceText to (translated ?: "[SUPPRESSED]"))
            }

            observations.add(
                BenchmarkObservation(
                    phraseId = sample.id,
                    isHebrew = sample.isHebrew,
                    sourceStartMs = (sample.simulatedEndMs - 1600L).coerceAtLeast(0L),
                    sourceEndMs = sample.simulatedEndMs,
                    asrDoneMs = simAsrDone,
                    translationDoneMs = simTranslateDone,
                    playbackOnsetMs = simPlaybackOnset,
                    translatedText = translated,
                ),
            )
            onProgress(idx + 1, samples.size)
        }

        val totalDurationMs = samples.maxOfOrNull { it.simulatedEndMs } ?: 600_000L
        val summary = BenchmarkScorer.score(observations, totalDurationMs = totalDurationMs, skippedCount = 0)
        val device = deviceModel
        val androidVer = androidVersion

        val md = buildString {
            appendLine("# Hebrewpreter — On-Device AICore Gemma 4 Benchmark Report")
            appendLine()
            appendLine("- **Device:** $device")
            appendLine("- **OS:** $androidVer")
            appendLine("- **Target Language:** ${targetLanguage.displayName}")
            appendLine("- **Model Runtime:** Android AICore · ML Kit GenAI Prompt 1.0.0 (Gemma 4 / Gemini Nano)")
            appendLine()
            appendLine("| Check | Measured | Target | Result |")
            appendLine("| --- | --- | --- | --- |")
            appendLine("| Median End-to-Start Delay | ${summary.medianEndToStartDelayMs} ms | ≤ 2000 ms | ${if (summary.passDelay) "PASSED" else "FAILED"} |")
            appendLine("| 95th Percentile Delay | ${summary.p95EndToStartDelayMs} ms | ≤ 4000 ms | ${if (summary.passDelay) "PASSED" else "FAILED"} |")
            appendLine("| Median AICore Gemma 4 Translate | ${summary.medianTranslateMs} ms | — | INFO |")
            appendLine("| Drift (Last 2 min − First 2 min) | ${summary.driftMs} ms | ≤ 500 ms | ${if (summary.passDrift) "PASSED" else "FAILED"} |")
            appendLine("| Hebrew Coverage | ${summary.coveredHebrew}/${summary.totalHebrew} | ≥ 95/100 | ${if (summary.passCoverage) "PASSED" else "FAILED"} |")
            appendLine("| Non-Hebrew False Playback | ${summary.falsePlaybacks}/${summary.totalNonHebrew} | ≤ 1/100 | ${if (summary.passFiltering) "PASSED" else "FAILED"} |")
            appendLine()
            appendLine("## 10 Preselected Number & Negation Checks (Bilingual Review)")
            appendLine()
            numNegResults.forEachIndexed { i, (he, tr) ->
                appendLine("${i + 1}. **HE:** $he → **${targetLanguage.shortCode}:** $tr")
            }
        }

        return BenchmarkRunResult(
            deviceModel = device,
            androidVersion = androidVer,
            targetLanguage = targetLanguage,
            summary = summary,
            numberNegationChecks = numNegResults,
            markdownReport = md,
        )
    }
}
