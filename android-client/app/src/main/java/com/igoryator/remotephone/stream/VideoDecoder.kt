package com.igoryator.remotephone.stream

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.igoryator.remotephone.protocol.Protocol
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

/**
 * Ultra-low-latency hardware MediaCodec H.264 decoder rendering directly to a Surface.
 *
 * Uses a dedicated output-drain thread so frames are presented to the Surface the instant
 * hardware decoding completes — preventing 2-4 frames of pipeline lag at the end of animations.
 */
class VideoDecoder {

    companion object {
        private const val TAG = "VideoDecoder"
        private const val MIME_AVC = "video/avc"
    }

    private val lock = Any()
    private var surface: Surface? = null
    private var codec: MediaCodec? = null
    private var drainThread: Thread? = null
    @Volatile
    private var drainRunning = false

    private var configuredWidth = 0
    private var configuredHeight = 0
    private var pendingWidth = 576
    private var pendingHeight = 1024
    private var lastCsd: ByteArray? = null
    private var waitingForKeyframe = true

    private val fpsLock = Any()
    private val frameTimesMs = ArrayDeque<Long>()
    private val droppedFrames = AtomicInteger(0)

    fun setSurface(newSurface: Surface?) {
        synchronized(lock) {
            surface = newSurface
            if (newSurface == null) {
                releaseCodecLocked()
            } else if (lastCsd != null && pendingWidth > 0 && pendingHeight > 0) {
                reconfigureCodecLocked(pendingWidth, pendingHeight, lastCsd!!)
            }
        }
    }

    fun onStreamConfig(width: Int, height: Int) {
        synchronized(lock) {
            if (width <= 0 || height <= 0) return
            val changed = (width != configuredWidth || height != configuredHeight)
            pendingWidth = width
            pendingHeight = height
            if (changed) {
                Log.i(TAG, "Stream config changed -> ${width}x${height}")
                lastCsd = null
                waitingForKeyframe = true
                releaseCodecLocked()
            }
        }
    }

    fun feedFrame(nalData: ByteArray, offset: Int, length: Int, ptsUs: Long, flags: Int) {
        synchronized(lock) {
            val isConfig = (flags and Protocol.VIDEO_FLAG_CONFIG) != 0
            val isKeyframe = (flags and Protocol.VIDEO_FLAG_KEYFRAME) != 0

            if (isConfig) {
                val csd = nalData.copyOfRange(offset, offset + length)
                lastCsd = csd
                if (surface != null && pendingWidth > 0 && pendingHeight > 0) {
                    reconfigureCodecLocked(pendingWidth, pendingHeight, csd)
                }
                return
            }

            val activeCodec = codec ?: run {
                val s = surface
                val csd = lastCsd
                if (s != null && csd != null && pendingWidth > 0 && pendingHeight > 0) {
                    reconfigureCodecLocked(pendingWidth, pendingHeight, csd)
                    codec
                } else {
                    null
                }
            } ?: return

            if (waitingForKeyframe) {
                if (!isKeyframe) {
                    droppedFrames.incrementAndGet()
                    return
                }
                waitingForKeyframe = false
            }

            try {
                val inIdx = activeCodec.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val inBuf: ByteBuffer = activeCodec.getInputBuffer(inIdx) ?: return
                    inBuf.clear()
                    if (length <= inBuf.capacity()) {
                        inBuf.put(nalData, offset, length)
                        val codecFlags = if (isKeyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        activeCodec.queueInputBuffer(inIdx, 0, length, ptsUs, codecFlags)
                    } else {
                        activeCodec.queueInputBuffer(inIdx, 0, 0, ptsUs, 0)
                        droppedFrames.incrementAndGet()
                    }
                } else {
                    droppedFrames.incrementAndGet()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Decode input error, resetting decoder: ${t.message}")
                waitingForKeyframe = true
                releaseCodecLocked()
            }
        }
    }

    private fun reconfigureCodecLocked(width: Int, height: Int, csd: ByteArray) {
        val s = surface ?: return
        if (!s.isValid) return
        releaseCodecLocked()
        try {
            val c = MediaCodec.createDecoderByType(MIME_AVC)
            val fmt = MediaFormat.createVideoFormat(MIME_AVC, width, height)
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(csd))
            fmt.setInteger(MediaFormat.KEY_PRIORITY, 0)
            fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            try {
                c.configure(fmt, s, null, 0)
            } catch (t: Throwable) {
                Log.w(TAG, "Retrying decoder configure with minimal keys: ${t.message}")
                val minFmt = MediaFormat.createVideoFormat(MIME_AVC, width, height)
                minFmt.setByteBuffer("csd-0", ByteBuffer.wrap(csd))
                c.configure(minFmt, s, null, 0)
            }
            c.start()
            codec = c
            configuredWidth = width
            configuredHeight = height
            waitingForKeyframe = true
            startDrainThreadLocked(c)
            Log.i(TAG, "Decoder started for ${width}x${height} (async output drain)")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start decoder: ${t.message}", t)
            releaseCodecLocked()
        }
    }

    private fun startDrainThreadLocked(activeCodec: MediaCodec) {
        drainRunning = true
        val t = Thread({
            val info = MediaCodec.BufferInfo()
            while (drainRunning) {
                try {
                    val outIdx = activeCodec.dequeueOutputBuffer(info, 10_000)
                    if (outIdx >= 0) {
                        // Render immediately without waiting for presentation timestamp pacing
                        activeCodec.releaseOutputBuffer(outIdx, true)
                        recordRenderedFrame(SystemClock.uptimeMillis())
                    } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        Log.d(TAG, "Decoder output format: ${activeCodec.outputFormat}")
                    }
                } catch (e: IllegalStateException) {
                    // Codec stopped/released during reconfiguration
                    break
                } catch (t: Throwable) {
                    if (drainRunning) {
                        Log.w(TAG, "Drain loop error: ${t.message}")
                    }
                    break
                }
            }
        }, "VideoDecoderDrain")
        t.priority = Thread.MAX_PRIORITY
        t.start()
        drainThread = t
    }

    private fun recordRenderedFrame(nowMs: Long) {
        synchronized(fpsLock) {
            frameTimesMs.addLast(nowMs)
            val cutoff = nowMs - 1000L
            while (frameTimesMs.isNotEmpty() && frameTimesMs.first() < cutoff) {
                frameTimesMs.removeFirst()
            }
        }
    }

    fun getDecodeFps(): Float {
        synchronized(fpsLock) {
            val now = SystemClock.uptimeMillis()
            val cutoff = now - 1000L
            while (frameTimesMs.isNotEmpty() && frameTimesMs.first() < cutoff) {
                frameTimesMs.removeFirst()
            }
            return frameTimesMs.size.toFloat()
        }
    }

    fun isWaitingForKeyframe(): Boolean {
        synchronized(lock) {
            return waitingForKeyframe
        }
    }

    fun consumeDroppedFrames(): Int = droppedFrames.getAndSet(0)

    fun release() {
        synchronized(lock) {
            surface = null
            releaseCodecLocked()
        }
    }

    private fun releaseCodecLocked() {
        drainRunning = false
        val c = codec
        codec = null
        configuredWidth = 0
        configuredHeight = 0
        val t = drainThread
        drainThread = null
        if (c != null) {
            try {
                c.stop()
            } catch (_: Throwable) {
            }
            try {
                c.release()
            } catch (_: Throwable) {
            }
        }
        if (t != null && t !== Thread.currentThread()) {
            t.interrupt()
            try {
                t.join(300)
            } catch (_: InterruptedException) {
            }
        }
    }
}
