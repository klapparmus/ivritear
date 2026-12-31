package com.klapparmus.hebrewpreter.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.klapparmus.hebrewpreter.MainActivity
import com.klapparmus.hebrewpreter.R
import com.klapparmus.hebrewpreter.ai.AiCoreGemma4Translator
import com.klapparmus.hebrewpreter.ai.AiCoreState
import com.klapparmus.hebrewpreter.ai.AiCoreStatusSnapshot
import com.klapparmus.hebrewpreter.ai.HebrewTranslator
import com.klapparmus.hebrewpreter.ai.PrivacySafeLogger
import com.klapparmus.hebrewpreter.audio.AiCoreSpeechEngine
import com.klapparmus.hebrewpreter.audio.AndroidTtsAdapter
import com.klapparmus.hebrewpreter.audio.AudioRouteState
import com.klapparmus.hebrewpreter.audio.BluetoothRouteGuard
import com.klapparmus.hebrewpreter.audio.HebrewAudioBackend
import com.klapparmus.hebrewpreter.audio.OfflineHebrewAsrStatus
import com.klapparmus.hebrewpreter.audio.OfflineVoiceStatus
import com.klapparmus.hebrewpreter.audio.SessionAudioRecorder
import com.klapparmus.hebrewpreter.core.AlwaysOnMode
import com.klapparmus.hebrewpreter.core.AlwaysOnSessionStateMachine
import com.klapparmus.hebrewpreter.core.LiveClauseChunker
import com.klapparmus.hebrewpreter.core.MonotonicClock
import com.klapparmus.hebrewpreter.core.PhraseChunk
import com.klapparmus.hebrewpreter.core.PlaybackTelemetry
import com.klapparmus.hebrewpreter.core.RecordedTurn
import com.klapparmus.hebrewpreter.core.SequenceReorderBuffer
import com.klapparmus.hebrewpreter.core.TargetLanguage
import com.klapparmus.hebrewpreter.core.TranslatedPhrase
import com.klapparmus.hebrewpreter.core.TtsQueueController
import com.klapparmus.hebrewpreter.data.LocalConversationStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID

data class LiveInterpreterUiState(
    val mode: AlwaysOnMode = AlwaysOnMode.OFF,
    val targetLanguage: TargetLanguage = TargetLanguage.RUSSIAN,
    val aiCoreStatus: AiCoreStatusSnapshot = AiCoreStatusSnapshot(AiCoreState.CHECKING, 0L, "Checking Android AICore..."),
    val asrStatus: OfflineHebrewAsrStatus = OfflineHebrewAsrStatus(),
    val voiceStatus: OfflineVoiceStatus = OfflineVoiceStatus(),
    val audioRoute: AudioRouteState = AudioRouteState(),
    val telemetry: PlaybackTelemetry = PlaybackTelemetry(activeSessionId = 0L),
    val latestHebrew: String = "",
    val latestTranslation: String = "",
    val rmsLevel: Float = 0f,
    val activeConversationId: String? = null,
    val recordingAudioActive: Boolean = false,
)

object InterpreterRuntimeBridge {
    internal val mutableState = MutableStateFlow(LiveInterpreterUiState())
    val state: StateFlow<LiveInterpreterUiState> = mutableState.asStateFlow()

    @Volatile
    internal var activeService: InterpreterForegroundService? = null

    fun setTargetLanguage(language: TargetLanguage) {
        mutableState.value = mutableState.value.copy(targetLanguage = language)
        activeService?.updateTargetLanguage(language)
    }
}

/**
 * Always-on FOREGROUND_SERVICE_MICROPHONE running Hebrewpreter continuously until explicitly
 * turned OFF via the UI or the persistent lock-screen notification action.
 */
class InterpreterForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val clock = MonotonicClock { SystemClock.elapsedRealtime() }

    private val stateMachine = AlwaysOnSessionStateMachine()
    private val chunker = LiveClauseChunker()
    private val reorderBuffer = SequenceReorderBuffer()
    private val audioRecorder = SessionAudioRecorder()

    private lateinit var store: LocalConversationStore
    private lateinit var translator: HebrewTranslator
    private lateinit var ttsAdapter: AndroidTtsAdapter
    private lateinit var ttsQueue: TtsQueueController
    private lateinit var routeGuard: BluetoothRouteGuard
    private lateinit var speechEngine: AiCoreSpeechEngine

    private var wakeLock: PowerManager.WakeLock? = null
    private var watchdogJob: Job? = null
    private var activeRecordingSessionId: String? = null
    private var directSeqNo: Long = 0L

    override fun onCreate() {
        super.onCreate()
        InterpreterRuntimeBridge.activeService = this
        createNotificationChannel()

        store = LocalConversationStore(applicationContext)
        translator = AiCoreGemma4Translator()

        ttsAdapter = AndroidTtsAdapter(
            context = applicationContext,
            onStart = { id ->
                ttsQueue.onUtteranceStart(id)
                publishState()
            },
            onDone = { id ->
                ttsQueue.onUtteranceDone(id)
                publishState()
            },
            onError = { id ->
                ttsQueue.onUtteranceError(id)
                publishState()
            },
        )

        ttsQueue = TtsQueueController(
            clock = clock,
            ttsEngine = ttsAdapter,
        )

        routeGuard = BluetoothRouteGuard(applicationContext) { route ->
            handleBluetoothChange(route)
        }
        routeGuard.startMonitoring()

        speechEngine = AiCoreSpeechEngine(
            context = applicationContext,
            onPartialHebrew = { partial -> handlePartialAsr(partial) },
            onFinalHebrew = { finalText -> handleFinalAsr(finalText) },
            onDirectTranslationPartial = { partialTranslation ->
                if (stateMachine.mode == AlwaysOnMode.LISTENING) {
                    InterpreterRuntimeBridge.mutableState.value =
                        InterpreterRuntimeBridge.mutableState.value.copy(
                            latestTranslation = partialTranslation,
                        )
                }
            },
            onDirectTranslationFinal = { finalTranslation ->
                handleDirectTranslation(finalTranslation)
            },
            onRmsNormalized = { normalized ->
                InterpreterRuntimeBridge.mutableState.value =
                    InterpreterRuntimeBridge.mutableState.value.copy(rmsLevel = normalized)
            },
            onRawPcmChunk = { bytes, len ->
                audioRecorder.writeExternalPcm(bytes, len)
            },
        )

        serviceScope.launch {
            ttsAdapter.voiceStatus.collect { vs ->
                InterpreterRuntimeBridge.mutableState.value =
                    InterpreterRuntimeBridge.mutableState.value.copy(voiceStatus = vs)
            }
        }
        serviceScope.launch {
            speechEngine.status.collect { asr ->
                InterpreterRuntimeBridge.mutableState.value =
                    InterpreterRuntimeBridge.mutableState.value.copy(asrStatus = asr)
            }
        }
        serviceScope.launch {
            val status = translator.checkAvailability()
            InterpreterRuntimeBridge.mutableState.value =
                InterpreterRuntimeBridge.mutableState.value.copy(aiCoreStatus = status)
        }
        speechEngine.probeReadiness(InterpreterRuntimeBridge.mutableState.value.targetLanguage)
        publishState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TURN_ON -> {
                val langName = intent.getStringExtra(EXTRA_TARGET_LANG)
                if (langName != null) {
                    runCatching { TargetLanguage.valueOf(langName) }.getOrNull()?.let {
                        InterpreterRuntimeBridge.mutableState.value =
                            InterpreterRuntimeBridge.mutableState.value.copy(targetLanguage = it)
                    }
                }
                startForegroundSafe()
                turnOnAlwaysOn()
            }

            ACTION_TURN_OFF -> {
                turnOffAndStop()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        turnOffInternal()
        speechEngine.close()
        routeGuard.stopMonitoring()
        ttsAdapter.shutdown()
        translator.close()
        serviceScope.cancel()
        if (InterpreterRuntimeBridge.activeService === this) {
            InterpreterRuntimeBridge.activeService = null
        }
        super.onDestroy()
    }

    fun updateTargetLanguage(language: TargetLanguage) {
        speechEngine.updateTargetLanguage(language)
        updateNotification()
        publishState()
    }

    private fun turnOnAlwaysOn() {
        val route = routeGuard.refresh("turn_on")
        val transition = stateMachine.turnOn(bluetoothConnected = route.bluetoothConnected)
        acquireWakeLock()

        val targetLang = InterpreterRuntimeBridge.mutableState.value.targetLanguage
        val sessionMeta = store.startSession(targetLang)
        activeRecordingSessionId = sessionMeta.sessionId

        applyTransition(transition)
        serviceScope.launch {
            if (speechEngine.status.value.backend != HebrewAudioBackend.AICORE_SPEECH_TRANSLATION) {
                translator.warmup()
            }
        }
        startWatchdog()
        updateNotification()
        publishState()
        PrivacySafeLogger.event("always_on_started", "btConnected" to route.bluetoothConnected)
    }

    private fun handleBluetoothChange(route: AudioRouteState) {
        InterpreterRuntimeBridge.mutableState.value =
            InterpreterRuntimeBridge.mutableState.value.copy(audioRoute = route)
        if (stateMachine.mode == AlwaysOnMode.OFF) return

        val transition = stateMachine.onBluetoothChanged(route.bluetoothConnected)
        applyTransition(transition)
        updateNotification()
        publishState()
    }

    private fun applyTransition(transition: com.klapparmus.hebrewpreter.core.AlwaysOnTransition) {
        if (transition.clearBuffers) {
            chunker.resetSession(transition.sessionId, clock.nowMs())
            reorderBuffer.reset(1L)
            directSeqNo = 0L
            ttsQueue.setSession(transition.sessionId, allowOutput = transition.outputAllowed)
            InterpreterRuntimeBridge.mutableState.value =
                InterpreterRuntimeBridge.mutableState.value.copy(
                    latestHebrew = "",
                    latestTranslation = "",
                    rmsLevel = 0f,
                )
        } else {
            ttsQueue.setOutputAllowed(transition.outputAllowed)
        }

        if (transition.shouldCapture) {
            val targetLang = InterpreterRuntimeBridge.mutableState.value.targetLanguage
            val convId = activeRecordingSessionId
            val useDirectPcm = speechEngine.usesDirectAudioRecord()
            if (convId != null) {
                val wavStarted = if (useDirectPcm) {
                    audioRecorder.startExternalPcm(store.audioFileForSession(convId))
                } else {
                    audioRecorder.start(store.audioFileForSession(convId))
                }
                InterpreterRuntimeBridge.mutableState.value =
                    InterpreterRuntimeBridge.mutableState.value.copy(recordingAudioActive = wavStarted)
            }
            speechEngine.startAlwaysOn(targetLang)
        } else {
            speechEngine.stopAlwaysOn()
            val finishedWav = audioRecorder.stop()
            val convId = activeRecordingSessionId
            if (convId != null && finishedWav != null) {
                store.attachAudioFile(convId, finishedWav)
            }
            InterpreterRuntimeBridge.mutableState.value =
                InterpreterRuntimeBridge.mutableState.value.copy(recordingAudioActive = false)
        }
    }

    private fun handleDirectTranslation(translatedText: String) {
        if (stateMachine.mode != AlwaysOnMode.LISTENING) return
        val cleaned = translatedText.trim()
        if (cleaned.isEmpty()) return
        val nowMs = clock.nowMs()
        val lang = InterpreterRuntimeBridge.mutableState.value.targetLanguage
        directSeqNo += 1L
        val chunk = PhraseChunk(
            sessionId = stateMachine.sessionId,
            seqNo = directSeqNo,
            sourceStartMs = nowMs,
            sourceEndMs = nowMs,
            hebrewText = "",
            targetLanguage = lang,
        )
        val phrase = TranslatedPhrase(
            chunk = chunk,
            translatedText = cleaned,
            asrDoneMs = nowMs,
            translationDoneMs = nowMs,
        )
        ttsQueue.enqueue(phrase)
        recordConversationTurn(phrase)
        InterpreterRuntimeBridge.mutableState.value =
            InterpreterRuntimeBridge.mutableState.value.copy(
                latestHebrew = "",
                latestTranslation = cleaned,
                telemetry = ttsQueue.telemetry(),
            )
        publishState()
    }

    private fun handlePartialAsr(partialText: String) {
        if (stateMachine.mode != AlwaysOnMode.LISTENING) return
        val lang = InterpreterRuntimeBridge.mutableState.value.targetLanguage
        val chunk = chunker.onPartialTranscript(partialText, clock.nowMs(), lang)
        if (chunk != null) {
            dispatchChunkForTranslation(chunk)
        }
    }

    private fun handleFinalAsr(finalText: String) {
        if (stateMachine.mode != AlwaysOnMode.LISTENING) return
        val lang = InterpreterRuntimeBridge.mutableState.value.targetLanguage
        val chunk = chunker.onFinalOrPauseFlush(finalText, clock.nowMs(), lang)
        if (chunk != null) {
            dispatchChunkForTranslation(chunk)
        }
    }

    private fun dispatchChunkForTranslation(chunk: PhraseChunk) {
        val sessionAtDispatch = stateMachine.sessionId
        val asrDoneMs = clock.nowMs()
        serviceScope.launch {
            val translatedText = translator.translate(chunk.hebrewText, chunk.targetLanguage)
            if (stateMachine.sessionId != sessionAtDispatch || stateMachine.mode != AlwaysOnMode.LISTENING) {
                return@launch
            }
            val translationDoneMs = clock.nowMs()
            val readyList = synchronized(reorderBuffer) {
                if (translatedText == null) {
                    reorderBuffer.markDropped(chunk.seqNo)
                } else {
                    reorderBuffer.submitTranslated(
                        TranslatedPhrase(
                            chunk = chunk,
                            translatedText = translatedText,
                            asrDoneMs = asrDoneMs,
                            translationDoneMs = translationDoneMs,
                        ),
                    )
                }
            }

            for (ready in readyList) {
                if (stateMachine.sessionId != sessionAtDispatch || stateMachine.mode != AlwaysOnMode.LISTENING) {
                    break
                }
                ttsQueue.enqueue(ready)
                recordConversationTurn(ready)
                InterpreterRuntimeBridge.mutableState.value =
                    InterpreterRuntimeBridge.mutableState.value.copy(
                        latestHebrew = ready.chunk.hebrewText,
                        latestTranslation = ready.translatedText,
                        telemetry = ttsQueue.telemetry(),
                    )
            }
            publishState()
        }
    }

    private fun recordConversationTurn(phrase: TranslatedPhrase) {
        val convId = activeRecordingSessionId ?: return
        val turn = RecordedTurn(
            id = UUID.randomUUID().toString(),
            sessionId = convId,
            seqNo = phrase.chunk.seqNo,
            epochMs = System.currentTimeMillis(),
            sourceStartMs = phrase.chunk.sourceStartMs,
            sourceEndMs = phrase.chunk.sourceEndMs,
            hebrewText = phrase.chunk.hebrewText,
            translatedText = phrase.translatedText,
            targetLanguage = phrase.chunk.targetLanguage,
        )
        store.appendTurn(turn)
    }

    private fun turnOffAndStop() {
        turnOffInternal()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun turnOffInternal() {
        watchdogJob?.cancel()
        watchdogJob = null
        val transition = stateMachine.turnOff()
        applyTransition(transition)

        activeRecordingSessionId?.let { id ->
            store.endSession(id)
        }
        activeRecordingSessionId = null
        releaseWakeLock()
        publishState()
        PrivacySafeLogger.event("always_on_stopped")
    }

    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = serviceScope.launch {
            while (isActive && stateMachine.mode != AlwaysOnMode.OFF) {
                delay(1000L)
                ttsQueue.checkWatchdog()
                publishState()
            }
        }
    }

    private fun publishState() {
        InterpreterRuntimeBridge.mutableState.value =
            InterpreterRuntimeBridge.mutableState.value.copy(
                mode = stateMachine.mode,
                audioRoute = routeGuard.state.value,
                telemetry = ttsQueue.telemetry(),
                activeConversationId = activeRecordingSessionId,
            )
    }

    private fun startForegroundSafe() {
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }
    }

    private fun updateNotification() {
        if (stateMachine.mode == AlwaysOnMode.OFF) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val turnOffIntent = Intent(this, InterpreterForegroundService::class.java).apply {
            action = ACTION_TURN_OFF
        }
        val turnOffPending = PendingIntent.getService(
            this,
            1,
            turnOffIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val lang = InterpreterRuntimeBridge.mutableState.value.targetLanguage
        val statusText = when (stateMachine.mode) {
            AlwaysOnMode.LISTENING -> "Always-On Listening (HE → ${lang.shortCode}) • AICore Gemma 4"
            AlwaysOnMode.EARBUD_STANDBY -> "Earbud disconnected — Speaker blocked, waiting for BT"
            AlwaysOnMode.OFF -> "Off"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(statusText)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openPending)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.notif_turn_off),
                turnOffPending,
            )
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(channel)
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Hebrewpreter::AlwaysOnMic").apply {
            setReferenceCounted(false)
            acquire(6 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {
        }
        wakeLock = null
    }

    companion object {
        const val ACTION_TURN_ON = "com.klapparmus.hebrewpreter.ACTION_TURN_ON"
        const val ACTION_TURN_OFF = "com.klapparmus.hebrewpreter.ACTION_TURN_OFF"
        const val EXTRA_TARGET_LANG = "extra_target_lang"

        private const val CHANNEL_ID = "hebrewpreter_live_channel"
        private const val NOTIFICATION_ID = 4201

        fun startAlwaysOn(context: Context, targetLanguage: TargetLanguage) {
            val intent = Intent(context, InterpreterForegroundService::class.java).apply {
                action = ACTION_TURN_ON
                putExtra(EXTRA_TARGET_LANG, targetLanguage.name)
            }
            context.startForegroundService(intent)
        }

        fun stopAlwaysOn(context: Context) {
            val intent = Intent(context, InterpreterForegroundService::class.java).apply {
                action = ACTION_TURN_OFF
            }
            context.startService(intent)
        }
    }
}
