package com.klapparmus.hebrewpreter.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.klapparmus.hebrewpreter.ai.PrivacySafeLogger
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Optional local 16 kHz mono WAV recorder writing directly to app-private session storage
 * so the user can replay and download recorded room conversations.
 *
 * Gracefully degrades to transcript-only recording if Android denies concurrent microphone
 * sharing alongside SpeechRecognizer (never crashes or blocks live translation).
 */
class SessionAudioRecorder {
    private val recording = AtomicBoolean(false)
    private var workerThread: Thread? = null
    private var activeFile: File? = null
    private var externalRaf: RandomAccessFile? = null
    private var externalPcmBytes: Long = 0L
    private val externalLock = Any()

    @SuppressLint("MissingPermission")
    fun start(outputWavFile: File): Boolean {
        stop()
        val sampleRate = 16_000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) return false

        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2,
            )
        } catch (_: Throwable) {
            return false
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return false
        }

        return try {
            outputWavFile.parentFile?.mkdirs()
            recorder.startRecording()
            recording.set(true)
            activeFile = outputWavFile
            workerThread = Thread({
                writeWavLoop(recorder, outputWavFile, sampleRate, minBuf)
            }, "HebrewpreterWavRec").apply { start() }
            PrivacySafeLogger.event("session_audio_recording_started")
            true
        } catch (_: Throwable) {
            PrivacySafeLogger.warn("session_audio_recording_unavailable")
            try {
                recorder.release()
            } catch (_: Throwable) {
            }
            false
        }
    }

    /**
     * Opens a local 16 kHz mono WAV file to receive PCM chunks tapped from an existing
     * AudioRecord capture loop (avoids Android concurrent-mic contention).
     */
    fun startExternalPcm(outputWavFile: File): Boolean {
        stop()
        return synchronized(externalLock) {
            try {
                outputWavFile.parentFile?.mkdirs()
                val raf = RandomAccessFile(outputWavFile, "rw")
                raf.setLength(0L)
                raf.write(ByteArray(44))
                externalRaf = raf
                externalPcmBytes = 0L
                activeFile = outputWavFile
                recording.set(true)
                PrivacySafeLogger.event("session_audio_recording_started", "mode" to "external_pcm")
                true
            } catch (_: Throwable) {
                PrivacySafeLogger.warn("session_audio_recording_unavailable")
                false
            }
        }
    }

    fun writeExternalPcm(pcmBytes: ByteArray, length: Int) {
        if (!recording.get() || length <= 0) return
        synchronized(externalLock) {
            val raf = externalRaf ?: return
            try {
                raf.write(pcmBytes, 0, length)
                externalPcmBytes += length
            } catch (_: Throwable) {
                PrivacySafeLogger.warn("session_wav_write_error")
            }
        }
    }

    fun stop(): File? {
        recording.set(false)
        try {
            workerThread?.join(600L)
        } catch (_: InterruptedException) {
        }
        workerThread = null
        synchronized(externalLock) {
            externalRaf?.let { raf ->
                try {
                    writeWavHeader(raf, externalPcmBytes, sampleRate = 16_000, channels = 1, bitsPerSample = 16)
                } catch (_: Throwable) {
                    PrivacySafeLogger.warn("session_wav_write_error")
                }
                try {
                    raf.close()
                } catch (_: Throwable) {
                }
            }
            externalRaf = null
            externalPcmBytes = 0L
        }
        val finished = activeFile
        activeFile = null
        return finished?.takeIf { it.exists() && it.length() > 44L }
    }

    private fun writeWavLoop(
        recorder: AudioRecord,
        outFile: File,
        sampleRate: Int,
        bufSize: Int,
    ) {
        var totalPcmBytes = 0L
        val buffer = ByteArray(bufSize)
        var raf: RandomAccessFile? = null
        try {
            raf = RandomAccessFile(outFile, "rw")
            raf.setLength(0L)
            raf.write(ByteArray(44)) // Placeholder WAV header

            while (recording.get()) {
                val read = recorder.read(buffer, 0, buffer.size)
                if (read > 0) {
                    raf.write(buffer, 0, read)
                    totalPcmBytes += read
                }
            }
            writeWavHeader(raf, totalPcmBytes, sampleRate, channels = 1, bitsPerSample = 16)
        } catch (_: Throwable) {
            PrivacySafeLogger.warn("session_wav_write_error")
        } finally {
            try {
                raf?.close()
            } catch (_: Throwable) {
            }
            try {
                recorder.stop()
            } catch (_: Throwable) {
            }
            try {
                recorder.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun writeWavHeader(
        raf: RandomAccessFile,
        pcmDataSize: Long,
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
    ) {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = (channels * bitsPerSample / 8).toShort()
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt((36L + pcmDataSize).toInt())
            put("WAVE".toByteArray())
            put("fmt ".toByteArray())
            putInt(16)
            putShort(1) // PCM
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign)
            putShort(bitsPerSample.toShort())
            put("data".toByteArray())
            putInt(pcmDataSize.toInt())
        }.array()
        raf.seek(0L)
        raf.write(header)
    }
}
