package com.klapparmus.hebrewpreter.audio

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.klapparmus.hebrewpreter.ai.PrivacySafeLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors

enum class HebrewAudioBackend {
    CHECKING,
    AICORE_SPEECH_TRANSLATION,
    AICORE_GENAI_ASR,
    PLATFORM_ON_DEVICE_ASR,
    UNAVAILABLE,
}

data class OfflineHebrewAsrStatus(
    val onDeviceSupported: Boolean = false,
    val hebrewInstalled: Boolean = false,
    val hebrewDownloadable: Boolean = false,
    val detail: String = "Checking on-device Hebrew audio (AICore)...",
    val backend: HebrewAudioBackend = HebrewAudioBackend.CHECKING,
    val directTranslationSupported: Boolean = false,
    val downloading: Boolean = false,
    val diagnosticSummary: String = "",
)

/**
 * Always-on on-device Hebrew (he-IL) speech recognizer running on the Main Looper.
 * Silently auto-restarts across Android speech silence timeouts and result completions
 * so Hebrewpreter stays listening continuously until explicitly turned OFF.
 */
class OnDeviceHebrewRecognizer(
    private val context: Context,
    private val onPartialText: (String) -> Unit,
    private val onFinalText: (String) -> Unit,
    private val onRmsChangedDb: (Float) -> Unit = {},
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val supportExecutor = Executors.newSingleThreadExecutor()

    private val _asrStatus = MutableStateFlow(OfflineHebrewAsrStatus())
    val asrStatus: StateFlow<OfflineHebrewAsrStatus> = _asrStatus.asStateFlow()

    private var recognizer: SpeechRecognizer? = null
    @Volatile
    private var shouldBeListening: Boolean = false
    private var consecutiveHardErrors: Int = 0
    private var lastPartialText: String = ""

    private val restartRunnable = Runnable {
        if (shouldBeListening) {
            startSingleCycle()
        }
    }

    fun checkHebrewPackSupport() {
        val supported = SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        if (!supported) {
            _asrStatus.value = OfflineHebrewAsrStatus(
                onDeviceSupported = false,
                hebrewInstalled = false,
                hebrewDownloadable = false,
                detail = "On-device SpeechRecognizer unavailable on this device",
            )
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            mainHandler.post {
                val probe = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                val intent = buildRecognizerIntent()
                try {
                    probe.checkRecognitionSupport(
                        intent,
                        supportExecutor,
                        object : RecognitionSupportCallback {
                            override fun onSupportResult(recognitionSupport: RecognitionSupport) {
                                val installed = recognitionSupport.installedOnDeviceLanguages
                                    .any { isHebrewLocale(it) }
                                val supportedOff = recognitionSupport.supportedOnDeviceLanguages
                                    .any { isHebrewLocale(it) }
                                _asrStatus.value = OfflineHebrewAsrStatus(
                                    onDeviceSupported = true,
                                    hebrewInstalled = installed,
                                    hebrewDownloadable = !installed && supportedOff,
                                    detail = when {
                                        installed -> "Hebrew (he-IL) offline speech pack installed"
                                        supportedOff -> "Hebrew (he-IL) offline pack downloadable — tap Install Pack"
                                        else -> "Install Hebrew in Android Settings → System → Languages → On-device speech"
                                    },
                                )
                                mainHandler.post { probe.destroy() }
                            }

                            override fun onError(error: Int) {
                                PrivacySafeLogger.warn("asr_support_check_error", error)
                                _asrStatus.value = OfflineHebrewAsrStatus(
                                    onDeviceSupported = true,
                                    hebrewInstalled = true, // Allow proceeding when OS probe returns transient error
                                    hebrewDownloadable = false,
                                    detail = "On-device SpeechRecognizer ready (verify he-IL pack in Android settings)",
                                )
                                mainHandler.post { probe.destroy() }
                            }
                        },
                    )
                } catch (_: Throwable) {
                    probe.destroy()
                    _asrStatus.value = OfflineHebrewAsrStatus(
                        onDeviceSupported = true,
                        hebrewInstalled = true,
                        detail = "On-device SpeechRecognizer available",
                    )
                }
            }
        } else {
            _asrStatus.value = OfflineHebrewAsrStatus(
                onDeviceSupported = true,
                hebrewInstalled = true,
                detail = "On-device SpeechRecognizer available (Android 12)",
            )
        }
    }

    fun triggerHebrewModelDownload() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            mainHandler.post {
                try {
                    val temp = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                    temp.triggerModelDownload(buildRecognizerIntent())
                    PrivacySafeLogger.event("asr_hebrew_download_triggered")
                    mainHandler.postDelayed({
                        temp.destroy()
                        checkHebrewPackSupport()
                    }, 1500L)
                } catch (_: Throwable) {
                    PrivacySafeLogger.warn("asr_hebrew_download_failed")
                }
            }
        }
    }

    fun startAlwaysOn() {
        shouldBeListening = true
        consecutiveHardErrors = 0
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.post { startSingleCycle() }
    }

    fun stopAlwaysOn() {
        shouldBeListening = false
        lastPartialText = ""
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.post {
            try {
                recognizer?.cancel()
                recognizer?.destroy()
            } catch (_: Throwable) {
            }
            recognizer = null
        }
    }

    private fun startSingleCycle() {
        if (!shouldBeListening) return
        lastPartialText = ""
        try {
            if (recognizer == null) {
                recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context).apply {
                    setRecognitionListener(listener)
                }
            }
            recognizer?.startListening(buildRecognizerIntent())
        } catch (_: Throwable) {
            PrivacySafeLogger.warn("asr_start_exception")
            scheduleRestart(delayMs = 500L)
        }
    }

    private fun scheduleRestart(delayMs: Long) {
        if (!shouldBeListening) return
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.postDelayed(restartRunnable, delayMs)
    }

    private fun buildRecognizerIntent(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "he-IL")
        putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, "he-IL")
        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 350L)
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 350L)
    }

    private fun isHebrewLocale(tag: String): Boolean {
        val lower = tag.lowercase()
        return lower == "he" || lower.startsWith("he-") || lower == "iw" || lower.startsWith("iw-")
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            consecutiveHardErrors = 0
        }

        override fun onBeginningOfSpeech() {}

        override fun onRmsChanged(rmsdB: Float) {
            onRmsChangedDb(rmsdB)
        }

        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {}

        override fun onPartialResults(partialResults: Bundle?) {
            if (!shouldBeListening) return
            val text = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                ?.trim()
                .orEmpty()
            if (text.isNotEmpty()) {
                lastPartialText = text
                onPartialText(text)
            }
        }

        override fun onResults(results: Bundle?) {
            if (!shouldBeListening) return
            val text = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                ?.trim()
                .orEmpty()
                .ifEmpty { lastPartialText }
            lastPartialText = ""
            if (text.isNotEmpty()) {
                onFinalText(text)
            }
            // Immediately restart for continuous always-on listening
            scheduleRestart(delayMs = 80L)
        }

        override fun onError(error: Int) {
            if (!shouldBeListening) return
            val tail = lastPartialText
            lastPartialText = ""
            if (tail.isNotEmpty()) {
                onFinalText(tail)
            }

            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    // Normal silence timeout — silently restart immediately
                    consecutiveHardErrors = 0
                    scheduleRestart(delayMs = 80L)
                }

                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                    scheduleRestart(delayMs = 250L)
                }

                else -> {
                    PrivacySafeLogger.warn("asr_hard_error", error)
                    consecutiveHardErrors++
                    // Recreate recognizer instance on hard errors with capped backoff
                    try {
                        recognizer?.destroy()
                    } catch (_: Throwable) {
                    }
                    recognizer = null
                    val backoff = (300L * consecutiveHardErrors).coerceAtMost(2000L)
                    scheduleRestart(delayMs = backoff)
                }
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }
}
