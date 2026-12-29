package ir.ahramit.app

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** 16 kHz, mono, PCM16 capture. Audio callbacks run on a dedicated audio thread. */
internal class AhramitMicrophone {
    companion object {
        private const val SAMPLE_RATE = 16_000
        private const val CHUNK_BYTES = 3_200 // 100 ms of mono PCM16
    }

    @Volatile private var running = false
    @Volatile private var recorder: AudioRecord? = null
    private var captureThread: Thread? = null

    @SuppressLint("MissingPermission")
    fun start(onChunk: (ByteArray, Int, Float) -> Unit) {
        if (running) return
        val minimum = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        require(minimum > 0) { "میکروفون از قالب صوتی لازم پشتیبانی نمی‌کند" }

        val audio = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            max(minimum, CHUNK_BYTES * 4)
        )
        check(audio.state == AudioRecord.STATE_INITIALIZED) {
            audio.release()
            "راه‌اندازی میکروفون ناموفق بود"
        }

        recorder = audio
        running = true
        audio.startRecording()
        captureThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val buffer = ByteArray(CHUNK_BYTES)
            while (running) {
                val count = audio.read(buffer, 0, buffer.size)
                if (count > 0 && running) {
                    onChunk(buffer, count, measureLevel(buffer, count))
                } else if (count < 0) {
                    running = false
                }
            }
        }, "ahramit-microphone").apply { start() }
    }

    fun stop() {
        running = false
        val audio = recorder
        try {
            audio?.stop() // unblocks a pending AudioRecord.read before joining
        } catch (_: IllegalStateException) {
        }
        try {
            captureThread?.join(1_500L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        captureThread = null
        recorder = null
        audio?.release()
    }

    private fun measureLevel(bytes: ByteArray, length: Int): Float {
        val samples = length / 2
        if (samples == 0) return 0f
        var sumSquares = 0.0
        var index = 0
        while (index + 1 < length) {
            val sample = ((bytes[index + 1].toInt() shl 8) or (bytes[index].toInt() and 0xff)).toShort()
            val normalized = sample / 32768.0
            sumSquares += normalized * normalized
            index += 2
        }
        val rms = sqrt(sumSquares / samples)
        val db = 20.0 * kotlin.math.log10(rms + 1e-7)
        return min(1.0, max(0.0, (db + 50.0) / 40.0)).toFloat()
    }
}
