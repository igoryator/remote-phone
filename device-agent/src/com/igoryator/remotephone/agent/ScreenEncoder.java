package com.igoryator.remotephone.agent;

import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * High-performance screen encoder for Redroid.
 *
 * Primary path: ImageReader (RGBA_8888) -> Shared Memory -> static ARM64 NEON libx264
 *   (ultrafast + zerolatency + 4 sliced threads: 720p@60fps and 1080p@60fps on Raspberry Pi 5).
 * Fallback path: Android MediaCodec (c2.android.avc.encoder) if native x264 helper is unavailable.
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
    private final Object frameSignal = new Object();

    private volatile int targetWidth = 720;
    private volatile int targetHeight = 1280;
    private volatile int targetFps = 60;
    private volatile int targetBitrateBps = 2_500_000;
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
            this.targetWidth = sanitizeDim(width, 256, 1920);
            this.targetHeight = sanitizeDim(height, 256, 1920);
            this.targetFps = clamp(fps, 10, 60);
            this.targetBitrateBps = clamp(bitrateBps, 180_000, 14_000_000);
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
        int clamped = clamp(bitrateBps, 180_000, 14_000_000);
        synchronized (configLock) {
            this.targetBitrateBps = clamped;
            this.pendingBitrateBps = clamped;
        }
    }

    public void updateProfile(int width, int height, int fps, int bitrateBps, int tier) {
        int w = sanitizeDim(width, 256, 1920);
        int h = sanitizeDim(height, 256, 1920);
        int f = clamp(fps, 10, 60);
        int br = clamp(bitrateBps, 180_000, 14_000_000);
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
        synchronized (frameSignal) {
            frameSignal.notifyAll();
        }
    }

    private void encodeLoop() {
        if (X264NativeSession.isAvailable()) {
            try {
                encodeLoopX264();
                return;
            } catch (Throwable t) {
                System.err.println("[ScreenEncoder] Native x264 failed, falling back to MediaCodec: " + t);
                t.printStackTrace(System.err);
            }
        }
        encodeLoopMediaCodec();
    }

    private void encodeLoopX264() throws Exception {
        X264NativeSession x264 = new X264NativeSession();
        HandlerThread irThread = new HandlerThread("ImageReaderThread");
        irThread.start();
        Handler irHandler = new Handler(irThread.getLooper());

        try {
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

                ImageReader imageReader = null;
                DisplayHelper.MirrorSession mirror = null;
                final AtomicBoolean frameAvailable = new AtomicBoolean(false);

                try {
                    X264NativeSession.EncodedPacket csd = x264.reconfig(encW, encH, fps, bitrate);

                    imageReader = ImageReader.newInstance(encW, encH, PixelFormat.RGBA_8888, 3);
                    imageReader.setOnImageAvailableListener(reader -> {
                        frameAvailable.set(true);
                        synchronized (frameSignal) {
                            frameSignal.notify();
                        }
                    }, irHandler);

                    mirror = DisplayHelper.createMirror(
                            0, disp.width, disp.height, disp.layerStack,
                            encW, encH, imageReader.getSurface()
                    );

                    callback.onStreamConfig(
                            disp.width, disp.height, disp.rotation,
                            encW, encH, fps, bitrate, tier
                    );
                    if (csd != null && csd.length > 0) {
                        callback.onVideoFrame(csd.data, csd.length, 0L, csd.flags);
                    }

                    long minFrameIntervalNs = (fps < 60) ? (1_000_000_000L / fps) : 0L;
                    long lastEncodeNs = 0L;
                    long lastRotationCheckMs = SystemClock.uptimeMillis();
                    int lastRowStride = 0;

                    while (running.get() && !reconfigureRequested) {
                        int newBr = pendingBitrateBps;
                        if (newBr > 0) {
                            pendingBitrateBps = -1;
                            x264.setBitrate(newBr);
                        }

                        boolean forceIdr = false;
                        if (keyframeRequested) {
                            keyframeRequested = false;
                            forceIdr = true;
                        }

                        long nowMs = SystemClock.uptimeMillis();
                        if (nowMs - lastRotationCheckMs >= 500) {
                            lastRotationCheckMs = nowMs;
                            DisplayHelper.DisplayMetricsInfo cur = DisplayHelper.getDisplayInfo(0);
                            if (cur.rotation != disp.rotation
                                    || cur.width != disp.width
                                    || cur.height != disp.height) {
                                System.err.println("[ScreenEncoder] Display changed -> reconfiguring x264");
                                break;
                            }
                        }

                        Image image = null;
                        if (frameAvailable.getAndSet(false)) {
                            image = imageReader.acquireLatestImage();
                        }

                        if (image != null) {
                            int rowStride;
                            long ptsUs;
                            try {
                                Image.Plane plane = image.getPlanes()[0];
                                rowStride = plane.getRowStride();
                                ptsUs = image.getTimestamp() / 1000L;
                                if (ptsUs <= 0L) {
                                    ptsUs = SystemClock.elapsedRealtimeNanos() / 1000L;
                                }
                                x264.copyPlaneToShm(plane.getBuffer());
                                lastRowStride = rowStride;
                            } finally {
                                image.close();
                            }

                            long nowNs = System.nanoTime();
                            if (minFrameIntervalNs > 0L && lastEncodeNs > 0L) {
                                long elapsedNs = nowNs - lastEncodeNs;
                                if (elapsedNs < minFrameIntervalNs && !forceIdr) {
                                    // Respect explicit low-FPS cap on low tiers
                                    continue;
                                }
                            }
                            lastEncodeNs = nowNs;

                            X264NativeSession.EncodedPacket pkt =
                                    x264.encodeFromShm(rowStride, ptsUs, forceIdr);
                            if (pkt != null && pkt.length > 0) {
                                callback.onVideoFrame(pkt.data, pkt.length, pkt.ptsUs, pkt.flags);
                            }
                        } else if (forceIdr && lastRowStride > 0) {
                            // Static screen keyframe recovery without waiting for SurfaceFlinger
                            long ptsUs = SystemClock.elapsedRealtimeNanos() / 1000L;
                            X264NativeSession.EncodedPacket pkt =
                                    x264.encodeFromShm(lastRowStride, ptsUs, true);
                            if (pkt != null && pkt.length > 0) {
                                callback.onVideoFrame(pkt.data, pkt.length, pkt.ptsUs, pkt.flags);
                            }
                        } else {
                            synchronized (frameSignal) {
                                if (!frameAvailable.get() && running.get() && !reconfigureRequested) {
                                    try {
                                        frameSignal.wait(10);
                                    } catch (InterruptedException ie) {
                                        if (!running.get()) break;
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    if (mirror != null) {
                        mirror.release();
                    }
                    if (imageReader != null) {
                        try {
                            imageReader.close();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
        } finally {
            irThread.quitSafely();
            x264.close();
        }
    }

    private void encodeLoopMediaCodec() {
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
                    int newBr = pendingBitrateBps;
                    if (newBr > 0) {
                        pendingBitrateBps = -1;
                        try {
                            Bundle params = new Bundle();
                            params.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, newBr);
                            codec.setParameters(params);
                        } catch (Throwable ignored) {
                        }
                    }

                    if (keyframeRequested) {
                        keyframeRequested = false;
                        try {
                            Bundle params = new Bundle();
                            params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                            codec.setParameters(params);
                        } catch (Throwable ignored) {
                        }
                    }

                    long nowMs = SystemClock.uptimeMillis();
                    if (nowMs - lastRotationCheckMs >= 500) {
                        lastRotationCheckMs = nowMs;
                        DisplayHelper.DisplayMetricsInfo cur = DisplayHelper.getDisplayInfo(0);
                        if (cur.rotation != disp.rotation
                                || cur.width != disp.width
                                || cur.height != disp.height) {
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
                System.err.println("[ScreenEncoder] MediaCodec cycle error: " + t);
                try {
                    Thread.sleep(250);
                } catch (InterruptedException ignored) {
                    break;
                }
            } finally {
                if (mirror != null) mirror.release();
                if (codec != null) {
                    try { codec.stop(); } catch (Throwable ignored) {}
                    try { codec.release(); } catch (Throwable ignored) {}
                }
                if (inputSurface != null) {
                    try { inputSurface.release(); } catch (Throwable ignored) {}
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
            return codec;
        } catch (Throwable t) {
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
        return align8(clamp(val, min, max));
    }

    private static int align8(int val) {
        return (val / 8) * 8;
    }

    private static int clamp(int val, int min, int max) {
        return Math.max(min, Math.min(max, val));
    }
}
