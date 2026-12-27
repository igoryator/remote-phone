package com.igoryator.remotephone.audio

import android.media.MediaCodec
import android.media.MediaFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Built-in Android MediaCodec Opus wrapper (48 kHz, 20 ms frames).
 */
object OpusAudioCodec {
    private const val MIME_OPUS = "audio/opus"
    const val SAMPLE_RATE = 48_000

    fun buildOpusHead(channels: Int, sampleRate: Int): ByteArray {
        return ByteBuffer.allocate(19)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put('O'.code.toByte()).put('p'.code.toByte()).put('u'.code.toByte()).put('s'.code.toByte())
            .put('H'.code.toByte()).put('e'.code.toByte()).put('a'.code.toByte()).put('d'.code.toByte())
            .put(1) // version
            .put(channels.toByte())
            .putShort(312) // pre-skip (6.5 ms @ 48 kHz)
            .putInt(sampleRate)
            .putShort(0) // output gain
            .put(0) // channel mapping family 0
            .array()
    }

    private fun leLong(v: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array()

    class Encoder(sampleRate: Int, channels: Int, bitrateBps: Int) {
        private val codec: MediaCodec
        private val info = MediaCodec.BufferInfo()
        private var outCopy = ByteArray(4096)

        init {
            val c = MediaCodec.createEncoderByType(MIME_OPUS)
            val fmt = MediaFormat.createAudioFormat(MIME_OPUS, sampleRate, channels)
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            runCatching { fmt.setInteger(MediaFormat.KEY_COMPLEXITY, 4) }
            c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            c.start()
            codec = c
        }

        fun encode(pcm: ByteArray, length: Int, ptsUs: Long, onPacket: (ByteArray, Int, Long) -> Unit) {
            val inIdx = codec.dequeueInputBuffer(15_000)
            if (inIdx >= 0) {
                val inBuf = codec.getInputBuffer(inIdx)
                if (inBuf != null) {
                    inBuf.clear()
                    val n = length.coerceAtMost(inBuf.capacity())
                    inBuf.put(pcm, 0, n)
                    codec.queueInputBuffer(inIdx, 0, n, ptsUs, 0)
                }
            }

            var timeoutUs = 5_000L
            while (true) {
                val outIdx = codec.dequeueOutputBuffer(info, timeoutUs)
                timeoutUs = 0L
                if (outIdx >= 0) {
                    try {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (outBuf != null && info.size > 0 && !isConfig) {
                            val sz = info.size
                            if (sz > outCopy.size) outCopy = ByteArray(sz * 2)
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + sz)
                            outBuf.get(outCopy, 0, sz)
                            onPacket(outCopy, sz, info.presentationTimeUs)
                        }
                    } finally {
                        codec.releaseOutputBuffer(outIdx, false)
                    }
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    continue
                } else {
                    break
                }
            }
        }

        fun release() {
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
    }

    class Decoder(sampleRate: Int, channels: Int) {
        private val codec: MediaCodec
        private val info = MediaCodec.BufferInfo()
        private var outCopy = ByteArray(16384)

        init {
            val c = MediaCodec.createDecoderByType(MIME_OPUS)
            val fmt = MediaFormat.createAudioFormat(MIME_OPUS, sampleRate, channels)
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(buildOpusHead(channels, sampleRate)))
            fmt.setByteBuffer("csd-1", ByteBuffer.wrap(leLong(6_500_000L)))
            fmt.setByteBuffer("csd-2", ByteBuffer.wrap(leLong(80_000_000L)))
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192)
            c.configure(fmt, null, null, 0)
            c.start()
            codec = c
        }

        fun decode(opus: ByteArray, offset: Int, length: Int, ptsUs: Long, onPcm: (ByteArray, Int) -> Unit) {
            val inIdx = codec.dequeueInputBuffer(15_000)
            if (inIdx >= 0) {
                val inBuf = codec.getInputBuffer(inIdx)
                if (inBuf != null) {
                    inBuf.clear()
                    val n = length.coerceAtMost(inBuf.capacity())
                    inBuf.put(opus, offset, n)
                    codec.queueInputBuffer(inIdx, 0, n, ptsUs, 0)
                }
            }

            var timeoutUs = 5_000L
            while (true) {
                val outIdx = codec.dequeueOutputBuffer(info, timeoutUs)
                timeoutUs = 0L
                if (outIdx >= 0) {
                    try {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0) {
                            val sz = info.size
                            if (sz > outCopy.size) outCopy = ByteArray(sz * 2)
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + sz)
                            outBuf.get(outCopy, 0, sz)
                            onPcm(outCopy, sz)
                        }
                    } finally {
                        codec.releaseOutputBuffer(outIdx, false)
                    }
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    continue
                } else {
                    break
                }
            }
        }

        fun release() {
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
    }
}
