package com.igoryator.remotephone.agent;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Hardware/software MediaCodec H.264 screen encoder supporting:
 *  - Zero-glitch live bitrate changes (PARAMETER_KEY_VIDEO_BITRATE)
 *  - On-demand keyframe generation (PARAMETER_KEY_REQUEST_SYNC_FRAME)
 *  - Fast in-session resolution / FPS / orientation reconfiguration (~80ms)
 */
public final class ScreenEncoder {

    public interface FrameCallback {
        void onStreamConfig(int displayW, int displayH, int rotation,
                            int videoW, int videoH, int fps, int bitrateBps, int tier);
        void onVideoFrame(byte[] data, int length, long ptsUs, int flags);
    }

    private static final String MIME_AVC = "video/avc";

    private final FrameCallback callback;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Object configLock = new Object();

    private volatile int targetWidth = 720;
    private volatile int targetHeight = 1280;
    private volatile int targetFps = 30;
    private volatile int targetBitrateBps = 2_000_000;
    private volatile int targetTier = 2;

    private volatile boolean reconfigureRequested = false;
    private volatile int pendingBitrateBps = -1;
    private volatile boolean keyframeRequested = false;

    private volatile int currentDisplayWidth = 1080;
    private volatile int currentDisplayHeight = 1920;
    private volatile int currentRotation = 0;

    private Thread encoderThread;

    public ScreenEncoder(FrameCallback callback) {
        this.callback = callback;
    }

    public int getCurrentDisplayWidth() {
        return currentDisplayWidth;
    }

    public int getCurrentDisplayHeight() {
        return currentDisplayHeight;
    }

    public int getCurrentRotation() {
        return currentRotation;
    }

    public void start(int width, int height, int fps, int bitrateBps, int tier) {
        synchronized (configLock) {
            this.targetWidth = sanitizeDim(width, 320, 1920);
            this.targetHeight = sanitizeDim(height, 320, 1920);
            this.targetFps = clamp(fps, 10, 60);
            this.targetBitrateBps = clamp(bitrateBps, 200_000, 12_000_000);
            this.targetTier = tier;
            this.reconfigureRequested = false;
            this.pendingBitrateBps = -1;
            this.keyframeRequested = false;
        }
        if (running.compareAndSet(false, true)) {
            encoderThread = new Thread(this::encodeLoop, "ScreenEncoder");
            encoderThread.start();
        }
    }

    public void stop() {
        running.set(false);
        Thread t = encoderThread;
        if (t != null) {
            t.interrupt();
            try {
                t.join(1500);
            } catch (InterruptedException ignored) {
            }
            encoderThread = null;
        }
    }

    public void updateBitrate(int bitrateBps) {
        int clamped = clamp(bitrateBps, 200_000, 12_000_000);
        synchronized (configLock) {
            this.targetBitrateBps = clamped;
            this.pendingBitrateBps = clamped;
        }
    }

    public void updateProfile(int width, int height, int fps, int bitrateBps, int tier) {
        int w = sanitizeDim(width, 320, 1920);
        int h = sanitizeDim(height, 320, 1920);
        int f = clamp(fps, 10, 60);
        int br = clamp(bitrateBps, 200_000, 12_000_000);
        synchronized (configLock) {
            boolean geomChanged = (w != this.targetWidth || h != this.targetHeight || f != this.targetFps);
            this.targetWidth = w;
            this.targetHeight = h;
            this.targetFps = f;
            this.targetBitrateBps = br;
            this.targetTier = tier;
            if (geomChanged) {
                this.reconfigureRequested = true;
            } else {
                this.pendingBitrateBps = br;
            }
        }
    }

    public void requestKeyframe() {
        this.keyframeRequested = true;
    }

    private void encodeLoop() {
        while (running.get()) {
            DisplayHelper.DisplayMetricsInfo disp = DisplayHelper.getDisplayInfo(0);
            currentDisplayWidth = disp.width;
            currentDisplayHeight = disp.height;
            currentRotation = disp.rotation;

            int encW;
            int encH;
            int fps;
            int bitrate;
            int tier;
            synchronized (configLock) {
                // Orient encoder target to match current display orientation (portrait vs landscape)
                boolean displayLandscape = disp.width > disp.height;
                int shortSide = Math.min(targetWidth, targetHeight);
                int longSide = Math.max(targetWidth, targetHeight);
                if (displayLandscape) {
                    encW = longSide;
                    encH = shortSide;
                } else {
                    encW = shortSide;
                    encH = longSide;
                }
                // Ensure we never upscale above actual display resolution
                if (encW > disp.width || encH > disp.height) {
                    encW = align8(disp.width);
                    encH = align8(disp.height);
                }
                fps = targetFps;
                bitrate = targetBitrateBps;
                tier = targetTier;
                reconfigureRequested = false;
                pendingBitrateBps = -1;
            }

            MediaCodec codec = null;
            Surface inputSurface = null;
            DisplayHelper.MirrorSession mirror = null;
            try {
                codec = createAndConfigureCodec(encW, encH, fps, bitrate);
                inputSurface = codec.createInputSurface();
                codec.start();

                // Always create a fresh VirtualDisplay for the new Surface so SurfaceFlinger
                // immediately composites an initial frame even when the screen is static.
                mirror = DisplayHelper.createMirror(
                        0, disp.width, disp.height, disp.layerStack,
                        encW, encH, inputSurface
                );

                callback.onStreamConfig(
                        disp.width, disp.height, disp.rotation,
                        encW, encH, fps, bitrate, tier
                );

                MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
                byte[] copyBuf = new byte[256 * 1024];
                long lastRotationCheckMs = SystemClock.uptimeMillis();
                boolean sentFirstSync = false;

                while (running.get() && !reconfigureRequested) {
                    // Apply live bitrate updates without restarting encoder
                    int newBr = pendingBitrateBps;
                    if (newBr > 0) {
                        pendingBitrateBps = -1;
                        try {
                            Bundle params = new Bundle();
                            params.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, newBr);
                            codec.setParameters(params);
                        } catch (Throwable t) {
                            System.err.println("[ScreenEncoder] setParameters bitrate failed: " + t);
                        }
                    }

                    // On-demand keyframe
                    if (keyframeRequested) {
                        keyframeRequested = false;
                        try {
                            Bundle params = new Bundle();
                            params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                            codec.setParameters(params);
                        } catch (Throwable ignored) {
                        }
                    }

                    // Periodically check display rotation change (every 500ms)
                    long nowMs = SystemClock.uptimeMillis();
                    if (nowMs - lastRotationCheckMs >= 500) {
                        lastRotationCheckMs = nowMs;
                        DisplayHelper.DisplayMetricsInfo cur = DisplayHelper.getDisplayInfo(0);
                        if (cur.rotation != disp.rotation
                                || cur.width != disp.width
                                || cur.height != disp.height) {
                            System.err.println("[ScreenEncoder] Display changed -> reconfiguring");
                            break;
                        }
                    }

                    int outIdx = codec.dequeueOutputBuffer(bufferInfo, 8_000);
                    if (outIdx >= 0) {
                        try {
                            ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                            if (outBuf != null && bufferInfo.size > 0) {
                                int size = bufferInfo.size;
                                if (size > copyBuf.length) {
                                    copyBuf = new byte[Math.max(size, copyBuf.length * 2)];
                                }
                                outBuf.position(bufferInfo.offset);
                                outBuf.limit(bufferInfo.offset + size);
                                outBuf.get(copyBuf, 0, size);

                                int frameFlags = 0;
                                if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                                    frameFlags |= 0x02;
                                }
                                if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) {
                                    frameFlags |= 0x01;
                                    sentFirstSync = true;
                                }
                                callback.onVideoFrame(copyBuf, size, bufferInfo.presentationTimeUs, frameFlags);
                            }
                        } finally {
                            codec.releaseOutputBuffer(outIdx, false);
                        }
                        if (!sentFirstSync) {
                            keyframeRequested = true;
                        }
                    }
                }
            } catch (Throwable t) {
                System.err.println("[ScreenEncoder] Encoder cycle error: " + t);
                t.printStackTrace(System.err);
                try {
                    Thread.sleep(250);
                } catch (InterruptedException ignored) {
                    break;
                }
            } finally {
                if (mirror != null) {
                    mirror.release();
                }
                if (codec != null) {
                    try {
                        codec.stop();
                    } catch (Throwable ignored) {
                    }
                    try {
                        codec.release();
                    } catch (Throwable ignored) {
                    }
                }
                if (inputSurface != null) {
                    try {
                        inputSurface.release();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    private static MediaCodec createAndConfigureCodec(int width, int height, int fps, int bitrateBps)
            throws Exception {
        MediaCodec codec = MediaCodec.createEncoderByType(MIME_AVC);
        MediaFormat fmt = MediaFormat.createVideoFormat(MIME_AVC, width, height);
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps);
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, fps);
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10);
        fmt.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 500_000L);
        fmt.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        fmt.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
        fmt.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel4);
        fmt.setInteger(MediaFormat.KEY_COMPLEXITY, 0);
        fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);
        fmt.setInteger(MediaFormat.KEY_LATENCY, 1);

        try {
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            System.err.println("[ScreenEncoder] Configured fast Baseline/C0 encoder " + width + "x" + height + "@" + fps);
            return codec;
        } catch (Throwable t) {
            System.err.println("[ScreenEncoder] Retrying codec.configure without optional keys: " + t);
            codec.release();
            codec = MediaCodec.createEncoderByType(MIME_AVC);
            MediaFormat minFmt = MediaFormat.createVideoFormat(MIME_AVC, width, height);
            minFmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            minFmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps);
            minFmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            minFmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10);
            minFmt.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 500_000L);
            codec.configure(minFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            return codec;
        }
    }

    private static int sanitizeDim(int val, int min, int max) {
        int c = clamp(val, min, max);
        return align8(c);
    }

    private static int align8(int val) {
        return (val / 8) * 8;
    }

    private static int clamp(int val, int min, int max) {
        return Math.max(min, Math.min(max, val));
    }
}
