package com.klapparmus.hebrewpreter.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.klapparmus.hebrewpreter.core.ConversationExporter
import com.klapparmus.hebrewpreter.core.ConversationSessionMeta
import com.klapparmus.hebrewpreter.core.RecordedTurn
import com.klapparmus.hebrewpreter.core.TargetLanguage
import com.klapparmus.hebrewpreter.core.VocabularyEntry
import com.klapparmus.hebrewpreter.core.VocabularyExtractor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ConversationArchiveSnapshot(
    val sessions: List<ConversationSessionMeta> = emptyList(),
    val turnsBySession: Map<String, List<RecordedTurn>> = emptyMap(),
    val vocabulary: List<VocabularyEntry> = emptyList(),
    val bookmarkedWords: Set<String> = emptySet(),
)

/**
 * 100% on-device local conversation, audio, and vocabulary repository stored strictly
 * inside app-private storage (filesDir/conversations/). Supports Review, Vocabulary building,
 * Bookmarking, Delete/Clear, Save to Android Downloads, and Share Sheet export.
 */
class LocalConversationStore private constructor(
    private val rootDir: File,
    private val context: Context?,
) {
    constructor(context: Context) : this(
        rootDir = File(context.filesDir, "conversations").apply { mkdirs() },
        context = context,
    )

    internal constructor(rootDir: File) : this(
        rootDir = rootDir.apply { mkdirs() },
        context = null,
    )

    private val bookmarksFile: File = File(rootDir, "bookmarks.json")
    private val lock = Any()

    private val _snapshot = MutableStateFlow(ConversationArchiveSnapshot())
    val snapshot: StateFlow<ConversationArchiveSnapshot> = _snapshot.asStateFlow()

    init {
        reload()
    }

    fun startSession(targetLanguage: TargetLanguage): ConversationSessionMeta {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val sessionId = "conv-$stamp"
        val dir = sessionDir(sessionId).apply { mkdirs() }
        val meta = ConversationSessionMeta(
            sessionId = sessionId,
            startedAtEpochMs = System.currentTimeMillis(),
            endedAtEpochMs = null,
            targetLanguage = targetLanguage,
            turnCount = 0,
            audioFileName = null,
        )
        synchronized(lock) {
            writeMeta(File(dir, "meta.json"), meta)
            reloadLocked()
        }
        return meta
    }

    fun audioFileForSession(sessionId: String): File =
        File(sessionDir(sessionId).apply { mkdirs() }, "audio.wav")

    fun attachAudioFile(sessionId: String, audioFile: File?) {
        synchronized(lock) {
            val metaFile = File(sessionDir(sessionId), "meta.json")
            val existing = readMeta(metaFile) ?: return
            val updated = existing.copy(
                audioFileName = audioFile?.takeIf { it.exists() && it.length() > 44L }?.name,
            )
            writeMeta(metaFile, updated)
            reloadLocked()
        }
    }

    fun endSession(sessionId: String) {
        synchronized(lock) {
            val metaFile = File(sessionDir(sessionId), "meta.json")
            val existing = readMeta(metaFile) ?: return
            writeMeta(metaFile, existing.copy(endedAtEpochMs = System.currentTimeMillis()))
            reloadLocked()
        }
    }

    fun appendTurn(turn: RecordedTurn) {
        synchronized(lock) {
            val dir = sessionDir(turn.sessionId).apply { mkdirs() }
            val turnsFile = File(dir, "turns.jsonl")
            val obj = JSONObject().apply {
                put("id", turn.id)
                put("sessionId", turn.sessionId)
                put("seqNo", turn.seqNo)
                put("epochMs", turn.epochMs)
                put("sourceStartMs", turn.sourceStartMs)
                put("sourceEndMs", turn.sourceEndMs)
                put("hebrewText", turn.hebrewText)
                put("translatedText", turn.translatedText)
                put("targetLanguage", turn.targetLanguage.name)
            }
            turnsFile.appendText(obj.toString() + "\n", Charsets.UTF_8)

            val metaFile = File(dir, "meta.json")
            val existing = readMeta(metaFile)
            if (existing != null) {
                writeMeta(metaFile, existing.copy(turnCount = existing.turnCount + 1))
            }
            reloadLocked()
        }
    }

    fun toggleBookmark(normalizedKey: String) {
        synchronized(lock) {
            val current = readBookmarks().toMutableSet()
            if (!current.add(normalizedKey)) {
                current.remove(normalizedKey)
            }
            writeBookmarks(current)
            reloadLocked()
        }
    }

    fun deleteSession(sessionId: String) {
        synchronized(lock) {
            sessionDir(sessionId).deleteRecursively()
            reloadLocked()
        }
    }

    fun clearAll() {
        synchronized(lock) {
            rootDir.listFiles()?.forEach { child ->
                if (child.isDirectory) child.deleteRecursively()
            }
            bookmarksFile.delete()
            reloadLocked()
        }
    }

    fun reload() {
        synchronized(lock) {
            reloadLocked()
        }
    }

    /**
     * Saves text content (CSV / Markdown / JSON) directly to the Pixel 10 Downloads/Hebrewpreter folder.
     */
    fun saveToDownloads(fileName: String, mimeType: String, content: String): Uri? {
        val ctx = context ?: return null
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Hebrewpreter")
        }
        val resolver = ctx.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        resolver.openOutputStream(uri)?.use { stream ->
            stream.write(content.toByteArray(Charsets.UTF_8))
        }
        return uri
    }

    fun copyAudioToDownloads(sessionId: String): Uri? {
        val ctx = context ?: return null
        val wav = audioFileForSession(sessionId)
        if (!wav.exists() || wav.length() <= 44L) return null
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, "Hebrewpreter-$sessionId.wav")
            put(MediaStore.Downloads.MIME_TYPE, "audio/wav")
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Hebrewpreter")
        }
        val resolver = ctx.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        resolver.openOutputStream(uri)?.use { out ->
            wav.inputStream().use { input -> input.copyTo(out) }
        }
        return uri
    }

    fun createShareUri(fileName: String, content: String): Uri {
        val ctx = requireNotNull(context) { "Android Context required for FileProvider share URI" }
        val exportsDir = File(ctx.cacheDir, "exports").apply { mkdirs() }
        val file = File(exportsDir, fileName)
        file.writeText(content, Charsets.UTF_8)
        return FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
    }

    fun exportAllVocabularyCsv(): String =
        ConversationExporter.exportVocabularyCsv(_snapshot.value.vocabulary)

    fun exportSessionMarkdown(sessionId: String): String? {
        val meta = _snapshot.value.sessions.firstOrNull { it.sessionId == sessionId } ?: return null
        val turns = _snapshot.value.turnsBySession[sessionId].orEmpty()
        return ConversationExporter.exportSessionMarkdown(meta, turns)
    }

    fun exportSessionJson(sessionId: String): String? {
        val meta = _snapshot.value.sessions.firstOrNull { it.sessionId == sessionId } ?: return null
        val turns = _snapshot.value.turnsBySession[sessionId].orEmpty()
        return ConversationExporter.exportSessionJson(meta, turns)
    }

    private fun sessionDir(sessionId: String): File = File(rootDir, sessionId)

    private fun reloadLocked() {
        val sessions = mutableListOf<ConversationSessionMeta>()
        val turnsBySession = LinkedHashMap<String, List<RecordedTurn>>()
        val allTurns = mutableListOf<RecordedTurn>()

        val dirs = rootDir.listFiles()?.filter { it.isDirectory }.orEmpty()
        for (dir in dirs) {
            val meta = readMeta(File(dir, "meta.json")) ?: continue
            val turns = readTurns(File(dir, "turns.jsonl"))
            val reconciled = meta.copy(turnCount = turns.size)
            sessions.add(reconciled)
            turnsBySession[reconciled.sessionId] = turns
            allTurns.addAll(turns)
        }

        sessions.sortByDescending { it.startedAtEpochMs }
        val bookmarks = readBookmarks()
        val vocabulary = VocabularyExtractor.extractFromTurns(allTurns, bookmarks)

        _snapshot.value = ConversationArchiveSnapshot(
            sessions = sessions,
            turnsBySession = turnsBySession,
            vocabulary = vocabulary,
            bookmarkedWords = bookmarks,
        )
    }

    private fun writeMeta(file: File, meta: ConversationSessionMeta) {
        val obj = JSONObject().apply {
            put("sessionId", meta.sessionId)
            put("startedAtEpochMs", meta.startedAtEpochMs)
            if (meta.endedAtEpochMs != null) put("endedAtEpochMs", meta.endedAtEpochMs)
            put("targetLanguage", meta.targetLanguage.name)
            put("turnCount", meta.turnCount)
            if (meta.audioFileName != null) put("audioFileName", meta.audioFileName)
        }
        file.writeText(obj.toString(), Charsets.UTF_8)
    }

    private fun readMeta(file: File): ConversationSessionMeta? {
        if (!file.exists()) return null
        return try {
            val obj = JSONObject(file.readText(Charsets.UTF_8))
            ConversationSessionMeta(
                sessionId = obj.getString("sessionId"),
                startedAtEpochMs = obj.getLong("startedAtEpochMs"),
                endedAtEpochMs = if (obj.has("endedAtEpochMs")) obj.getLong("endedAtEpochMs") else null,
                targetLanguage = TargetLanguage.valueOf(obj.optString("targetLanguage", TargetLanguage.RUSSIAN.name)),
                turnCount = obj.optInt("turnCount", 0),
                audioFileName = obj.optString("audioFileName", "").takeIf { it.isNotBlank() },
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun readTurns(file: File): List<RecordedTurn> {
        if (!file.exists()) return emptyList()
        val list = mutableListOf<RecordedTurn>()
        file.forEachLine(Charsets.UTF_8) { line ->
            if (line.isBlank()) return@forEachLine
            try {
                val obj = JSONObject(line)
                list.add(
                    RecordedTurn(
                        id = obj.getString("id"),
                        sessionId = obj.getString("sessionId"),
                        seqNo = obj.getLong("seqNo"),
                        epochMs = obj.getLong("epochMs"),
                        sourceStartMs = obj.optLong("sourceStartMs", 0L),
                        sourceEndMs = obj.optLong("sourceEndMs", 0L),
                        hebrewText = obj.getString("hebrewText"),
                        translatedText = obj.getString("translatedText"),
                        targetLanguage = TargetLanguage.valueOf(obj.optString("targetLanguage", TargetLanguage.RUSSIAN.name)),
                    ),
                )
            } catch (_: Throwable) {
            }
        }
        return list
    }

    private fun readBookmarks(): Set<String> {
        if (!bookmarksFile.exists()) return emptySet()
        return try {
            val arr = JSONArray(bookmarksFile.readText(Charsets.UTF_8))
            buildSet {
                for (i in 0 until arr.length()) add(arr.getString(i))
            }
        } catch (_: Throwable) {
            emptySet()
        }
    }

    private fun writeBookmarks(words: Set<String>) {
        val arr = JSONArray()
        words.forEach { arr.put(it) }
        bookmarksFile.writeText(arr.toString(), Charsets.UTF_8)
    }
}
