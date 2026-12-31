package com.klapparmus.hebrewpreter.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.common.audio.AudioSource
import com.google.mlkit.genai.speechrecognition.SpeechRecognition
import com.google.mlkit.genai.speechrecognition.SpeechRecognizer
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerOptions
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerRequest
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerResponse
import com.google.mlkit.genai.speechtranslation.SpeechTranslation
import com.google.mlkit.genai.speechtranslation.SpeechTranslator
import com.google.mlkit.genai.speechtranslation.SpeechTranslatorOptions
import com.google.mlkit.genai.speechtranslation.SpeechTranslatorRequest
import com.google.mlkit.genai.speechtranslation.SpeechTranslatorResponse
import com.google.mlkit.genai.speechtranslation.TranslationAudio
import com.klapparmus.hebrewpreter.ai.PrivacySafeLogger
import com.klapparmus.hebrewpreter.core.TargetLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.math.sqrt

enum class ProbeAvailability {
    AVAILABLE,
    DOWNLOADABLE,
    DOWNLOADING,
    UNAVAILABLE,
}

data class ProbeOutcome(
    val availability: ProbeAvailability,
    val errorCode: Int? = null,
) {
    fun shortLabel(): String = when (availability) {
        ProbeAvailability.AVAILABLE -> "ready"
        ProbeAvailability.DOWNLOADABLE -> "downloadable"
        ProbeAvailability.DOWNLOADING -> "downloading"
        ProbeAvailability.UNAVAILABLE -> if (errorCode != null) "unavailable ($errorCode)" else "unavailable"
    }
}

/**
 * Deduplicates streaming incremental text emitted by ML Kit GenAI Speech Translation
 * into clean phrase commits for earbud TTS playback and local session history.
 */
class DirectTranslationStreamTracker {
    private var lastEmitted: String = ""
    private var committedPrefix: String = ""

    fun onEmission(rawText: String): List<String> {
        val text = rawText.trim()
        if (text.isEmpty()) return emptyList()

        val commits = mutableListOf<String>()

        if (committedPrefix.isNotEmpty() && text.startsWith(committedPrefix)) {
            val delta = text.removePrefix(committedPrefix).trim()
            lastEmitted = text
            if (shouldCommitOnPunctuation(delta)) {
                commits.add(delta)
                committedPrefix = text
            }
            return commits
        }

        if (lastEmitted.isNotEmpty() && !text.startsWith(lastEmitted)) {
            val previousTail = lastEmitted.removePrefix(committedPrefix).trim()
            if (previousTail.isNotEmpty()) {
                commits.add(previousTail)
            }
            committedPrefix = ""
        }

        lastEmitted = text
        if (shouldCommitOnPunctuation(text)) {
            commits.add(text)
            committedPrefix = text
        }
        return commits
    }

    fun onIdleFlush(): String? {
        val tail = lastEmitted.removePrefix(committedPrefix).trim()
        if (tail.isEmpty()) return null
        committedPrefix = lastEmitted
        return tail
    }

    fun reset() {
        lastEmitted = ""
        committedPrefix = ""
    }

    private fun shouldCommitOnPunctuation(segment: String): Boolean {
        if (segment.length < 8) return false
        val last = segment.last()
        return last == '.' || last == '!' || last == '?' || last == '…'
    }
}

/**
 * Unified on-device Hebrew audio engine for Pixel 10 AICore.
 *
 * Probing & execution priority (all 100% on-device, zero in-app model bundle):
 * 1. ML Kit GenAI Speech Translation (direct Hebrew PCM audio -> target language text on AICore, no ASR)
 * 2. ML Kit GenAI Speech Recognition (MODE_ADVANCED Gemini Nano on AICore -> existing Gemma 4 Prompt translator)
 * 3. Android platform On-Device SpeechRecognizer (fallback when OS he-IL offline pack exists)
 */
class AiCoreSpeechEngine(
    private val context: Context,
    private val onPartialHebrew: (String) -> Unit,
    private val onFinalHebrew: (String) -> Unit,
    private val onDirectTranslationPartial: (String) -> Unit = {},
    private val onDirectTranslationFinal: (String) -> Unit = {},
    private val onRmsNormalized: (Float) -> Unit = {},
    private val onRawPcmChunk: (ByteArray, Int) -> Unit = { _, _ -> },
) {
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val platformFallback = OnDeviceHebrewRecognizer(
        context = context,
        onPartialText = onPartialHebrew,
        onFinalText = onFinalHebrew,
        onRmsChangedDb = { db ->
            onRmsNormalized(((db + 2f) / 12f).coerceIn(0f, 1f))
        },
    )

    private val _status = MutableStateFlow(OfflineHebrewAsrStatus())
    val status: StateFlow<OfflineHebrewAsrStatus> = _status.asStateFlow()

    @Volatile
    private var shouldBeListening: Boolean = false
    private var activeTargetLanguage: TargetLanguage = TargetLanguage.RUSSIAN

    private var captureJob: Job? = null
    private var idleFlushJob: Job? = null
    private var downloadJob: Job? = null
    private var activeSpeechTranslator: SpeechTranslator? = null
    private var activeGenAiRecognizer: SpeechRecognizer? = null

    private val streamTracker = DirectTranslationStreamTracker()
    private val trackerLock = Any()

    fun probeReadiness(targetLanguage: TargetLanguage) {
        activeTargetLanguage = targetLanguage
        engineScope.launch {
            val stProbe = probeSpeechTranslation(targetLanguage)
            val genAiProbe = probeGenAiSpeechRecognition()
            val platformStatus = probePlatformAsr()

            val resolved = selectBestStatus(
                targetLanguage = targetLanguage,
                speechTranslation = stProbe,
                genAiAsr = genAiProbe,
                platformInstalled = platformStatus.hebrewInstalled,
                platformDownloadable = platformStatus.hebrewDownloadable,
                platformSupported = platformStatus.onDeviceSupported,
            )
            _status.value = resolved
            PrivacySafeLogger.event(
                "hebrew_audio_probe_done",
                "backend" to resolved.backend.name,
                "ready" to resolved.hebrewInstalled,
                "downloadable" to resolved.hebrewDownloadable,
                "direct" to resolved.directTranslationSupported,
            )
        }
    }

    fun triggerDownload(targetLanguage: TargetLanguage) {
        activeTargetLanguage = targetLanguage
        val current = _status.value
        when (current.backend) {
            HebrewAudioBackend.AICORE_SPEECH_TRANSLATION -> startSpeechTranslationDownload(targetLanguage)
            HebrewAudioBackend.AICORE_GENAI_ASR -> startGenAiAsrDownload(targetLanguage)
            HebrewAudioBackend.PLATFORM_ON_DEVICE_ASR -> {
                platformFallback.triggerHebrewModelDownload()
                engineScope.launch {
                    delay(2000L)
                    probeReadiness(targetLanguage)
                }
            }

            else -> probeReadiness(targetLanguage)
        }
    }

    fun startAlwaysOn(targetLanguage: TargetLanguage) {
        activeTargetLanguage = targetLanguage
        shouldBeListening = true
        stopCaptureInternal()

        captureJob = engineScope.launch {
            if (_status.value.backend == HebrewAudioBackend.CHECKING) {
                val stProbe = probeSpeechTranslation(targetLanguage)
                val genAiProbe = probeGenAiSpeechRecognition()
                val platformStatus = probePlatformAsr()
                _status.value = selectBestStatus(
                    targetLanguage = targetLanguage,
                    speechTranslation = stProbe,
                    genAiAsr = genAiProbe,
                    platformInstalled = platformStatus.hebrewInstalled,
                    platformDownloadable = platformStatus.hebrewDownloadable,
                    platformSupported = platformStatus.onDeviceSupported,
                )
            }

            when (_status.value.backend) {
                HebrewAudioBackend.AICORE_SPEECH_TRANSLATION -> runSpeechTranslationLoop(targetLanguage)
                HebrewAudioBackend.AICORE_GENAI_ASR -> runGenAiAsrLoop()
                HebrewAudioBackend.PLATFORM_ON_DEVICE_ASR -> platformFallback.startAlwaysOn()
                else -> PrivacySafeLogger.warn("hebrew_audio_start_unavailable")
            }
        }
    }

    fun updateTargetLanguage(targetLanguage: TargetLanguage) {
        val changed = activeTargetLanguage != targetLanguage
        activeTargetLanguage = targetLanguage
        if (!changed) return

        if (shouldBeListening && _status.value.backend == HebrewAudioBackend.AICORE_SPEECH_TRANSLATION) {
            startAlwaysOn(targetLanguage)
        } else {
            probeReadiness(targetLanguage)
        }
    }

    fun stopAlwaysOn() {
        shouldBeListening = false
        stopCaptureInternal()
    }

    fun usesDirectAudioRecord(): Boolean =
        _status.value.backend == HebrewAudioBackend.AICORE_SPEECH_TRANSLATION

    fun close() {
        stopAlwaysOn()
        downloadJob?.cancel()
        downloadJob = null
        engineScope.cancel()
    }

    private fun stopCaptureInternal() {
        idleFlushJob?.cancel()
        idleFlushJob = null
        captureJob?.cancel()
        captureJob = null
        platformFallback.stopAlwaysOn()

        val st = activeSpeechTranslator
        activeSpeechTranslator = null
        if (st != null) {
            runCatching { st.close() }
        }

        val sr = activeGenAiRecognizer
        activeGenAiRecognizer = null
        if (sr != null) {
            runCatching { sr.close() }
        }

        val tail = synchronized(trackerLock) {
            val flushed = streamTracker.onIdleFlush()
            streamTracker.reset()
            flushed
        }
        if (!tail.isNullOrBlank()) {
            onDirectTranslationFinal(tail)
        }
    }

    private fun startSpeechTranslationDownload(targetLanguage: TargetLanguage) {
        downloadJob?.cancel()
        downloadJob = engineScope.launch {
            val targetLocale = Locale.forLanguageTag(targetLanguage.localeTag)
            val options = SpeechTranslatorOptions.Builder(HEBREW_LOCALE, targetLocale).build()
            val client = SpeechTranslation.getClient(options)
            try {
                _status.value = _status.value.copy(
                    downloading = true,
                    hebrewDownloadable = false,
                    detail = "Starting AICore Speech Translation download...",
                )
                client.download().collect { dl ->
                    when (dl) {
                        is DownloadStatus.DownloadStarted -> {
                            PrivacySafeLogger.event("aicore_st_download_started")
                            _status.value = _status.value.copy(
                                downloading = true,
                                detail = "Downloading AICore Speech Translation...",
                            )
                        }

                        is DownloadStatus.DownloadProgress -> {
                            val mb = dl.totalBytesDownloaded / (1024L * 1024L)
                            _status.value = _status.value.copy(
                                downloading = true,
                                detail = "Downloading AICore Speech Translation ($mb MB)...",
                            )
                        }

                        DownloadStatus.DownloadCompleted -> {
                            PrivacySafeLogger.event("aicore_st_download_complete")
                            _status.value = _status.value.copy(
                                downloading = false,
                                hebrewInstalled = true,
                                directTranslationSupported = true,
                                detail = "AICore Speech Translation (HE → ${targetLanguage.shortCode}) ready",
                            )
                        }

                        is DownloadStatus.DownloadFailed -> {
                            PrivacySafeLogger.warn("aicore_st_download_failed", dl.e.errorCode)
                            _status.value = _status.value.copy(
                                downloading = false,
                                hebrewDownloadable = true,
                                detail = "Speech Translation download failed (${dl.e.errorCode}) — tap Download to retry",
                            )
                        }
                    }
                }
            } catch (e: GenAiException) {
                PrivacySafeLogger.warn("aicore_st_download_exception", e.errorCode)
                _status.value = _status.value.copy(
                    downloading = false,
                    hebrewDownloadable = true,
                    detail = "Speech Translation download error (${e.errorCode})",
                )
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                PrivacySafeLogger.warn("aicore_st_download_throwable")
            } finally {
                runCatching { client.close() }
                probeReadiness(targetLanguage)
            }
        }
    }

    private fun startGenAiAsrDownload(targetLanguage: TargetLanguage) {
        downloadJob?.cancel()
        downloadJob = engineScope.launch {
            val options = SpeechRecognizerOptions.Builder().apply {
                locale = HEBREW_LOCALE
                preferredMode = SpeechRecognizerOptions.Mode.MODE_ADVANCED
            }.build()
            val client = SpeechRecognition.getClient(options)
            try {
                _status.value = _status.value.copy(
                    downloading = true,
                    hebrewDownloadable = false,
                    detail = "Starting AICore GenAI Speech Recognition download...",
                )
                client.download().collect { dl ->
                    when (dl) {
                        is DownloadStatus.DownloadStarted -> {
                            PrivacySafeLogger.event("aicore_sr_download_started")
                            _status.value = _status.value.copy(
                                downloading = true,
                                detail = "Downloading AICore GenAI Speech Recognition...",
                            )
                        }

                        is DownloadStatus.DownloadProgress -> {
                            val mb = dl.totalBytesDownloaded / (1024L * 1024L)
                            _status.value = _status.value.copy(
                                downloading = true,
                                detail = "Downloading AICore GenAI ASR ($mb MB)...",
                            )
                        }

                        DownloadStatus.DownloadCompleted -> {
                            PrivacySafeLogger.event("aicore_sr_download_complete")
                            _status.value = _status.value.copy(
                                downloading = false,
                                hebrewInstalled = true,
                                detail = "AICore GenAI Speech Recognition (he-IL, Gemini Nano) ready",
                            )
                        }

                        is DownloadStatus.DownloadFailed -> {
                            PrivacySafeLogger.warn("aicore_sr_download_failed", dl.e.errorCode)
                            _status.value = _status.value.copy(
                                downloading = false,
                                hebrewDownloadable = true,
                                detail = "GenAI ASR download failed (${dl.e.errorCode}) — tap Download to retry",
                            )
                        }
                    }
                }
            } catch (e: GenAiException) {
                PrivacySafeLogger.warn("aicore_sr_download_exception", e.errorCode)
                _status.value = _status.value.copy(
                    downloading = false,
                    hebrewDownloadable = true,
                    detail = "GenAI ASR download error (${e.errorCode})",
                )
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                PrivacySafeLogger.warn("aicore_sr_download_throwable")
            } finally {
                runCatching { client.close() }
                probeReadiness(targetLanguage)
            }
        }
    }

    private suspend fun runSpeechTranslationLoop(targetLanguage: TargetLanguage) {
        val targetLocale = Locale.forLanguageTag(targetLanguage.localeTag)
        var consecutiveErrors = 0

        while (shouldBeListening && engineScope.isActive) {
            val options = SpeechTranslatorOptions.Builder(HEBREW_LOCALE, targetLocale).build()
            val client = SpeechTranslation.getClient(options)
            activeSpeechTranslator = client
            synchronized(trackerLock) { streamTracker.reset() }

            try {
                val request = SpeechTranslatorRequest.Builder(micPcmAudioFlow()).build()
                PrivacySafeLogger.event("aicore_st_session_start", "target" to targetLanguage.shortCode)
                client.startTranslation(request).collect { response ->
                    if (!shouldBeListening) return@collect
                    when (response) {
                        is SpeechTranslatorResponse.Text -> {
                            consecutiveErrors = 0
                            val text = response.translatedText.trim()
                            if (text.isNotEmpty()) {
                                onDirectTranslationPartial(text)
                                val commits = synchronized(trackerLock) {
                                    streamTracker.onEmission(text)
                                }
                                commits.forEach { committed -> onDirectTranslationFinal(committed) }
                                scheduleIdleFlush()
                            }
                        }

                        is SpeechTranslatorResponse.Audio -> {
                            // Text output drives earbud TTS with our pace-adaptive queue
                        }

                        is SpeechTranslatorResponse.ErrorResponse -> {
                            consecutiveErrors++
                            PrivacySafeLogger.warn("aicore_st_stream_error", response.e.errorCode)
                        }

                        SpeechTranslatorResponse.CompletedResponse -> {
                            flushTrackerTail()
                        }
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: GenAiException) {
                consecutiveErrors++
                PrivacySafeLogger.warn("aicore_st_exception", e.errorCode)
            } catch (_: Throwable) {
                consecutiveErrors++
                PrivacySafeLogger.warn("aicore_st_throwable")
            } finally {
                flushTrackerTail()
                runCatching { client.stopTranslation() }
                runCatching { client.close() }
                if (activeSpeechTranslator === client) {
                    activeSpeechTranslator = null
                }
            }

            if (shouldBeListening) {
                val backoffMs = (250L * consecutiveErrors.coerceAtLeast(1)).coerceAtMost(2000L)
                delay(backoffMs)
            }
        }
    }

    private suspend fun runGenAiAsrLoop() {
        var consecutiveErrors = 0

        while (shouldBeListening && engineScope.isActive) {
            val options = SpeechRecognizerOptions.Builder().apply {
                locale = HEBREW_LOCALE
                preferredMode = SpeechRecognizerOptions.Mode.MODE_ADVANCED
            }.build()
            val client = SpeechRecognition.getClient(options)
            activeGenAiRecognizer = client
            val audioSource = AudioSource.fromMic()

            try {
                val request = SpeechRecognizerRequest.Builder().apply {
                    this.audioSource = audioSource
                }.build()
                PrivacySafeLogger.event("aicore_sr_session_start")
                client.startRecognition(request).collect { response ->
                    if (!shouldBeListening) return@collect
                    when (response) {
                        is SpeechRecognizerResponse.PartialTextResponse -> {
                            consecutiveErrors = 0
                            val text = response.text.trim()
                            if (text.isNotEmpty()) onPartialHebrew(text)
                        }

                        is SpeechRecognizerResponse.FinalTextResponse -> {
                            consecutiveErrors = 0
                            val text = response.text.trim()
                            if (text.isNotEmpty()) onFinalHebrew(text)
                        }

                        is SpeechRecognizerResponse.AudioLevelResponse -> {
                            val normalized = (response.audioLevel / 100f).coerceIn(0f, 1f)
                            onRmsNormalized(normalized)
                        }

                        is SpeechRecognizerResponse.ErrorResponse -> {
                            consecutiveErrors++
                            PrivacySafeLogger.warn("aicore_sr_stream_error", response.e.errorCode)
                        }

                        SpeechRecognizerResponse.CompletedResponse -> {
                            // Restart immediately for continuous listening
                        }
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: GenAiException) {
                consecutiveErrors++
                PrivacySafeLogger.warn("aicore_sr_exception", e.errorCode)
            } catch (_: Throwable) {
                consecutiveErrors++
                PrivacySafeLogger.warn("aicore_sr_throwable")
            } finally {
                runCatching { client.stopRecognition() }
                runCatching { audioSource.close() }
                runCatching { client.close() }
                if (activeGenAiRecognizer === client) {
                    activeGenAiRecognizer = null
                }
            }

            if (shouldBeListening) {
                val backoffMs = (200L * consecutiveErrors.coerceAtLeast(1)).coerceAtMost(2000L)
                delay(backoffMs)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun micPcmAudioFlow(): Flow<TranslationAudio> = flow {
        val sampleRate = 16_000
        val chunkBytes = 3_200 // 100ms of 16 kHz 16-bit mono PCM
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(chunkBytes)

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2,
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            throw IllegalStateException("AudioRecord failed to initialize")
        }

        val buffer = ByteArray(chunkBytes)
        try {
            recorder.startRecording()
            while (shouldBeListening) {
                val read = recorder.read(buffer, 0, buffer.size)
                if (read > 0) {
                    val copy = buffer.copyOf(read)
                    onRawPcmChunk(copy, read)
                    onRmsNormalized(computePcmRmsNormalized(copy, read))
                    emit(TranslationAudio(HEBREW_LOCALE, copy))
                } else {
                    delay(15L)
                }
            }
        } finally {
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
        }
    }.flowOn(Dispatchers.IO)

    private fun scheduleIdleFlush() {
        idleFlushJob?.cancel()
        idleFlushJob = engineScope.launch {
            delay(DIRECT_TRANSLATION_IDLE_FLUSH_MS)
            if (shouldBeListening) {
                flushTrackerTail()
            }
        }
    }

    private fun flushTrackerTail() {
        val tail = synchronized(trackerLock) { streamTracker.onIdleFlush() }
        if (!tail.isNullOrBlank()) {
            onDirectTranslationFinal(tail)
        }
    }

    private suspend fun probeSpeechTranslation(targetLanguage: TargetLanguage): ProbeOutcome =
        withContext(Dispatchers.Default) {
            val targetLocale = Locale.forLanguageTag(targetLanguage.localeTag)
            val options = SpeechTranslatorOptions.Builder(HEBREW_LOCALE, targetLocale).build()
            val client = SpeechTranslation.getClient(options)
            try {
                mapFeatureStatus(client.checkStatus())
            } catch (e: GenAiException) {
                PrivacySafeLogger.warn("aicore_st_probe_error", e.errorCode)
                ProbeOutcome(ProbeAvailability.UNAVAILABLE, e.errorCode)
            } catch (_: Throwable) {
                PrivacySafeLogger.warn("aicore_st_probe_throwable")
                ProbeOutcome(ProbeAvailability.UNAVAILABLE)
            } finally {
                runCatching { client.close() }
            }
        }

    private suspend fun probeGenAiSpeechRecognition(): ProbeOutcome =
        withContext(Dispatchers.Default) {
            val options = SpeechRecognizerOptions.Builder().apply {
                locale = HEBREW_LOCALE
                preferredMode = SpeechRecognizerOptions.Mode.MODE_ADVANCED
            }.build()
            val client = SpeechRecognition.getClient(options)
            try {
                mapFeatureStatus(client.checkStatus())
            } catch (e: GenAiException) {
                PrivacySafeLogger.warn("aicore_sr_probe_error", e.errorCode)
                ProbeOutcome(ProbeAvailability.UNAVAILABLE, e.errorCode)
            } catch (_: Throwable) {
                PrivacySafeLogger.warn("aicore_sr_probe_throwable")
                ProbeOutcome(ProbeAvailability.UNAVAILABLE)
            } finally {
                runCatching { client.close() }
            }
        }

    private suspend fun probePlatformAsr(): OfflineHebrewAsrStatus {
        platformFallback.checkHebrewPackSupport()
        return withTimeoutOrNull(2500L) {
            platformFallback.asrStatus.first { it.detail != "Checking on-device Hebrew audio (AICore)..." }
        } ?: platformFallback.asrStatus.value
    }

    companion object {
        val HEBREW_LOCALE: Locale = Locale.forLanguageTag("he-IL")
        private const val DIRECT_TRANSLATION_IDLE_FLUSH_MS = 750L

        fun mapFeatureStatus(status: Int): ProbeOutcome = when (status) {
            FeatureStatus.AVAILABLE -> ProbeOutcome(ProbeAvailability.AVAILABLE)
            FeatureStatus.DOWNLOADABLE -> ProbeOutcome(ProbeAvailability.DOWNLOADABLE)
            FeatureStatus.DOWNLOADING -> ProbeOutcome(ProbeAvailability.DOWNLOADING)
            else -> ProbeOutcome(ProbeAvailability.UNAVAILABLE)
        }

        fun computePcmRmsNormalized(pcmBytes: ByteArray, length: Int): Float {
            if (length < 2) return 0f
            var sumSq = 0.0
            var samples = 0
            var i = 0
            while (i + 1 < length) {
                val lo = pcmBytes[i].toInt() and 0xFF
                val hi = pcmBytes[i + 1].toInt()
                val sample = (hi shl 8) or lo
                val norm = sample / 32768.0
                sumSq += norm * norm
                samples++
                i += 2
            }
            if (samples == 0) return 0f
            val rms = sqrt(sumSq / samples)
            return (rms * 4.5).toFloat().coerceIn(0f, 1f)
        }

        /**
         * Pure selection function picking the best available on-device Hebrew audio path
         * without requiring any external model bundle download.
         */
        fun selectBestStatus(
            targetLanguage: TargetLanguage,
            speechTranslation: ProbeOutcome,
            genAiAsr: ProbeOutcome,
            platformInstalled: Boolean,
            platformDownloadable: Boolean,
            platformSupported: Boolean,
        ): OfflineHebrewAsrStatus {
            val diag = "AICore SpeechTrans (he→${targetLanguage.shortCode}): ${speechTranslation.shortLabel()} · " +
                "GenAI ASR (he-IL): ${genAiAsr.shortLabel()} · " +
                "OS ASR: ${if (platformInstalled) "ready" else if (platformDownloadable) "downloadable" else "no he-IL pack"}"

            return when {
                speechTranslation.availability == ProbeAvailability.AVAILABLE -> OfflineHebrewAsrStatus(
                    onDeviceSupported = true,
                    hebrewInstalled = true,
                    hebrewDownloadable = false,
                    detail = "AICore Speech Translation ready (HE → ${targetLanguage.shortCode}, direct audio-in, no ASR)",
                    backend = HebrewAudioBackend.AICORE_SPEECH_TRANSLATION,
                    directTranslationSupported = true,
                    diagnosticSummary = diag,
                )

                genAiAsr.availability == ProbeAvailability.AVAILABLE -> OfflineHebrewAsrStatus(
                    onDeviceSupported = true,
                    hebrewInstalled = true,
                    hebrewDownloadable = false,
                    detail = "AICore GenAI Speech Recognition ready (he-IL via Gemini Nano)",
                    backend = HebrewAudioBackend.AICORE_GENAI_ASR,
                    directTranslationSupported = false,
                    diagnosticSummary = diag,
                )

                platformInstalled -> OfflineHebrewAsrStatus(
                    onDeviceSupported = true,
                    hebrewInstalled = true,
                    hebrewDownloadable = false,
                    detail = "Android On-Device Hebrew (he-IL) speech pack ready",
                    backend = HebrewAudioBackend.PLATFORM_ON_DEVICE_ASR,
                    directTranslationSupported = false,
                    diagnosticSummary = diag,
                )

                speechTranslation.availability == ProbeAvailability.DOWNLOADABLE -> OfflineHebrewAsrStatus(
                    onDeviceSupported = true,
                    hebrewInstalled = false,
                    hebrewDownloadable = true,
                    detail = "AICore Speech Translation (HE → ${targetLanguage.shortCode}) downloadable — tap Download",
                    backend = HebrewAudioBackend.AICORE_SPEECH_TRANSLATION,
                    directTranslationSupported = true,
                    diagnosticSummary = diag,
                )

                speechTranslation.availability == ProbeAvailability.DOWNLOADING -> OfflineHebrewAsrStatus(
                    onDeviceSupported = true,
                    hebrewInstalled = false,
                    hebrewDownloadable = false,
                    downloading = true,
                    detail = "AICore is downloading Speech Translation...",
                    backend = HebrewAudioBackend.AICORE_SPEECH_TRANSLATION,
                    directTranslationSupported = true,
                    diagnosticSummary = diag,
                )

                genAiAsr.availability == ProbeAvailability.DOWNLOADABLE -> OfflineHebrewAsrStatus(
                    onDeviceSupported = true,
                    hebrewInstalled = false,
                    hebrewDownloadable = true,
                    detail = "AICore GenAI Speech Recognition (he-IL) downloadable — tap Download",
                    backend = HebrewAudioBackend.AICORE_GENAI_ASR,
                    directTranslationSupported = false,
                    diagnosticSummary = diag,
                )

                genAiAsr.availability == ProbeAvailability.DOWNLOADING -> OfflineHebrewAsrStatus(
                    onDeviceSupported = true,
                    hebrewInstalled = false,
                    hebrewDownloadable = false,
                    downloading = true,
                    detail = "AICore is downloading GenAI Speech Recognition...",
                    backend = HebrewAudioBackend.AICORE_GENAI_ASR,
                    directTranslationSupported = false,
                    diagnosticSummary = diag,
                )

                platformDownloadable -> OfflineHebrewAsrStatus(
                    onDeviceSupported = true,
                    hebrewInstalled = false,
                    hebrewDownloadable = true,
                    detail = "Hebrew (he-IL) OS offline pack downloadable — tap Download",
                    backend = HebrewAudioBackend.PLATFORM_ON_DEVICE_ASR,
                    directTranslationSupported = false,
                    diagnosticSummary = diag,
                )

                else -> OfflineHebrewAsrStatus(
                    onDeviceSupported = platformSupported,
                    hebrewInstalled = false,
                    hebrewDownloadable = false,
                    detail = "No AICore/OS Hebrew audio model found ($diag)",
                    backend = HebrewAudioBackend.UNAVAILABLE,
                    directTranslationSupported = false,
                    diagnosticSummary = diag,
                )
            }
        }
    }
}
