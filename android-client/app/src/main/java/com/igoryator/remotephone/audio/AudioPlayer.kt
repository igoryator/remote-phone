package com.igoryator.remotephone.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import com.igoryator.remotephone.protocol.Protocol
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Low-latency downlink audio player (Redroid speaker -> Real phone speaker).
 * Decodes 48 kHz stereo Opus (or PCM16 fallback) and renders to a low-latency AudioTrack.
 */
class AudioPlayer {

    companion object {
        private const val TAG = "AudioPlayer"
        private const val SAMPLE_RATE = 48_000
    }

    private data class Packet(
        val msgType: Byte,
        val ptsUs: Long,
        val data: ByteArray,
    )

    private val running = AtomicBoolean(false)
    @Volatile
    private var enabled = true
    private val queue = ArrayBlockingQueue<Packet>(8)
    private var thread: Thread? = null

    fun setEnabled(isEnabled: Boolean) {
        enabled = isEnabled
        if (!isEnabled) {
            queue.clear()
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val t = Thread(::playLoop, "AudioPlayer")
        t.priority = Thread.MAX_PRIORITY
        t.start()
        thread = t
    }

    fun feed(msgType: Byte, ptsUs: Long, payload: ByteArray, offset: Int, length: Int) {
        if (!running.get() || !enabled || length <= 0) return
        val copy = payload.copyOfRange(offset, offset + length)
        val pkt = Packet(msgType, ptsUs, copy)
        while (!queue.offer(pkt)) {
            queue.poll() // keep audio synchronized by shedding stale packets
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        queue.clear()
        thread?.interrupt()
        runCatching { thread?.join(500) }
        thread = null
    }

    private fun playLoop() {
        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(3840 * 2)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()

        val opusDec = runCatching {
            OpusAudioCodec.Decoder(SAMPLE_RATE, 2)
        }.onFailure {
            Log.w(TAG, "Opus decoder unavailable, expecting PCM16: ${it.message}")
        }.getOrNull()

        try {
            track.play()
            while (running.get()) {
                val pkt = queue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                if (!enabled) continue
                if (pkt.msgType == Protocol.AUDIO_OPUS_FRAME && opusDec != null) {
                    opusDec.decode(pkt.data, 0, pkt.data.size, pkt.ptsUs) { pcm, len ->
                        if (enabled && running.get()) {
                            track.write(pcm, 0, len, AudioTrack.WRITE_BLOCKING)
                        }
                    }
                } else if (pkt.msgType == Protocol.AUDIO_PCM_FRAME) {
                    track.write(pkt.data, 0, pkt.data.size, AudioTrack.WRITE_BLOCKING)
                }
            }
        } catch (_: InterruptedException) {
            // normal stop
        } catch (t: Throwable) {
            if (running.get()) {
                Log.e(TAG, "Audio playback error: ${t.message}", t)
            }
        } finally {
            opusDec?.release()
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }
}
