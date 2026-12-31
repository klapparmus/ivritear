package com.klapparmus.hebrewpreter

import com.klapparmus.hebrewpreter.ai.AiCoreState
import com.klapparmus.hebrewpreter.ai.AiCoreStatusSnapshot
import com.klapparmus.hebrewpreter.ai.HebrewTranslator
import com.klapparmus.hebrewpreter.benchmark.BenchmarkRunner
import com.klapparmus.hebrewpreter.core.MonotonicClock
import com.klapparmus.hebrewpreter.core.RecordedTurn
import com.klapparmus.hebrewpreter.core.TargetLanguage
import com.klapparmus.hebrewpreter.data.LocalConversationStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import com.klapparmus.hebrewpreter.audio.AiCoreSpeechEngine
import com.klapparmus.hebrewpreter.audio.DirectTranslationStreamTracker
import com.klapparmus.hebrewpreter.audio.HebrewAudioBackend
import com.klapparmus.hebrewpreter.audio.ProbeAvailability
import com.klapparmus.hebrewpreter.audio.ProbeOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

private class FakeAiCoreTranslator(
    private val advanceClock: () -> Unit = {},
) : HebrewTranslator {
    override suspend fun checkAvailability(): AiCoreStatusSnapshot =
        AiCoreStatusSnapshot(AiCoreState.AVAILABLE, 0L, "Fake Ready")

    override fun downloadModel(): Flow<AiCoreStatusSnapshot> = emptyFlow()

    override suspend fun warmup() {}

    override suspend fun translate(hebrewChunk: String, targetLanguage: TargetLanguage): String? {
        advanceClock()
        return when (targetLanguage) {
            TargetLanguage.RUSSIAN -> "Перевод: ${hebrewChunk.length} симв."
            TargetLanguage.ENGLISH -> "Translation: ${hebrewChunk.length} chars."
        }
    }

    override fun close() {}
}

class AppPlatformTests {

    @Test
    fun localConversationStorePersistsReloadsExportsAndDeletes() {
        val tempDir = Files.createTempDirectory("hebrewpreter-store-test").toFile()
        try {
            val store = LocalConversationStore(tempDir)
            val meta = store.startSession(TargetLanguage.RUSSIAN)
            store.appendTurn(
                RecordedTurn(
                    id = "t1",
                    sessionId = meta.sessionId,
                    seqNo = 1L,
                    epochMs = 1_700_000_000_000L,
                    sourceStartMs = 0L,
                    sourceEndMs = 1200L,
                    hebrewText = "הרכבת יוצאת בשש",
                    translatedText = "Поезд отправляется в шесть.",
                    targetLanguage = TargetLanguage.RUSSIAN,
                ),
            )
            store.endSession(meta.sessionId)
            store.toggleBookmark("הרכבת")

            // Reload from disk to verify persistence
            val reloaded = LocalConversationStore(tempDir)
            assertEquals(1, reloaded.snapshot.value.sessions.size)
            assertEquals(1, reloaded.snapshot.value.turnsBySession[meta.sessionId]?.size)
            assertTrue(reloaded.snapshot.value.bookmarkedWords.contains("הרכבת"))

            val md = reloaded.exportSessionMarkdown(meta.sessionId)
            assertNotNull(md)
            assertTrue(md!!.contains("Поезд отправляется в шесть."))

            val json = reloaded.exportSessionJson(meta.sessionId)
            assertNotNull(json)
            assertTrue(json!!.contains("\"turns\""))

            val csv = reloaded.exportAllVocabularyCsv()
            assertTrue(csv.contains("\"הרכבת\""))

            reloaded.deleteSession(meta.sessionId)
            assertEquals(0, reloaded.snapshot.value.sessions.size)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun benchmarkRunnerScores200PhrasePackCleanly() = runTest {
        var fakeTimeMs = 1_000L
        val clock = MonotonicClock { fakeTimeMs }
        val translator = FakeAiCoreTranslator(advanceClock = { fakeTimeMs += 180L })

        val result = BenchmarkRunner.runAgainstTranslator(
            translator = translator,
            targetLanguage = TargetLanguage.RUSSIAN,
            clock = clock,
            deviceModel = "Google Pixel 10 (Simulated)",
            androidVersion = "Android 16 (API 36)",
        )
        assertEquals(100, result.summary.totalHebrew)
        assertEquals(100, result.summary.coveredHebrew)
        assertEquals(100, result.summary.totalNonHebrew)
        assertEquals(0, result.summary.falsePlaybacks)
        assertEquals(10, result.numberNegationChecks.size)
        assertEquals(180L, result.summary.medianTranslateMs)
        assertTrue(result.summary.passDelay)
        assertTrue(result.summary.passDrift)
        assertTrue(result.summary.passCoverage)
        assertTrue(result.summary.passFiltering)
        assertTrue(result.markdownReport.contains("# Hebrewpreter — On-Device AICore Gemma 4 Benchmark Report"))
    }

    @Test
    fun aiCoreSpeechEnginePrioritizesDirectSpeechTranslationThenGenAiAsr() {
        val direct = AiCoreSpeechEngine.selectBestStatus(
            targetLanguage = TargetLanguage.RUSSIAN,
            speechTranslation = ProbeOutcome(ProbeAvailability.AVAILABLE),
            genAiAsr = ProbeOutcome(ProbeAvailability.AVAILABLE),
            platformInstalled = false,
            platformDownloadable = false,
            platformSupported = true,
        )
        assertEquals(HebrewAudioBackend.AICORE_SPEECH_TRANSLATION, direct.backend)
        assertTrue(direct.directTranslationSupported)
        assertTrue(direct.hebrewInstalled)

        val genAiFallback = AiCoreSpeechEngine.selectBestStatus(
            targetLanguage = TargetLanguage.RUSSIAN,
            speechTranslation = ProbeOutcome(ProbeAvailability.UNAVAILABLE, 606),
            genAiAsr = ProbeOutcome(ProbeAvailability.DOWNLOADABLE),
            platformInstalled = false,
            platformDownloadable = false,
            platformSupported = true,
        )
        assertEquals(HebrewAudioBackend.AICORE_GENAI_ASR, genAiFallback.backend)
        assertFalse(genAiFallback.directTranslationSupported)
        assertTrue(genAiFallback.hebrewDownloadable)

        val allUnavailable = AiCoreSpeechEngine.selectBestStatus(
            targetLanguage = TargetLanguage.ENGLISH,
            speechTranslation = ProbeOutcome(ProbeAvailability.UNAVAILABLE, 606),
            genAiAsr = ProbeOutcome(ProbeAvailability.UNAVAILABLE),
            platformInstalled = false,
            platformDownloadable = false,
            platformSupported = true,
        )
        assertEquals(HebrewAudioBackend.UNAVAILABLE, allUnavailable.backend)
        assertFalse(allUnavailable.hebrewInstalled)
        assertTrue(allUnavailable.detail.contains("606"))
    }

    @Test
    fun directTranslationStreamTrackerCommitsOnPunctuationDivergenceAndFlush() {
        val tracker = DirectTranslationStreamTracker()
        assertEquals(emptyList<String>(), tracker.onEmission("The train"))
        assertEquals(
            listOf("The train leaves at six."),
            tracker.onEmission("The train leaves at six."),
        )
        // Growing next sentence on same stream
        assertEquals(emptyList<String>(), tracker.onEmission("The train leaves at six. Please hurry"))
        // Idle flush commits only the new suffix
        assertEquals("Please hurry", tracker.onIdleFlush())
        assertNull(tracker.onIdleFlush())
        // Divergent new utterance resets cleanly
        assertEquals(emptyList<String>(), tracker.onEmission("Thank you very much"))
        assertEquals(listOf("Thank you very much"), tracker.onEmission("See you tomorrow"))
        assertEquals("See you tomorrow", tracker.onIdleFlush())
    }
}
