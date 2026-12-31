package com.klapparmus.hebrewpreter

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.klapparmus.hebrewpreter.ai.AiCoreGemma4Translator
import com.klapparmus.hebrewpreter.audio.AiCoreSpeechEngine
import com.klapparmus.hebrewpreter.audio.AndroidTtsAdapter
import com.klapparmus.hebrewpreter.audio.BluetoothRouteGuard
import com.klapparmus.hebrewpreter.benchmark.BenchmarkRunner
import com.klapparmus.hebrewpreter.core.AlwaysOnMode
import com.klapparmus.hebrewpreter.data.LocalConversationStore
import com.klapparmus.hebrewpreter.service.InterpreterForegroundService
import com.klapparmus.hebrewpreter.service.InterpreterRuntimeBridge
import com.klapparmus.hebrewpreter.ui.HebrewpreterApp
import com.klapparmus.hebrewpreter.ui.HebrewpreterTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private var hasMicPermission by mutableStateOf(false)

    private lateinit var store: LocalConversationStore
    private lateinit var readinessTranslator: AiCoreGemma4Translator
    private lateinit var readinessRouteGuard: BluetoothRouteGuard
    private lateinit var readinessSpeechEngine: AiCoreSpeechEngine
    private lateinit var readinessTts: AndroidTtsAdapter

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        updatePermissionsState()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        store = LocalConversationStore(applicationContext)
        readinessTranslator = AiCoreGemma4Translator()
        readinessRouteGuard = BluetoothRouteGuard(applicationContext) { route ->
            InterpreterRuntimeBridge.mutableState.value =
                InterpreterRuntimeBridge.mutableState.value.copy(audioRoute = route)
        }
        readinessSpeechEngine = AiCoreSpeechEngine(
            context = applicationContext,
            onPartialHebrew = {},
            onFinalHebrew = {},
        )
        readinessTts = AndroidTtsAdapter(
            context = applicationContext,
            onStart = {},
            onDone = {},
            onError = {},
        )

        readinessRouteGuard.startMonitoring()
        updatePermissionsState()
        observeReadinessFlows()
        refreshReadiness()

        setContent {
            val uiState by InterpreterRuntimeBridge.state.collectAsState()
            val archive by store.snapshot.collectAsState()

            HebrewpreterTheme {
                HebrewpreterApp(
                    uiState = uiState,
                    archive = archive,
                    hasMicPermission = hasMicPermission,
                    store = store,
                    onRequestMicPermission = { requestRequiredPermissions() },
                    onDownloadAiCore = { startAiCoreDownload() },
                    onInstallHebrewAsr = {
                        readinessSpeechEngine.triggerDownload(
                            InterpreterRuntimeBridge.state.value.targetLanguage,
                        )
                    },
                    onRefreshReadiness = { refreshReadiness() },
                    onToggleAlwaysOn = { toggleAlwaysOn() },
                    onSelectLanguage = { lang ->
                        InterpreterRuntimeBridge.setTargetLanguage(lang)
                        readinessSpeechEngine.probeReadiness(lang)
                    },
                    onRunBenchmark = { onProgress ->
                        withContext(Dispatchers.Default) {
                            BenchmarkRunner.runAgainstTranslator(
                                translator = readinessTranslator,
                                targetLanguage = InterpreterRuntimeBridge.state.value.targetLanguage,
                                onProgress = onProgress,
                            )
                        }
                    },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updatePermissionsState()
        store.reload()
        refreshReadiness()
    }

    override fun onDestroy() {
        readinessSpeechEngine.close()
        readinessRouteGuard.stopMonitoring()
        readinessTts.shutdown()
        readinessTranslator.close()
        super.onDestroy()
    }

    private fun observeReadinessFlows() {
        lifecycleScope.launch {
            readinessSpeechEngine.status.collect { asr ->
                InterpreterRuntimeBridge.mutableState.value =
                    InterpreterRuntimeBridge.mutableState.value.copy(asrStatus = asr)
            }
        }
        lifecycleScope.launch {
            readinessTts.voiceStatus.collect { vs ->
                InterpreterRuntimeBridge.mutableState.value =
                    InterpreterRuntimeBridge.mutableState.value.copy(voiceStatus = vs)
            }
        }
    }

    private fun refreshReadiness() {
        val route = readinessRouteGuard.refresh("activity_refresh")
        InterpreterRuntimeBridge.mutableState.value =
            InterpreterRuntimeBridge.mutableState.value.copy(audioRoute = route)
        readinessSpeechEngine.probeReadiness(InterpreterRuntimeBridge.state.value.targetLanguage)
        readinessTts.refreshOfflineVoices()
        lifecycleScope.launch {
            val aiStatus = readinessTranslator.checkAvailability()
            InterpreterRuntimeBridge.mutableState.value =
                InterpreterRuntimeBridge.mutableState.value.copy(aiCoreStatus = aiStatus)
        }
    }

    private fun startAiCoreDownload() {
        lifecycleScope.launch {
            readinessTranslator.downloadModel().collect { snap ->
                InterpreterRuntimeBridge.mutableState.value =
                    InterpreterRuntimeBridge.mutableState.value.copy(aiCoreStatus = snap)
            }
        }
    }

    private fun toggleAlwaysOn() {
        val current = InterpreterRuntimeBridge.state.value
        if (current.mode == AlwaysOnMode.OFF) {
            InterpreterForegroundService.startAlwaysOn(applicationContext, current.targetLanguage)
        } else {
            InterpreterForegroundService.stopAlwaysOn(applicationContext)
        }
    }

    private fun updatePermissionsState() {
        hasMicPermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestRequiredPermissions() {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        permissionLauncher.launch(perms.toTypedArray())
    }
}
