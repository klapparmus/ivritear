package com.klapparmus.hebrewpreter.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeClock(var currentMs: Long = 0L) : MonotonicClock {
    override fun nowMs(): Long = currentMs
    fun advance(deltaMs: Long) {
        currentMs += deltaMs
    }
}

private data class SpokenCall(
    val utteranceId: String,
    val text: String,
    val language: TargetLanguage,
    val rate: Float,
)

private class RecordingTtsEngine(
    var acceptSpeak: Boolean = true,
) : TtsEnginePort {
    val spoken = mutableListOf<SpokenCall>()
    var stopCount: Int = 0

    override fun speak(
        utteranceId: String,
        text: String,
        language: TargetLanguage,
        rate: Float,
    ): Boolean {
        if (!acceptSpeak) return false
        spoken.add(SpokenCall(utteranceId, text, language, rate))
        return true
    }

    override fun stop() {
        stopCount++
    }
}

class CorePipelineTests {

    @Test
    fun ratePolicyHitsEveryExactBoundary() {
        val d1999 = PlaybackRatePolicy.chooseRate(nowMs = 1999L, sourceEndMs = 0L, estimatedTtsStartupMs = 0L)
        assertEquals(1.00f, d1999.rate, 0.001f)
        assertFalse(d1999.isBehind)

        val d2000 = PlaybackRatePolicy.chooseRate(nowMs = 2000L, sourceEndMs = 0L, estimatedTtsStartupMs = 0L)
        assertEquals(1.10f, d2000.rate, 0.001f)
        assertFalse(d2000.isBehind)

        val d2999 = PlaybackRatePolicy.chooseRate(nowMs = 2999L, sourceEndMs = 0L, estimatedTtsStartupMs = 0L)
        assertEquals(1.10f, d2999.rate, 0.001f)
        assertFalse(d2999.isBehind)

        val d3000 = PlaybackRatePolicy.chooseRate(nowMs = 3000L, sourceEndMs = 0L, estimatedTtsStartupMs = 0L)
        assertEquals(1.25f, d3000.rate, 0.001f)
        assertFalse(d3000.isBehind)

        val d4999 = PlaybackRatePolicy.chooseRate(nowMs = 4999L, sourceEndMs = 0L, estimatedTtsStartupMs = 0L)
        assertEquals(1.25f, d4999.rate, 0.001f)
        assertFalse(d4999.isBehind)

        val d5000 = PlaybackRatePolicy.chooseRate(nowMs = 5000L, sourceEndMs = 0L, estimatedTtsStartupMs = 0L)
        assertEquals(1.40f, d5000.rate, 0.001f)
        assertTrue(d5000.isBehind)

        // Includes estimated TTS startup time
        val withStartup = PlaybackRatePolicy.chooseRate(nowMs = 1850L, sourceEndMs = 0L, estimatedTtsStartupMs = 200L)
        assertEquals(1.10f, withStartup.rate, 0.001f)
        assertEquals(2050L, withStartup.estimatedLagMs)
    }

    @Test
    fun expiryAt8000MsPlaysAnd8100MsSkipsWithoutInterruptingActiveSpeech() {
        val clock = FakeClock(10_000L)
        val tts = RecordingTtsEngine()
        val controller = TtsQueueController(
            clock = clock,
            ttsEngine = tts,
            config = PlaybackPolicyConfig(maxQueueLagMs = 8000L, initialTtsStartupMs = 0L),
        )
        controller.setSession(sessionId = 1L, allowOutput = true)

        // Active utterance #1 starts playing at t=10_000 (sourceEnd=9500)
        val p1 = makeTranslated(sessionId = 1L, seqNo = 1L, sourceEndMs = 9500L, text = "Первая")
        // Waiting utterance #2: sourceEnd=2000 -> at t=10_000 age is 8000ms, at t=10_100 age is 8100ms
        val p2 = makeTranslated(sessionId = 1L, seqNo = 2L, sourceEndMs = 2000L, text = "Просрочена")
        // Waiting utterance #3: sourceEnd=2100 -> at t=10_100 age is EXACTLY 8000ms (must play!)
        val p3 = makeTranslated(sessionId = 1L, seqNo = 3L, sourceEndMs = 2100L, text = "Точно восемь")

        controller.enqueue(p1)
        controller.enqueue(p2)
        controller.enqueue(p3)

        // Active phrase #1 must NOT be cut off even while waiting phrases age
        assertEquals(1, tts.spoken.size)
        assertEquals("Первая", tts.spoken[0].text)

        clock.advance(100L) // t = 10_100
        controller.onUtteranceDone("1:1")

        // p2 (8100ms old) skipped; p3 (8000ms old) played at 1.40x Behind!
        assertEquals(2, tts.spoken.size)
        assertEquals("Точно восемь", tts.spoken[1].text)
        assertEquals(1.40f, tts.spoken[1].rate, 0.001f)
        assertEquals(1, controller.telemetry().skippedCount)
        assertEquals(1, controller.telemetry().missCount)
        assertTrue(controller.telemetry().isBehind)
    }

    @Test
    fun staleSessionCallbacksAreIgnoredAndWatchdogRecoversStalledTts() {
        val clock = FakeClock(1000L)
        val tts = RecordingTtsEngine()
        val controller = TtsQueueController(
            clock = clock,
            ttsEngine = tts,
            config = PlaybackPolicyConfig(utteranceTimeoutMs = 5000L, initialTtsStartupMs = 100L),
        )
        controller.setSession(sessionId = 1L, allowOutput = true)
        controller.enqueue(makeTranslated(1L, 1L, 800L, "Старая"))

        // Switch to session 2 (e.g. after BT disconnect/reconnect or Turn Off/On)
        controller.setSession(sessionId = 2L, allowOutput = true)
        controller.enqueue(makeTranslated(2L, 1L, 900L, "Новая 1"))
        controller.enqueue(makeTranslated(2L, 2L, 950L, "Новая 2"))

        // Late callback from session 1 must NOT advance session 2!
        controller.onUtteranceDone("1:1")
        assertEquals(2, tts.spoken.size) // 1:1 from old session + 2:1 currently active
        assertEquals("Новая 1", tts.spoken.last().text)

        // Simulate wedged TTS on 2:1 -> watchdog recovers and plays 2:2
        clock.advance(5000L)
        controller.checkWatchdog()
        assertEquals(3, tts.spoken.size)
        assertEquals("Новая 2", tts.spoken.last().text)
        assertEquals(1, controller.telemetry().missCount)
    }

    @Test
    fun sequenceReorderBufferRestoresOrderAndHandlesSuppressedTurns() {
        val buffer = SequenceReorderBuffer()
        val t1 = makeTranslated(1L, 1L, 1000L, "Один")
        val t2 = makeTranslated(1L, 2L, 2000L, "Два")
        val t4 = makeTranslated(1L, 4L, 4000L, "Четыре")

        // #2 and #4 arrive before #1; #3 was suppressed (__IGNORE__)
        assertTrue(buffer.submitTranslated(t2).isEmpty())
        assertTrue(buffer.submitTranslated(t4).isEmpty())
        assertTrue(buffer.markDropped(3L).isEmpty())

        // Once #1 arrives, #1, #2, and #4 flush strictly in order!
        val released = buffer.submitTranslated(t1)
        assertEquals(listOf("Один", "Два", "Четыре"), released.map { it.translatedText })
        assertEquals(0, buffer.pendingCount())
    }

    @Test
    fun liveClauseChunkerCommitsMidSentenceNeverRepeatsAndAllowsLaterRepeats() {
        val chunker = LiveClauseChunker(ChunkerConfig(minWordsForClauseCommit = 2, maxUncommittedWords = 4))
        chunker.resetSession(sessionId = 1L, nowMs = 0L)

        // Partial 1: 4 Hebrew words (unconfirmed yet -> wait for LocalAgreement-2)
        assertNull(chunker.onPartialTranscript("הרכבת יוצאת בשש בבוקר", 400L, TargetLanguage.RUSSIAN))

        // Partial 2: confirms first 4 words while speaker keeps talking mid-sentence (NO punctuation!)
        val c1 = chunker.onPartialTranscript("הרכבת יוצאת בשש בבוקר ואנחנו ניפגש", 900L, TargetLanguage.RUSSIAN)
        assertNotNull(c1)
        assertEquals("הרכבת יוצאת בשש בבוקר", c1!!.hebrewText)

        // Overlapping Partial 3: repeats already-committed words + continues -> must NOT repeat c1!
        assertNull(chunker.onPartialTranscript("הרכבת יוצאת בשש בבוקר ואנחנו ניפגש בתחנה", 1300L, TargetLanguage.RUSSIAN))

        // Final flush on 350ms pause commits ONLY remaining tail once
        val c2 = chunker.onFinalOrPauseFlush("הרכבת יוצאת בשש בבוקר ואנחנו ניפגש בתחנה", 1650L, TargetLanguage.RUSSIAN)
        assertNotNull(c2)
        assertEquals("ואנחנו ניפגש בתחנה", c2!!.hebrewText)

        // Same Hebrew words spoken again in a fresh later turn MUST play a second time!
        val repeat1 = chunker.onFinalOrPauseFlush("שלום חברים", 4000L, TargetLanguage.RUSSIAN)
        val repeat2 = chunker.onFinalOrPauseFlush("שלום חברים", 8000L, TargetLanguage.RUSSIAN)
        assertNotNull(repeat1)
        assertNotNull(repeat2)
        assertEquals("שלום חברים", repeat1!!.hebrewText)
        assertEquals("שלום חברים", repeat2!!.hebrewText)
        assertTrue(repeat2.seqNo > repeat1.seqNo)
    }

    @Test
    fun hebrewPreFilterAndPromptContractSuppressNonHebrewAndLeaks() {
        assertTrue(HebrewPreFilter.isCandidateHebrewPhrase("הרכבת יוצאת בשש"))
        assertFalse(HebrewPreFilter.isCandidateHebrewPhrase("I'll call you later"))
        assertFalse(HebrewPreFilter.isCandidateHebrewPhrase("Где вы сейчас?"))
        assertFalse(HebrewPreFilter.isCandidateHebrewPhrase("12345"))

        assertEquals("Поезд отправляется в шесть.", TranslationPromptContract.parseTranslationOutput("Поезд отправляется в шесть."))
        assertEquals("The train leaves at six.", TranslationPromptContract.parseTranslationOutput("\"The train leaves at six.\""))
        assertNull(TranslationPromptContract.parseTranslationOutput("__IGNORE__"))
        assertNull(TranslationPromptContract.parseTranslationOutput("הרכבת יוצאת בשש"))
        assertNull(TranslationPromptContract.parseTranslationOutput("I cannot translate this text"))
    }

    @Test
    fun alwaysOnStateMachineHandlesBluetoothStandbyAndAutoResume() {
        val sm = AlwaysOnSessionStateMachine()
        assertEquals(AlwaysOnMode.OFF, sm.mode)

        val on = sm.turnOn(bluetoothConnected = true)
        assertEquals(AlwaysOnMode.LISTENING, on.mode)
        assertTrue(on.outputAllowed)
        assertTrue(on.shouldCapture)

        // Earbud disconnects while ON -> immediate speaker block + buffer wipe + new sessionId
        val lost = sm.onBluetoothChanged(bluetoothConnected = false)
        assertEquals(AlwaysOnMode.EARBUD_STANDBY, lost.mode)
        assertFalse(lost.outputAllowed)
        assertFalse(lost.shouldCapture)
        assertTrue(lost.clearBuffers)
        assertTrue(lost.sessionId > on.sessionId)

        // Earbud reconnects while still ON -> automatically resumes fresh without manual Resume!
        val back = sm.onBluetoothChanged(bluetoothConnected = true)
        assertEquals(AlwaysOnMode.LISTENING, back.mode)
        assertTrue(back.outputAllowed)
        assertTrue(back.shouldCapture)
        assertTrue(back.clearBuffers)
        assertTrue(back.sessionId > lost.sessionId)

        // Explicit Turn Off stops everything
        val off = sm.turnOff()
        assertEquals(AlwaysOnMode.OFF, off.mode)
        assertFalse(off.outputAllowed)
        assertFalse(off.shouldCapture)
        assertTrue(off.clearBuffers)
    }

    @Test
    fun vocabularyExtractionAndExportFormatsWorkOffline() {
        val turns = listOf(
            RecordedTurn("1", "s1", 1L, 1_700_000_000_000L, 0L, 1500L, "הרכבת יוצאת בשש!", "Поезд отправляется в шесть.", TargetLanguage.RUSSIAN),
            RecordedTurn("2", "s1", 2L, 1_700_000_005_000L, 2000L, 3500L, "הרכבת מאחרת", "Поезд опаздывает.", TargetLanguage.RUSSIAN),
        )
        val vocab = VocabularyExtractor.extractFromTurns(turns, bookmarkedKeys = setOf("מאחרת"))
        assertEquals("מאחרת", vocab.first().normalizedKey) // bookmarked first
        val trainEntry = vocab.first { it.normalizedKey == "הרכבת" }
        assertEquals(2, trainEntry.occurrences)

        val csv = ConversationExporter.exportVocabularyCsv(vocab)
        assertTrue(csv.startsWith("\uFEFFhebrew_word,"))
        assertTrue(csv.contains("\"הרכבת\""))
        assertTrue(csv.contains("\"Поезд опаздывает.\""))

        val meta = ConversationSessionMeta("s1", 1_700_000_000_000L, 1_700_000_010_000L, TargetLanguage.RUSSIAN, 2, "audio.wav")
        val md = ConversationExporter.exportSessionMarkdown(meta, turns)
        assertTrue(md.contains("# Hebrewpreter Conversation"))
        assertTrue(md.contains("audio.wav"))

        val json = ConversationExporter.exportSessionJson(meta, turns)
        assertTrue(json.contains("\"sessionId\": \"s1\""))
        assertTrue(json.contains("\"turns\""))
    }

    @Test
    fun benchmarkScorerComputesDelayDriftCoverageAndFiltering() {
        val obs = mutableListOf<BenchmarkObservation>()
        for (i in 1..100) {
            val endMs = i * 5000L
            // First 2 min ~1100ms delay, last 2 min ~1400ms delay (drift 300ms <= 500ms)
            val delay = if (endMs <= 120_000L) 1100L else 1400L
            obs.add(
                BenchmarkObservation(
                    phraseId = "he-$i",
                    isHebrew = true,
                    sourceStartMs = endMs - 1800L,
                    sourceEndMs = endMs,
                    asrDoneMs = endMs + 450L,
                    translationDoneMs = endMs + 700L,
                    playbackOnsetMs = endMs + delay,
                    translatedText = "Перевод $i",
                ),
            )
        }
        for (i in 1..100) {
            obs.add(
                BenchmarkObservation(
                    phraseId = "non-$i",
                    isHebrew = false,
                    sourceStartMs = i * 4000L,
                    sourceEndMs = i * 4000L + 1200L,
                    asrDoneMs = null,
                    translationDoneMs = null,
                    playbackOnsetMs = if (i == 50) i * 4000L + 2200L else null, // 1 false playback (<= 1 passes)
                    translatedText = null,
                ),
            )
        }
        val summary = BenchmarkScorer.score(obs, totalDurationMs = 500_000L, skippedCount = 0)
        assertTrue(summary.passDelay)
        assertTrue(summary.passDrift)
        assertTrue(summary.passCoverage)
        assertTrue(summary.passFiltering)
        assertEquals(100, summary.coveredHebrew)
        assertEquals(1, summary.falsePlaybacks)
        assertEquals(300L, summary.driftMs)
    }

    private fun makeTranslated(
        sessionId: Long,
        seqNo: Long,
        sourceEndMs: Long,
        text: String,
    ): TranslatedPhrase = TranslatedPhrase(
        chunk = PhraseChunk(
            sessionId = sessionId,
            seqNo = seqNo,
            sourceStartMs = (sourceEndMs - 1000L).coerceAtLeast(0L),
            sourceEndMs = sourceEndMs,
            hebrewText = "שלום עולם",
            targetLanguage = TargetLanguage.RUSSIAN,
        ),
        translatedText = text,
        asrDoneMs = sourceEndMs + 300L,
        translationDoneMs = sourceEndMs + 500L,
    )
}
