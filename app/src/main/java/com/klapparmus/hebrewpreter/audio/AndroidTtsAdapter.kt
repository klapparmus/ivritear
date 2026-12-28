package com.klapparmus.hebrewpreter.audio

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.klapparmus.hebrewpreter.ai.PrivacySafeLogger
import com.klapparmus.hebrewpreter.core.TargetLanguage
import com.klapparmus.hebrewpreter.core.TtsEnginePort
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

data class OfflineVoiceStatus(
    val initialized: Boolean = false,
    val russianOfflineReady: Boolean = false,
    val englishOfflineReady: Boolean = false,
    val russianVoiceName: String = "Missing offline Russian voice",
    val englishVoiceName: String = "Missing offline English voice",
)

/**
 * Offline Android TextToSpeech adapter pinned to AudioAttributes.USAGE_MEDIA + CONTENT_TYPE_SPEECH
 * (A2DP / LE Audio) so Bluetooth earbud playback stays high quality and never forces HFP SCO mode.
 */
class AndroidTtsAdapter(
    context: Context,
    private val onStart: (String) -> Unit,
    private val onDone: (String) -> Unit,
    private val onError: (String) -> Unit,
) : TtsEnginePort {

    private val _voiceStatus = MutableStateFlow(OfflineVoiceStatus())
    val voiceStatus: StateFlow<OfflineVoiceStatus> = _voiceStatus.asStateFlow()

    private var russianVoice: Voice? = null
    private var englishVoice: Voice? = null
    private var ready = false

    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status ->
        if (status == TextToSpeech.SUCCESS) {
            ready = true
            configureAudioAttributes()
            refreshOfflineVoices()
        } else {
            ready = false
            PrivacySafeLogger.warn("tts_init_failed", status)
            _voiceStatus.value = OfflineVoiceStatus(initialized = true)
        }
    }

    init {
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                if (utteranceId != null) onStart(utteranceId)
            }

            override fun onDone(utteranceId: String?) {
                if (utteranceId != null) onDone(utteranceId)
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                if (utteranceId != null) onError(utteranceId)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                PrivacySafeLogger.warn("tts_utterance_error", errorCode)
                if (utteranceId != null) onError(utteranceId)
            }
        })
    }

    private fun configureAudioAttributes() {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        tts.setAudioAttributes(attrs)
    }

    fun refreshOfflineVoices(): OfflineVoiceStatus {
        if (!ready) return _voiceStatus.value
        val voices = try {
            tts.voices.orEmpty()
        } catch (_: Throwable) {
            emptySet()
        }

        russianVoice = selectBestOfflineVoice(voices, "ru")
        englishVoice = selectBestOfflineVoice(voices, "en")

        val status = OfflineVoiceStatus(
            initialized = true,
            russianOfflineReady = russianVoice != null,
            englishOfflineReady = englishVoice != null,
            russianVoiceName = russianVoice?.name ?: "Install offline Russian voice in Android TTS Settings",
            englishVoiceName = englishVoice?.name ?: "Install offline English voice in Android TTS Settings",
        )
        _voiceStatus.value = status
        PrivacySafeLogger.event(
            "tts_voices_checked",
            "ruReady" to status.russianOfflineReady,
            "enReady" to status.englishOfflineReady,
        )
        return status
    }

    override fun speak(
        utteranceId: String,
        text: String,
        language: TargetLanguage,
        rate: Float,
    ): Boolean {
        if (!ready) return false
        val targetVoice = when (language) {
            TargetLanguage.RUSSIAN -> russianVoice
            TargetLanguage.ENGLISH -> englishVoice
        }
        // Strictly enforce offline local voice (never synthesize over network)
        if (targetVoice == null || targetVoice.isNetworkConnectionRequired) {
            PrivacySafeLogger.warn("tts_missing_offline_voice")
            return false
        }

        tts.voice = targetVoice
        tts.language = Locale.forLanguageTag(language.localeTag)
        tts.setSpeechRate(rate)

        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)
        }
        val result = tts.speak(text, TextToSpeech.QUEUE_ADD, params, utteranceId)
        return result == TextToSpeech.SUCCESS
    }

    override fun stop() {
        if (!ready) return
        try {
            tts.stop()
        } catch (_: Throwable) {
        }
    }

    fun shutdown() {
        ready = false
        try {
            tts.stop()
            tts.shutdown()
        } catch (_: Throwable) {
        }
    }

    private fun selectBestOfflineVoice(voices: Set<Voice>, languageCode: String): Voice? {
        return voices
            .filter { v ->
                !v.isNetworkConnectionRequired &&
                    v.locale.language.equals(languageCode, ignoreCase = true) &&
                    (v.features == null || !v.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED))
            }
            .sortedWith(
                compareByDescending<Voice> { it.quality }
                    .thenBy { it.latency },
            )
            .firstOrNull()
    }
}
