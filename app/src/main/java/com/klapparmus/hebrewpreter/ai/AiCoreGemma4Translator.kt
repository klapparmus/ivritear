package com.klapparmus.hebrewpreter.ai

import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import com.klapparmus.hebrewpreter.core.TargetLanguage
import com.klapparmus.hebrewpreter.core.TranslationPromptContract
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class AiCoreState {
    CHECKING,
    AVAILABLE,
    DOWNLOADABLE,
    DOWNLOADING,
    UNAVAILABLE,
}

data class AiCoreStatusSnapshot(
    val state: AiCoreState,
    val bytesDownloaded: Long = 0L,
    val detail: String = "",
)

interface HebrewTranslator {
    suspend fun checkAvailability(): AiCoreStatusSnapshot
    fun downloadModel(): Flow<AiCoreStatusSnapshot>
    suspend fun warmup()
    suspend fun translate(hebrewChunk: String, targetLanguage: TargetLanguage): String?
    fun close()
}

/**
 * On-device Gemma 4 / Gemini Nano 4 translator backed by Android AICore via
 * ML Kit GenAI Prompt API (com.google.mlkit:genai-prompt:1.0.0).
 *
 * Uses stateless single-turn requests (temperature=0, topK=1, maxOutputTokens=96) so
 * KV-cache never grows across long sessions and zero conversation state stays in AICore.
 */
class AiCoreGemma4Translator : HebrewTranslator {
    private val model: GenerativeModel = Generation.getClient()
    private val inferenceMutex = Mutex()
    @Volatile
    private var warmedUp = false

    override suspend fun checkAvailability(): AiCoreStatusSnapshot {
        return try {
            when (model.checkStatus()) {
                FeatureStatus.AVAILABLE -> AiCoreStatusSnapshot(
                    state = AiCoreState.AVAILABLE,
                    detail = "Gemma 4 / Gemini Nano ready on Android AICore",
                )

                FeatureStatus.DOWNLOADABLE -> AiCoreStatusSnapshot(
                    state = AiCoreState.DOWNLOADABLE,
                    detail = "Tap Download to provision Gemma 4 via Android AICore",
                )

                FeatureStatus.DOWNLOADING -> AiCoreStatusSnapshot(
                    state = AiCoreState.DOWNLOADING,
                    detail = "Android AICore is downloading the on-device model",
                )

                else -> AiCoreStatusSnapshot(
                    state = AiCoreState.UNAVAILABLE,
                    detail = "Android AICore unavailable (requires Pixel 10 with locked bootloader & updated AICore)",
                )
            }
        } catch (e: GenAiException) {
            PrivacySafeLogger.warn("aicore_check_error", e.errorCode)
            AiCoreStatusSnapshot(
                state = AiCoreState.UNAVAILABLE,
                detail = describeError(e.errorCode),
            )
        } catch (_: Throwable) {
            PrivacySafeLogger.warn("aicore_check_throwable")
            AiCoreStatusSnapshot(
                state = AiCoreState.UNAVAILABLE,
                detail = "Android AICore service is not present on this device",
            )
        }
    }

    override fun downloadModel(): Flow<AiCoreStatusSnapshot> = flow {
        emit(AiCoreStatusSnapshot(AiCoreState.DOWNLOADING, 0L, "Starting Android AICore download"))
        try {
            model.download().collect { status ->
                when (status) {
                    is DownloadStatus.DownloadStarted -> {
                        PrivacySafeLogger.event("aicore_download_started")
                        emit(AiCoreStatusSnapshot(AiCoreState.DOWNLOADING, 0L, "Downloading Gemma 4 via AICore..."))
                    }

                    is DownloadStatus.DownloadProgress -> {
                        val mb = status.totalBytesDownloaded / (1024L * 1024L)
                        emit(
                            AiCoreStatusSnapshot(
                                state = AiCoreState.DOWNLOADING,
                                bytesDownloaded = status.totalBytesDownloaded,
                                detail = "Downloaded $mb MB via AICore...",
                            ),
                        )
                    }

                    DownloadStatus.DownloadCompleted -> {
                        PrivacySafeLogger.event("aicore_download_complete")
                        emit(AiCoreStatusSnapshot(AiCoreState.AVAILABLE, 0L, "Gemma 4 / Gemini Nano ready"))
                    }

                    is DownloadStatus.DownloadFailed -> {
                        PrivacySafeLogger.warn("aicore_download_failed", status.e.errorCode)
                        emit(
                            AiCoreStatusSnapshot(
                                state = AiCoreState.DOWNLOADABLE,
                                detail = describeError(status.e.errorCode),
                            ),
                        )
                    }
                }
            }
        } catch (e: GenAiException) {
            PrivacySafeLogger.warn("aicore_download_exception", e.errorCode)
            emit(AiCoreStatusSnapshot(AiCoreState.UNAVAILABLE, detail = describeError(e.errorCode)))
        }
    }

    override suspend fun warmup() {
        if (warmedUp) return
        try {
            inferenceMutex.withLock {
                if (!warmedUp) {
                    model.warmup()
                    warmedUp = true
                    PrivacySafeLogger.event("aicore_warmup_done")
                }
            }
        } catch (e: GenAiException) {
            PrivacySafeLogger.warn("aicore_warmup_failed", e.errorCode)
        } catch (_: Throwable) {
            PrivacySafeLogger.warn("aicore_warmup_throwable")
        }
    }

    override suspend fun translate(
        hebrewChunk: String,
        targetLanguage: TargetLanguage,
    ): String? {
        val prompt = TranslationPromptContract.buildPrompt(hebrewChunk, targetLanguage)
        val request = generateContentRequest(TextPart(prompt)) {
            temperature = 0.0f
            topK = 1
            candidateCount = 1
            maxOutputTokens = 96
        }

        // Single retry with polite backoff if AICore reports transient busy state
        for (attempt in 0..1) {
            try {
                val raw = inferenceMutex.withLock {
                    val response = model.generateContent(request)
                    response.candidates.firstOrNull()?.text
                }
                return TranslationPromptContract.parseTranslationOutput(raw)
            } catch (e: GenAiException) {
                PrivacySafeLogger.warn("aicore_infer_error", e.errorCode)
                if (attempt == 0) {
                    delay(180L)
                } else {
                    return null
                }
            } catch (_: Throwable) {
                PrivacySafeLogger.warn("aicore_infer_throwable")
                return null
            }
        }
        return null
    }

    override fun close() {
        warmedUp = false
        try {
            model.close()
        } catch (_: Throwable) {
            // Ignore duplicate close
        }
    }

    private fun describeError(errorCode: Int): String = when (errorCode) {
        601 -> "AICore binding failure (601): update Android AICore in Play Store and reopen app."
        606 -> "AICore feature not yet synced (606): connect to Wi-Fi briefly or reboot Pixel 10 (locked bootloader required)."
        else -> "Android AICore error ($errorCode). Check AICore Settings on Pixel 10."
    }
}
