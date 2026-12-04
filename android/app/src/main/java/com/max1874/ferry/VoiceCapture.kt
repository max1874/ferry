package com.max1874.ferry

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

internal const val VOICE_LIMIT_MS = 10 * 60_000L

data class VoiceTake(val ticket: Long, val recording: Boolean = false)

/** finish transfers only a finalized file. close releases everything not transferred. */
internal interface VoiceCapture : Closeable {
    fun finish(): SelectedContent
}

/** No pathname survives capture, even on process death. The queue already owns and closes
 * DroppedFile snapshots on acknowledgement, removal and session invalidation (not on retry). */
internal class VoiceFile(cache: File) : Closeable {
    private var storage: RandomAccessFile? = Files.createTempFile(cache.toPath(), "ferry-voice-", ".m4a").let { path ->
        val file = try { RandomAccessFile(path.toFile(), "rw") } catch (e: Exception) {
            Files.deleteIfExists(path); throw e
        }
        try { Files.delete(path); file } catch (e: Exception) { file.close(); throw e }
    }
    val fd get() = checkNotNull(storage).fd

    fun take(): SelectedContent {
        val file = checkNotNull(storage)
        val size = file.length()
        require(size > 0) { "No audio was captured." } // The model checks the server's maximum file size.
        val time = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH-mm-ss"))
        return SelectedContent("", "Voice $time.m4a", "audio/mp4", size,
            droppedFile = DroppedFile(file.channel, file.fd)).also { storage = null }
    }

    override fun close() { storage?.close(); storage = null }
}

// Adapted from llfbandit/record 6.2.1, BSD-3-Clause, Copyright 2022 openapi4j authors.
// https://github.com/llfbandit/record/blob/0cbcc3bcf9f98bcb48d34c937fccfd0d8e1b6f84/record_android/android/src/main/kotlin/com/llfbandit/record/record/recorder/MediaRecorder.kt#L38-L82
// Also L123–135, L204–206, L221–223. Keep the SDK-specific constructor and ordered
// encoder setup; use a single mono AAC-LC preset and a private descriptor, not a path.
internal fun recordVoice(context: Context, onError: () -> Unit): VoiceCapture {
    val file = VoiceFile(context.cacheDir)
    try {
        val recorder = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            @Suppress("DEPRECATION") MediaRecorder()
        } else MediaRecorder(context)
        try {
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            recorder.setAudioEncodingBitRate(64_000)
            recorder.setAudioSamplingRate(44_100)
            recorder.setAudioChannels(1)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            recorder.setOutputFile(file.fd)
            recorder.setOnErrorListener { _, _, _ -> onError() }
            recorder.prepare()
            recorder.start()
        } catch (e: Exception) { recorder.release(); throw e }
        return object : VoiceCapture {
            override fun finish(): SelectedContent {
                recorder.stop() // A too-short take may throw. Never queue its partial container.
                return file.take()
            }
            override fun close() {
                try { recorder.release() } finally { file.close() }
            }
        }
    } catch (e: Exception) { file.close(); throw e }
}
