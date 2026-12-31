package com.klapparmus.hebrewpreter.ui

import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.klapparmus.hebrewpreter.ai.AiCoreState
import com.klapparmus.hebrewpreter.benchmark.BenchmarkRunResult
import com.klapparmus.hebrewpreter.core.AlwaysOnMode
import com.klapparmus.hebrewpreter.core.ConversationSessionMeta
import com.klapparmus.hebrewpreter.core.TargetLanguage
import com.klapparmus.hebrewpreter.data.ConversationArchiveSnapshot
import com.klapparmus.hebrewpreter.data.LocalConversationStore
import com.klapparmus.hebrewpreter.service.LiveInterpreterUiState
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class AppTab(val label: String) {
    LIVE("Live"),
    HISTORY("History"),
    VOCAB("Vocab"),
    BENCH("Bench"),
}

@Composable
fun HebrewpreterApp(
    uiState: LiveInterpreterUiState,
    archive: ConversationArchiveSnapshot,
    hasMicPermission: Boolean,
    store: LocalConversationStore,
    onRequestMicPermission: () -> Unit,
    onDownloadAiCore: () -> Unit,
    onInstallHebrewAsr: () -> Unit,
    onRefreshReadiness: () -> Unit,
    onToggleAlwaysOn: () -> Unit,
    onSelectLanguage: (TargetLanguage) -> Unit,
    onRunBenchmark: suspend ((Int, Int) -> Unit) -> BenchmarkRunResult,
) {
    var selectedTab by remember { mutableStateOf(AppTab.LIVE) }
    val context = LocalContext.current

    Scaffold(
        containerColor = BgDark,
        bottomBar = {
            NavigationBar(containerColor = CardDark) {
                NavigationBarItem(
                    selected = selectedTab == AppTab.LIVE,
                    onClick = { selectedTab = AppTab.LIVE },
                    icon = { Icon(Icons.Default.GraphicEq, contentDescription = "Live") },
                    label = { Text("Live") },
                )
                NavigationBarItem(
                    selected = selectedTab == AppTab.HISTORY,
                    onClick = { selectedTab = AppTab.HISTORY },
                    icon = { Icon(Icons.Default.History, contentDescription = "History") },
                    label = { Text("History (${archive.sessions.size})") },
                )
                NavigationBarItem(
                    selected = selectedTab == AppTab.VOCAB,
                    onClick = { selectedTab = AppTab.VOCAB },
                    icon = { Icon(Icons.AutoMirrored.Filled.MenuBook, contentDescription = "Vocab") },
                    label = { Text("Vocab (${archive.vocabulary.size})") },
                )
                NavigationBarItem(
                    selected = selectedTab == AppTab.BENCH,
                    onClick = { selectedTab = AppTab.BENCH },
                    icon = { Icon(Icons.Default.Speed, contentDescription = "Bench") },
                    label = { Text("Bench") },
                )
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .background(BgDark),
        ) {
            when (selectedTab) {
                AppTab.LIVE -> LiveScreen(
                    uiState = uiState,
                    hasMicPermission = hasMicPermission,
                    onRequestMicPermission = onRequestMicPermission,
                    onDownloadAiCore = onDownloadAiCore,
                    onInstallHebrewAsr = onInstallHebrewAsr,
                    onRefreshReadiness = onRefreshReadiness,
                    onToggleAlwaysOn = onToggleAlwaysOn,
                    onSelectLanguage = onSelectLanguage,
                )

                AppTab.HISTORY -> HistoryScreen(
                    archive = archive,
                    store = store,
                    context = context,
                )

                AppTab.VOCAB -> VocabularyScreen(
                    archive = archive,
                    store = store,
                    context = context,
                )

                AppTab.BENCH -> BenchmarkScreen(
                    targetLanguage = uiState.targetLanguage,
                    aiCoreReady = uiState.aiCoreStatus.state == AiCoreState.AVAILABLE,
                    store = store,
                    context = context,
                    onRunBenchmark = onRunBenchmark,
                )
            }
        }
    }
}

@Composable
private fun LiveScreen(
    uiState: LiveInterpreterUiState,
    hasMicPermission: Boolean,
    onRequestMicPermission: () -> Unit,
    onDownloadAiCore: () -> Unit,
    onInstallHebrewAsr: () -> Unit,
    onRefreshReadiness: () -> Unit,
    onToggleAlwaysOn: () -> Unit,
    onSelectLanguage: (TargetLanguage) -> Unit,
) {
    val context = LocalContext.current
    val voiceReady = when (uiState.targetLanguage) {
        TargetLanguage.RUSSIAN -> uiState.voiceStatus.russianOfflineReady
        TargetLanguage.ENGLISH -> uiState.voiceStatus.englishOfflineReady
    }
    val aiCoreReady = uiState.aiCoreStatus.state == AiCoreState.AVAILABLE
    val directSpeechTranslationReady =
        uiState.asrStatus.directTranslationSupported && uiState.asrStatus.hebrewInstalled
    val asrReady = uiState.asrStatus.onDeviceSupported && uiState.asrStatus.hebrewInstalled
    val pipelineReady = directSpeechTranslationReady || (aiCoreReady && asrReady)
    val btReady = uiState.audioRoute.bluetoothConnected
    val allReady = hasMicPermission && pipelineReady && voiceReady && btReady
    val isOn = uiState.mode != AlwaysOnMode.OFF

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Header + RU | EN Toggle
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column {
                    Text(
                        text = "Hebrewpreter",
                        color = TextPrimary,
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "Always-On • Android AICore Gemma 4",
                        color = TextSecondary,
                        fontSize = 12.sp,
                    )
                }

                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(24.dp))
                        .background(CardDark)
                        .padding(4.dp),
                ) {
                    TargetLanguage.entries.forEach { lang ->
                        val active = uiState.targetLanguage == lang
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = if (active) AccentBlue else Color.Transparent,
                            modifier = Modifier
                                .heightIn(min = 40.dp)
                                .clickable { onSelectLanguage(lang) },
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            ) {
                                Text(
                                    text = lang.shortCode,
                                    color = if (active) Color.White else TextSecondary,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                        }
                    }
                }
            }
        }

        // Live Always-On Status Banner
        item {
            val (bg, border, label) = when (uiState.mode) {
                AlwaysOnMode.LISTENING -> Triple(
                    Color(0xFF0E2A1B),
                    AccentGreen,
                    "Listening Always-On • Screen-Lock Safe • Recording Locally",
                )

                AlwaysOnMode.EARBUD_STANDBY -> Triple(
                    Color(0xFF2D1F0D),
                    AccentAmber,
                    "Earbud Disconnected — Speaker Blocked (Auto-Resumes on Reconnect)",
                )

                AlwaysOnMode.OFF -> Triple(
                    CardDark,
                    CardBorder,
                    if (allReady) "Offline Ready • Tap Turn On to Listen Continuously" else "Complete Offline Setup Below to Unlock Microphone",
                )
            }
            Card(
                colors = CardDefaults.cardColors(containerColor = bg),
                border = BorderStroke(1.dp, border),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(border),
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(label, color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                    if (uiState.mode == AlwaysOnMode.LISTENING) {
                        LinearProgressIndicator(
                            progress = { uiState.rmsLevel.coerceIn(0.05f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp)),
                            color = AccentGreen,
                            trackColor = Color(0xFF1F2D24),
                        )
                    }
                }
            }
        }

        // Active Mic, Earbud, Pace & Skipped Chips
        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusChip(
                    modifier = Modifier.weight(1f),
                    icon = Icons.Default.Mic,
                    label = uiState.audioRoute.inputMicName,
                    ok = hasMicPermission,
                )
                StatusChip(
                    modifier = Modifier.weight(1f),
                    icon = Icons.Default.Headphones,
                    label = uiState.audioRoute.outputDeviceName,
                    ok = btReady,
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val paceColor = if (uiState.telemetry.isBehind) AccentAmber else AccentGreen
                val paceText = if (uiState.telemetry.isBehind) {
                    "Behind • %.2f×".format(Locale.US, uiState.telemetry.currentRate)
                } else {
                    "Pace %.2f× • %dms".format(
                        Locale.US,
                        uiState.telemetry.currentRate,
                        uiState.telemetry.lastEstimatedLagMs,
                    )
                }
                MetricPill(modifier = Modifier.weight(1f), text = paceText, accent = paceColor)
                MetricPill(
                    modifier = Modifier.weight(0.65f),
                    text = "Skipped: ${uiState.telemetry.skippedCount}",
                    accent = if (uiState.telemetry.skippedCount > 0) AccentAmber else TextSecondary,
                )
            }
        }

        // Big Always-On Turn On / Turn Off Button (always accessible while speaking)
        item {
            Button(
                onClick = {
                    if (!hasMicPermission) {
                        onRequestMicPermission()
                    } else {
                        onToggleAlwaysOn()
                    }
                },
                enabled = isOn || allReady || !hasMicPermission,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isOn) AccentRed else AccentBlue,
                    contentColor = Color.White,
                ),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(58.dp),
            ) {
                Icon(
                    imageVector = if (isOn) Icons.Default.PowerSettingsNew else if (hasMicPermission) Icons.Default.Mic else Icons.Default.MicOff,
                    contentDescription = null,
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = when {
                        isOn -> "Turn Off Listening"
                        !hasMicPermission -> "Grant Microphone Permission"
                        else -> "Turn On Always-On Listening"
                    },
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }

        // Live Translation Preview Card (also recorded to History/Vocab)
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = CardDark),
                border = BorderStroke(1.dp, CardBorder),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Live Output (Saved Locally to History & Vocab)",
                        color = TextSecondary,
                        fontSize = 12.sp,
                    )
                    Text(
                        text = uiState.latestTranslation.ifBlank {
                            if (isOn) "Listening for Hebrew speech..." else "Translations appear here and play in your Bluetooth earbud."
                        },
                        color = TextPrimary,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (uiState.latestHebrew.isNotBlank()) {
                        Text(
                            text = uiState.latestHebrew,
                            color = TextSecondary,
                            fontSize = 14.sp,
                        )
                    }
                }
            }
        }

        // Offline Readiness Checklist Card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = CardDark),
                border = BorderStroke(1.dp, CardBorder),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Pixel 10 Offline Setup Gate", color = TextPrimary, fontWeight = FontWeight.Bold)
                        OutlinedButton(onClick = onRefreshReadiness) { Text("Re-check") }
                    }

                    ReadinessRow(
                        title = "Android AICore · Gemma 4",
                        subtitle = if (directSpeechTranslationReady && !aiCoreReady) {
                            "Bypassed — direct AICore Speech Translation active"
                        } else {
                            uiState.aiCoreStatus.detail
                        },
                        ok = aiCoreReady || directSpeechTranslationReady,
                        actionLabel = if (!directSpeechTranslationReady && uiState.aiCoreStatus.state == AiCoreState.DOWNLOADABLE) "Download" else null,
                        onAction = onDownloadAiCore,
                    )
                    HorizontalDivider(color = CardBorder)

                    ReadinessRow(
                        title = "On-Device Hebrew Audio (AICore)",
                        subtitle = uiState.asrStatus.detail,
                        ok = asrReady,
                        actionLabel = if (!asrReady && uiState.asrStatus.hebrewDownloadable && !uiState.asrStatus.downloading) "Download" else null,
                        onAction = onInstallHebrewAsr,
                    )
                    HorizontalDivider(color = CardBorder)

                    ReadinessRow(
                        title = "Offline ${uiState.targetLanguage.displayName} TTS Voice",
                        subtitle = if (uiState.targetLanguage == TargetLanguage.RUSSIAN) {
                            uiState.voiceStatus.russianVoiceName
                        } else {
                            uiState.voiceStatus.englishVoiceName
                        },
                        ok = voiceReady,
                        actionLabel = if (!voiceReady) "TTS Settings" else null,
                        onAction = {
                            runCatching {
                                context.startActivity(Intent("com.android.settings.TTS_SETTINGS"))
                            }.onFailure {
                                context.startActivity(Intent(Settings.ACTION_SETTINGS))
                            }
                        },
                    )
                    HorizontalDivider(color = CardBorder)

                    ReadinessRow(
                        title = "Bluetooth Earbud Output",
                        subtitle = if (btReady) "${uiState.audioRoute.outputDeviceName} active (speaker blocked)" else "Connect a Bluetooth earbud to unlock listening",
                        ok = btReady,
                        actionLabel = if (!btReady) "Bluetooth" else null,
                        onAction = { context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) },
                    )
                }
            }
        }

        // Required Google ML Kit Attribution & On-Device Privacy Notice
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF141B23)),
                border = BorderStroke(1.dp, CardBorder),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "On-Device Privacy & Google ML Kit Disclosure",
                        color = TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Powered by Google ML Kit GenAI & Android AICore (Gemma 4 / Gemini Nano). All speech and recorded conversations stay locally on your phone (never uploaded, never written to logs). Google ML Kit SDKs may collect anonymized API usage metrics per Google ML Kit terms.",
                        color = TextSecondary,
                        fontSize = 11.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun HistoryScreen(
    archive: ConversationArchiveSnapshot,
    store: LocalConversationStore,
    context: Context,
) {
    var expandedSessionId by remember { mutableStateOf<String?>(null) }
    var playingSessionId by remember { mutableStateOf<String?>(null) }
    var mediaPlayer by remember { mutableStateOf<MediaPlayer?>(null) }
    val dateFormat = remember { SimpleDateFormat("MMM dd, HH:mm", Locale.getDefault()) }

    DisposableEffect(Unit) {
        onDispose {
            mediaPlayer?.release()
            mediaPlayer = null
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text("Recorded Conversations", color = TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Text("Saved locally on Pixel 10 for review & download", color = TextSecondary, fontSize = 12.sp)
                }
                if (archive.sessions.isNotEmpty()) {
                    OutlinedButton(onClick = { store.clearAll() }) {
                        Text("Clear All", color = AccentRed)
                    }
                }
            }
        }

        if (archive.sessions.isEmpty()) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = CardDark),
                    border = BorderStroke(1.dp, CardBorder),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "No conversations recorded yet. Turn On listening on the Live tab to automatically save Hebrew phrases, translations, vocabulary, and local audio.",
                        color = TextSecondary,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        }

        items(archive.sessions, key = { it.sessionId }) { session ->
            val turns = archive.turnsBySession[session.sessionId].orEmpty()
            val expanded = expandedSessionId == session.sessionId
            SessionHistoryCard(
                session = session,
                turnCount = turns.size,
                dateText = dateFormat.format(Date(session.startedAtEpochMs)),
                expanded = expanded,
                isPlayingAudio = playingSessionId == session.sessionId,
                onToggleExpand = {
                    expandedSessionId = if (expanded) null else session.sessionId
                },
                onPlayAudio = {
                    val wavFile: File = store.audioFileForSession(session.sessionId)
                    if (!wavFile.exists() || wavFile.length() <= 44L) {
                        Toast.makeText(context, "No local audio file for this session", Toast.LENGTH_SHORT).show()
                    } else if (playingSessionId == session.sessionId) {
                        mediaPlayer?.stop()
                        mediaPlayer?.release()
                        mediaPlayer = null
                        playingSessionId = null
                    } else {
                        mediaPlayer?.release()
                        mediaPlayer = MediaPlayer().apply {
                            setDataSource(wavFile.absolutePath)
                            setOnCompletionListener {
                                playingSessionId = null
                            }
                            prepare()
                            start()
                        }
                        playingSessionId = session.sessionId
                    }
                },
                onDownload = {
                    val md = store.exportSessionMarkdown(session.sessionId)
                    val json = store.exportSessionJson(session.sessionId)
                    if (md != null) {
                        store.saveToDownloads("Hebrewpreter-${session.sessionId}.md", "text/markdown", md)
                    }
                    if (json != null) {
                        store.saveToDownloads("Hebrewpreter-${session.sessionId}.json", "application/json", json)
                    }
                    store.copyAudioToDownloads(session.sessionId)
                    Toast.makeText(context, "Saved to Downloads/Hebrewpreter/", Toast.LENGTH_LONG).show()
                },
                onShare = {
                    val md = store.exportSessionMarkdown(session.sessionId) ?: return@SessionHistoryCard
                    shareFile(context, store, "Hebrewpreter-${session.sessionId}.md", "text/markdown", md)
                },
                onDelete = { store.deleteSession(session.sessionId) },
                turns = turns,
            )
        }
    }
}

@Composable
private fun SessionHistoryCard(
    session: ConversationSessionMeta,
    turnCount: Int,
    dateText: String,
    expanded: Boolean,
    isPlayingAudio: Boolean,
    onToggleExpand: () -> Unit,
    onPlayAudio: () -> Unit,
    onDownload: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
    turns: List<com.klapparmus.hebrewpreter.core.RecordedTurn>,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = CardDark),
        border = BorderStroke(1.dp, CardBorder),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onToggleExpand() },
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "$dateText • HE → ${session.targetLanguage.shortCode}",
                        color = TextPrimary,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "$turnCount phrases" + if (session.audioFileName != null) " • Local WAV recorded" else " • Transcript only",
                        color = TextSecondary,
                        fontSize = 12.sp,
                    )
                }
                Row {
                    if (session.audioFileName != null) {
                        IconButton(onClick = onPlayAudio) {
                            Icon(
                                Icons.Default.PlayArrow,
                                contentDescription = "Play audio",
                                tint = if (isPlayingAudio) AccentGreen else TextPrimary,
                            )
                        }
                    }
                    IconButton(onClick = onDownload) {
                        Icon(Icons.Default.Download, contentDescription = "Download", tint = AccentBlue)
                    }
                    IconButton(onClick = onShare) {
                        Icon(Icons.Default.Share, contentDescription = "Share", tint = TextPrimary)
                    }
                    IconButton(onClick = onDelete) {
                        Icon(Icons.Default.Delete, contentDescription = "Delete", tint = AccentRed)
                    }
                }
            }

            if (expanded) {
                HorizontalDivider(color = CardBorder)
                if (turns.isEmpty()) {
                    Text("No Hebrew phrases captured in this session.", color = TextSecondary, fontSize = 12.sp)
                } else {
                    turns.forEach { t ->
                        Column(modifier = Modifier.padding(vertical = 4.dp)) {
                            Text(t.translatedText, color = TextPrimary, fontWeight = FontWeight.Medium)
                            Text(t.hebrewText, color = TextSecondary, fontSize = 13.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VocabularyScreen(
    archive: ConversationArchiveSnapshot,
    store: LocalConversationStore,
    context: Context,
) {
    var query by remember { mutableStateOf("") }
    val filtered = remember(archive.vocabulary, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) {
            archive.vocabulary
        } else {
            archive.vocabulary.filter {
                it.hebrewWord.contains(q) ||
                    it.sampleHebrewPhrase.contains(q) ||
                    it.sampleTranslation.lowercase().contains(q)
            }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Hebrew Vocabulary", color = TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Text("${archive.vocabulary.size} unique words extracted from conversations", color = TextSecondary, fontSize = 12.sp)
                }
                if (archive.vocabulary.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(
                            onClick = {
                                val csv = store.exportAllVocabularyCsv()
                                store.saveToDownloads("Hebrewpreter-Vocabulary-Anki.csv", "text/csv", csv)
                                Toast.makeText(context, "Saved Anki CSV to Downloads/Hebrewpreter/", Toast.LENGTH_LONG).show()
                            },
                        ) {
                            Text("CSV")
                        }
                        OutlinedButton(
                            onClick = {
                                val csv = store.exportAllVocabularyCsv()
                                shareFile(context, store, "Hebrewpreter-Vocabulary-Anki.csv", "text/csv", csv)
                            },
                        ) {
                            Text("Share")
                        }
                    }
                }
            }
        }

        item {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text("Search Hebrew or translation") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (filtered.isEmpty()) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = CardDark),
                    border = BorderStroke(1.dp, CardBorder),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "No vocabulary words yet. Words from your live Hebrew conversations appear here automatically with context and Anki CSV export.",
                        color = TextSecondary,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        }

        items(filtered, key = { it.normalizedKey }) { entry ->
            Card(
                colors = CardDefaults.cardColors(containerColor = CardDark),
                border = BorderStroke(1.dp, CardBorder),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(entry.hebrewWord, color = TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                            Text("×${entry.occurrences}", color = AccentBlue, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                        Text(entry.sampleTranslation, color = TextPrimary, fontSize = 14.sp)
                        Text(entry.sampleHebrewPhrase, color = TextSecondary, fontSize = 12.sp)
                    }
                    IconButton(onClick = { store.toggleBookmark(entry.normalizedKey) }) {
                        Icon(
                            imageVector = if (entry.bookmarked) Icons.Default.Bookmark else Icons.Default.BookmarkBorder,
                            contentDescription = "Bookmark word",
                            tint = if (entry.bookmarked) AccentAmber else TextSecondary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BenchmarkScreen(
    targetLanguage: TargetLanguage,
    aiCoreReady: Boolean,
    store: LocalConversationStore,
    context: Context,
    onRunBenchmark: suspend ((Int, Int) -> Unit) -> BenchmarkRunResult,
) {
    val scope = rememberCoroutineScope()
    var running by remember { mutableStateOf(false) }
    var progressDone by remember { mutableIntStateOf(0) }
    var progressTotal by remember { mutableIntStateOf(200) }
    var lastResult by remember { mutableStateOf<BenchmarkRunResult?>(null) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text("Pixel 10 Benchmark Runner", color = TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text(
                "Tests 100 Hebrew phrases (incl. 10 number/negation checks) + 50 Russian + 50 English offline through Android AICore Gemma 4.",
                color = TextSecondary,
                fontSize = 13.sp,
            )
        }

        item {
            Button(
                onClick = {
                    running = true
                    progressDone = 0
                    scope.launch {
                        lastResult = onRunBenchmark { done, total ->
                            progressDone = done
                            progressTotal = total
                        }
                        running = false
                    }
                },
                enabled = !running && aiCoreReady,
                colors = ButtonDefaults.buttonColors(containerColor = AccentBlue),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp),
            ) {
                Text(
                    text = when {
                        running -> "Running Benchmark ($progressDone / $progressTotal)..."
                        !aiCoreReady -> "Complete AICore Setup on Live Tab First"
                        else -> "Run 200-Phrase Offline AICore Benchmark (${targetLanguage.shortCode})"
                    },
                    fontWeight = FontWeight.Bold,
                )
            }
        }

        if (running) {
            item {
                LinearProgressIndicator(
                    progress = { if (progressTotal > 0) progressDone.toFloat() / progressTotal.toFloat() else 0f },
                    modifier = Modifier.fillMaxWidth(),
                    color = AccentBlue,
                )
            }
        }

        lastResult?.let { res ->
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = CardDark),
                    border = BorderStroke(1.dp, CardBorder),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("${res.deviceModel} • ${res.androidVersion}", color = TextPrimary, fontWeight = FontWeight.Bold)
                        Text("Median Delay: ${res.summary.medianEndToStartDelayMs} ms (p95: ${res.summary.p95EndToStartDelayMs} ms)", color = TextPrimary)
                        Text("Median AICore Gemma 4 Translate: ${res.summary.medianTranslateMs} ms", color = AccentBlue)
                        Text("Drift (Last 2m − First 2m): ${res.summary.driftMs} ms", color = TextPrimary)
                        Text("Hebrew Coverage: ${res.summary.coveredHebrew}/${res.summary.totalHebrew} • Non-Hebrew Leaks: ${res.summary.falsePlaybacks}/${res.summary.totalNonHebrew}", color = TextPrimary)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    store.saveToDownloads("Hebrewpreter-Pixel10-Benchmark.md", "text/markdown", res.markdownReport)
                                    Toast.makeText(context, "Saved report to Downloads/Hebrewpreter/", Toast.LENGTH_LONG).show()
                                },
                            ) { Text("Save Report") }
                            OutlinedButton(
                                onClick = {
                                    shareFile(context, store, "Hebrewpreter-Pixel10-Benchmark.md", "text/markdown", res.markdownReport)
                                },
                            ) { Text("Share") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusChip(
    modifier: Modifier = Modifier,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    ok: Boolean,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = CardDark),
        border = BorderStroke(1.dp, if (ok) Color(0xFF1F4D34) else Color(0xFF5A3E1B)),
        shape = RoundedCornerShape(12.dp),
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, contentDescription = null, tint = if (ok) AccentGreen else AccentAmber, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(label, color = TextPrimary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun MetricPill(
    modifier: Modifier = Modifier,
    text: String,
    accent: Color,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = CardDark),
        border = BorderStroke(1.dp, CardBorder),
        shape = RoundedCornerShape(10.dp),
        modifier = modifier,
    ) {
        Text(
            text = text,
            color = accent,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun ReadinessRow(
    title: String,
    subtitle: String,
    ok: Boolean,
    actionLabel: String?,
    onAction: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (ok) Icons.Default.CheckCircle else Icons.Default.Warning,
            contentDescription = null,
            tint = if (ok) AccentGreen else AccentAmber,
            modifier = Modifier.size(22.dp),
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Text(subtitle, color = TextSecondary, fontSize = 12.sp)
        }
        if (actionLabel != null) {
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = onAction) {
                Text(actionLabel, fontSize = 12.sp)
            }
        }
    }
}

private fun shareFile(
    context: Context,
    store: LocalConversationStore,
    fileName: String,
    mimeType: String,
    content: String,
) {
    val uri = store.createShareUri(fileName, content)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = mimeType
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, "Share $fileName"))
}
