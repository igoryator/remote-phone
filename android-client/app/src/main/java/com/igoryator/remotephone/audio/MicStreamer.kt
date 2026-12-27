package com.igoryator.remotephone.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.SystemClock
import android.util.Log
import com.igoryator.remotephone.protocol.Protocol
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Low-latency uplink microphone capture (Real phone mic -> Redroid virtual mic).
 *
 * Uses VOICE_COMMUNICATION + hardware AEC / NS / AGC when available, plus a smooth
 * software voice AGC + soft-limiter preamp to compensate for Android's low VOICE_COMMUNICATION
 * capture level without clipping or amplifying silence.
 */
class MicStreamer(
    private val onEncodedAudio: (msgType: Byte, ptsUs: Long, data: ByteArray, length: Int) -> Unit,
) {
    companion object {
        private const val TAG = "MicStreamer"
        private const val SAMPLE_RATE = 48_000
        private const val FRAME_BYTES_MONO = 960 * 2 // 20 ms @ 48 kHz mono PCM16
        private const val OPUS_BITRATE_BPS = 48_000

        // Adaptive preamp parameters
        private const val TARGET_RMS = 5200f
        private const val SPEECH_FLOOR_RMS = 110f
        private const val MIN_GAIN = 1.5f
        private const val DEFAULT_GAIN = 3.8f
        private const val MAX_GAIN = 8.0f
    }

    private val running = AtomicBoolean(false)
    private var thread: Thread? = null
    private var currentGain = DEFAULT_GAIN

    fun isRunning(): Boolean = running.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        currentGain = DEFAULT_GAIN
        val t = Thread(::captureLoop, "MicStreamer")
        t.priority = Thread.MAX_PRIORITY
        t.start()
        thread = t
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        thread?.interrupt()
        runCatching { thread?.join(500) }
        thread = null
    }

    @SuppressLint("MissingPermission")
    private fun captureLoop() {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(FRAME_BYTES_MONO * 4)

        val record = try {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(minBuf)
                .build()
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to create AudioRecord: ${t.message}", t)
            running.set(false)
            return
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord failed to initialize")
            record.release()
            running.set(false)
            return
        }

        var aec: AcousticEchoCanceler? = null
        var ns: NoiseSuppressor? = null
        var agc: AutomaticGainControl? = null
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(record.audioSessionId)
                aec?.enabled = true
            }
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(record.audioSessionId)
                ns?.enabled = true
            }
            if (AutomaticGainControl.isAvailable()) {
                agc = AutomaticGainControl.create(record.audioSessionId)
                agc?.enabled = true
            }
            Log.i(
                TAG,
                "Mic started (48kHz mono, AEC=${aec?.enabled == true}, NS=${ns?.enabled == true}, AGC=${agc?.enabled == true})"
            )
        } catch (t: Throwable) {
            Log.w(TAG, "AudioFX setup warning: ${t.message}")
        }

        val opusEnc = runCatching {
            OpusAudioCodec.Encoder(SAMPLE_RATE, 1, OPUS_BITRATE_BPS)
        }.onFailure {
            Log.w(TAG, "Opus encoder unavailable, falling back to PCM16: ${it.message}")
        }.getOrNull()

        val pcm = ByteArray(FRAME_BYTES_MONO)
        try {
            record.startRecording()
            while (running.get()) {
                var offset = 0
                while (offset < FRAME_BYTES_MONO && running.get()) {
                    val n = record.read(pcm, offset, FRAME_BYTES_MONO - offset, AudioRecord.READ_BLOCKING)
                    if (n < 0) {
                        Log.w(TAG, "AudioRecord.read error: $n")
                        return
                    }
                    offset += n
                }
                if (!running.get()) break

                applyVoiceAgcAndLimiter(pcm, offset)

                val ptsUs = SystemClock.elapsedRealtimeNanos() / 1000L
                if (opusEnc != null) {
                    opusEnc.encode(pcm, offset, ptsUs) { data, len, outPts ->
                        onEncodedAudio(Protocol.AUDIO_OPUS_FRAME, outPts, data, len)
                    }
                } else {
                    onEncodedAudio(Protocol.AUDIO_PCM_FRAME, ptsUs, pcm, offset)
                }
            }
        } catch (t: Throwable) {
            if (running.get()) {
                Log.e(TAG, "Mic capture error: ${t.message}", t)
            }
        } finally {
            opusEnc?.release()
            runCatching { agc?.release() }
            runCatching { aec?.release() }
            runCatching { ns?.release() }
            runCatching { record.stop() }
            runCatching { record.release() }
            running.set(false)
            Log.i(TAG, "Mic stopped")
        }
    }

    private fun applyVoiceAgcAndLimiter(pcm: ByteArray, length: Int) {
        val sampleCount = length / 2
        if (sampleCount <= 0) return

        var sumSq = 0.0
        var peak = 0
        for (i in 0 until sampleCount) {
            val lo = pcm[i * 2].toInt() and 0xFF
            val hi = pcm[i * 2 + 1].toInt()
            val s = (hi shl 8) or lo
            val a = if (s < 0) -s else s
            if (a > peak) peak = a
            sumSq += s.toDouble() * s.toDouble()
        }
        val rms = sqrt(sumSq / sampleCount).toFloat()

        // Adjust adaptive gain only during active speech so room noise isn't pumped
        if (rms >= SPEECH_FLOOR_RMS) {
            val desiredByRms = TARGET_RMS / rms
            val desiredByPeak = if (peak > 0) 24000f / peak else MAX_GAIN
            val desired = minOf(desiredByRms, desiredByPeak).coerceIn(MIN_GAIN, MAX_GAIN)
            val alpha = if (desired < currentGain) 0.35f else 0.08f
            currentGain = currentGain * (1f - alpha) + desired * alpha
        }

        val gain = currentGain
        for (i in 0 until sampleCount) {
            val lo = pcm[i * 2].toInt() and 0xFF
            val hi = pcm[i * 2 + 1].toInt()
            val s = (hi shl 8) or lo
            var boosted = s * gain
            // Soft-knee limiter above +/-25000 to prevent harsh digital clipping
            if (boosted > 25000f || boosted < -25000f) {
                boosted = (32000.0 * tanh(boosted / 32000.0)).toFloat()
            }
            val out = boosted.toInt().coerceIn(-32767, 32767)
            pcm[i * 2] = (out and 0xFF).toByte()
            pcm[i * 2 + 1] = ((out ushr 8) and 0xFF).toByte()
        }
    }
}
