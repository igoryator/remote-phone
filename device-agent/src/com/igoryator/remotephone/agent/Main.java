package com.igoryator.remotephone.agent;

import android.content.Context;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Looper;
import android.os.SystemClock;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Redroid device-side agent launched via `app_process`.
 * Listens on abstract Unix socket `remote_phone_agent` (forwarded over ADB by pi-server).
 * Speaks Remote Phone Binary Protocol v1 (video, input, bidirectional Opus audio, camera HAL notify).
 */
public final class Main {

    private static final String SOCKET_NAME = "remote_phone_agent";
    private static final byte PROTO_VERSION = 0x01;

    private static final byte CH_CONTROL = 0x01;
    private static final byte CH_VIDEO = 0x02;
    private static final byte CH_AUDIO_DOWN = 0x04;
    private static final byte CH_AUDIO_UP = 0x05;

    // Server -> Client CONTROL
    private static final byte CTRL_HELLO_ACK = 0x01;
    private static final byte CTRL_STREAM_CONFIG = 0x02;
    private static final byte CTRL_CAMERA_REQUEST = 0x03;

    // Client -> Server CONTROL
    private static final byte CTRL_HELLO = 0x10;
    private static final byte CTRL_TOUCH_EVENT = 0x11;
    private static final byte CTRL_KEY_EVENT = 0x12;
    private static final byte CTRL_TEXT_INPUT = 0x13;
    private static final byte CTRL_SET_BITRATE = 0x14;
    private static final byte CTRL_SET_STREAM_PROFILE = 0x15;
    private static final byte CTRL_REQUEST_KEYFRAME = 0x16;
    private static final byte CTRL_SYSTEM_ACTION = 0x17;
    private static final byte CTRL_SET_AUDIO_STATE = 0x18;

    // Server -> Client VIDEO
    private static final byte VIDEO_H264_FRAME = 0x01;

    public static void main(String[] args) {
        PrintStream rawErr = new PrintStream(new FileOutputStream(FileDescriptor.err), true);
        Context systemContext = null;
        try {
            Looper.prepareMainLooper();
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            Object at = atClass.getMethod("systemMain").invoke(null);
            systemContext = (Context) atClass.getMethod("getSystemContext").invoke(at);
            System.setErr(rawErr);
        } catch (Throwable t) {
            System.setErr(rawErr);
            System.err.println("[RemotePhoneAgent] SystemContext unavailable (audio disabled): " + t);
        }

        String socketName = (args.length > 0 && !args[0].isEmpty()) ? args[0] : SOCKET_NAME;
        System.err.println("[RemotePhoneAgent] Starting on localabstract:" + socketName);

        InputInjector injector;
        try {
            injector = new InputInjector();
        } catch (Throwable t) {
            System.err.println("[RemotePhoneAgent] Failed to initialize InputInjector: " + t);
            t.printStackTrace(System.err);
            System.exit(1);
            return;
        }

        CameraNotifier cameraNotifier = new CameraNotifier();
        cameraNotifier.start();

        try (LocalServerSocket serverSocket = new LocalServerSocket(socketName)) {
            System.err.println("[RemotePhoneAgent] Listening for connections...");
            while (true) {
                LocalSocket client = serverSocket.accept();
                System.err.println("[RemotePhoneAgent] Client connected");
                handleSession(client, injector, systemContext, cameraNotifier);
                System.err.println("[RemotePhoneAgent] Client disconnected");
            }
        } catch (Throwable t) {
            System.err.println("[RemotePhoneAgent] Fatal server error: " + t);
            t.printStackTrace(System.err);
            System.exit(2);
        }
    }

    private static void handleSession(LocalSocket client, InputInjector injector, Context systemContext,
                                      CameraNotifier cameraNotifier) {
        final Object writeLock = new Object();
        final AtomicInteger ctrlSeq = new AtomicInteger(0);
        final AtomicInteger videoSeq = new AtomicInteger(0);
        final AtomicInteger audioSeq = new AtomicInteger(0);

        DataInputStream in;
        DataOutputStream out;
        try {
            in = new DataInputStream(new BufferedInputStream(client.getInputStream(), 64 * 1024));
            out = new DataOutputStream(new BufferedOutputStream(client.getOutputStream(), 256 * 1024));
        } catch (IOException e) {
            closeQuietly(client);
            return;
        }

        final boolean[] socketAlive = new boolean[]{true};

        ScreenEncoder encoder = new ScreenEncoder(new ScreenEncoder.FrameCallback() {
            @Override
            public void onStreamConfig(int displayW, int displayH, int rotation,
                                       int videoW, int videoH, int fps, int bitrateBps, int tier) {
                if (!socketAlive[0]) return;
                ByteBuffer buf = ByteBuffer.allocate(15);
                buf.putShort((short) displayW);
                buf.putShort((short) displayH);
                buf.put((byte) rotation);
                buf.putShort((short) videoW);
                buf.putShort((short) videoH);
                buf.put((byte) fps);
                buf.putInt(bitrateBps);
                buf.put((byte) tier);
                try {
                    sendFrame(out, writeLock, CH_CONTROL, CTRL_STREAM_CONFIG, (byte) 0,
                            ctrlSeq.incrementAndGet(), buf.array(), 15);
                } catch (IOException e) {
                    socketAlive[0] = false;
                }
            }

            @Override
            public void onVideoFrame(byte[] data, int length, long ptsUs, int flags) {
                if (!socketAlive[0]) return;
                int encodeTsMs = (int) (SystemClock.uptimeMillis() & 0xFFFFFFFFL);
                try {
                    synchronized (writeLock) {
                        out.writeByte(PROTO_VERSION);
                        out.writeByte(CH_VIDEO);
                        out.writeByte(VIDEO_H264_FRAME);
                        out.writeByte((byte) flags);
                        out.writeInt(videoSeq.incrementAndGet());
                        out.writeInt(12 + length);
                        out.writeLong(ptsUs);
                        out.writeInt(encodeTsMs);
                        out.write(data, 0, length);
                        out.flush();
                    }
                } catch (IOException e) {
                    socketAlive[0] = false;
                }
            }
        });

        AudioBridge audioBridge = null;
        if (systemContext != null) {
            audioBridge = new AudioBridge(systemContext, (msgType, data, length, ptsUs) -> {
                if (!socketAlive[0]) return;
                try {
                    synchronized (writeLock) {
                        out.writeByte(PROTO_VERSION);
                        out.writeByte(CH_AUDIO_DOWN);
                        out.writeByte(msgType);
                        out.writeByte(0);
                        out.writeInt(audioSeq.incrementAndGet());
                        out.writeInt(8 + length);
                        out.writeLong(ptsUs);
                        out.write(data, 0, length);
                        out.flush();
                    }
                } catch (IOException e) {
                    socketAlive[0] = false;
                }
            });
        }

        cameraNotifier.setListener((facing, active) -> {
            if (!socketAlive[0]) return;
            ByteBuffer cbuf = ByteBuffer.allocate(7);
            cbuf.put((byte) (facing & 0xFF));
            cbuf.put((byte) (active ? 1 : 0));
            cbuf.putShort((short) 1280);
            cbuf.putShort((short) 720);
            cbuf.put((byte) 30);
            try {
                sendFrame(out, writeLock, CH_CONTROL, CTRL_CAMERA_REQUEST, (byte) 0,
                        ctrlSeq.incrementAndGet(), cbuf.array(), 7);
            } catch (IOException e) {
                socketAlive[0] = false;
            }
        });

        try {
            injector.performSystemAction(1); // wake screen

            byte[] header = new byte[12];
            boolean encoderStarted = false;
            boolean audioStarted = false;

            while (socketAlive[0]) {
                in.readFully(header);
                byte version = header[0];
                if (version != PROTO_VERSION) {
                    System.err.println("[RemotePhoneAgent] Unknown protocol version: " + version);
                    break;
                }
                byte channel = header[1];
                byte msgType = header[2];
                int payloadLen = ((header[8] & 0xFF) << 24)
                        | ((header[9] & 0xFF) << 16)
                        | ((header[10] & 0xFF) << 8)
                        | (header[11] & 0xFF);

                if (payloadLen < 0 || payloadLen > 4 * 1024 * 1024) {
                    System.err.println("[RemotePhoneAgent] Invalid payload length: " + payloadLen);
                    break;
                }

                byte[] payload = (payloadLen > 0) ? new byte[payloadLen] : new byte[0];
                if (payloadLen > 0) {
                    in.readFully(payload);
                }

                if (channel == CH_AUDIO_UP) {
                    if (audioBridge != null && audioStarted && payloadLen > 8) {
                        ByteBuffer abb = ByteBuffer.wrap(payload, 0, 8);
                        long ptsUs = abb.getLong();
                        audioBridge.feedUplink(msgType, ptsUs, payload, 8, payloadLen - 8);
                    }
                    continue;
                }

                if (channel != CH_CONTROL) {
                    continue;
                }

                ByteBuffer bb = ByteBuffer.wrap(payload);
                switch (msgType) {
                    case CTRL_HELLO: {
                        int reqW = bb.getShort() & 0xFFFF;
                        int reqH = bb.getShort() & 0xFFFF;
                        int reqFps = bb.get() & 0xFF;
                        int reqBitrate = bb.getInt();
                        int reqTier = bb.get() & 0xFF;

                        DisplayHelper.DisplayMetricsInfo disp = DisplayHelper.getDisplayInfo(0);
                        ByteBuffer ack = ByteBuffer.allocate(15);
                        ack.putShort((short) disp.width);
                        ack.putShort((short) disp.height);
                        ack.put((byte) disp.rotation);
                        ack.put((byte) (audioBridge != null ? 0x1F : 0x17)); // bit3=AUDIO, bit4=CAMERA
                        ack.putShort((short) reqW);
                        ack.putShort((short) reqH);
                        ack.put((byte) reqFps);
                        ack.putInt(reqBitrate);
                        sendFrame(out, writeLock, CH_CONTROL, CTRL_HELLO_ACK, (byte) 0,
                                ctrlSeq.incrementAndGet(), ack.array(), 15);

                        if (!encoderStarted) {
                            encoder.start(reqW, reqH, reqFps, reqBitrate, reqTier);
                            encoderStarted = true;
                        } else {
                            encoder.updateProfile(reqW, reqH, reqFps, reqBitrate, reqTier);
                        }
                        if (audioBridge != null && !audioStarted) {
                            audioStarted = audioBridge.start(true, false);
                        }
                        break;
                    }
                    case CTRL_TOUCH_EVENT: {
                        if (payloadLen < 3) break;
                        int actionMasked = bb.get() & 0xFF;
                        int actionIndex = bb.get() & 0xFF;
                        int count = bb.get() & 0xFF;
                        if (count <= 0 || count > 10 || payloadLen < 3 + count * 8) break;
                        int[] ids = new int[count];
                        float[] xs = new float[count];
                        float[] ys = new float[count];
                        float[] ps = new float[count];
                        for (int i = 0; i < count; i++) {
                            ids[i] = bb.getShort() & 0xFFFF;
                            xs[i] = (bb.getShort() & 0xFFFF) / 65535.0f;
                            ys[i] = (bb.getShort() & 0xFFFF) / 65535.0f;
                            ps[i] = (bb.getShort() & 0xFFFF) / 65535.0f;
                        }
                        injector.injectTouch(
                                actionMasked, actionIndex, count, ids, xs, ys, ps,
                                encoder.getCurrentDisplayWidth(),
                                encoder.getCurrentDisplayHeight()
                        );
                        break;
                    }
                    case CTRL_KEY_EVENT: {
                        if (payloadLen < 5) break;
                        int action = bb.get() & 0xFF;
                        int keycode = bb.getShort() & 0xFFFF;
                        int meta = bb.getShort() & 0xFFFF;
                        injector.injectKey(action, keycode, meta);
                        break;
                    }
                    case CTRL_TEXT_INPUT: {
                        String text = new String(payload, StandardCharsets.UTF_8);
                        injector.injectText(text);
                        break;
                    }
                    case CTRL_SET_BITRATE: {
                        if (payloadLen < 4) break;
                        int bitrate = bb.getInt();
                        encoder.updateBitrate(bitrate);
                        break;
                    }
                    case CTRL_SET_STREAM_PROFILE: {
                        if (payloadLen < 10) break;
                        int w = bb.getShort() & 0xFFFF;
                        int h = bb.getShort() & 0xFFFF;
                        int fps = bb.get() & 0xFF;
                        int br = bb.getInt();
                        int tier = bb.get() & 0xFF;
                        encoder.updateProfile(w, h, fps, br, tier);
                        break;
                    }
                    case CTRL_REQUEST_KEYFRAME: {
                        encoder.requestKeyframe();
                        break;
                    }
                    case CTRL_SYSTEM_ACTION: {
                        if (payloadLen < 1) break;
                        int actionCode = bb.get() & 0xFF;
                        injector.performSystemAction(actionCode);
                        break;
                    }
                    case CTRL_SET_AUDIO_STATE: {
                        if (payloadLen < 2 || audioBridge == null) break;
                        boolean spkOn = (bb.get() & 0xFF) != 0;
                        boolean micOn = (bb.get() & 0xFF) != 0;
                        if (!audioStarted && (spkOn || micOn)) {
                            audioStarted = audioBridge.start(spkOn, micOn);
                        } else if (audioStarted) {
                            audioBridge.setAudioState(spkOn, micOn);
                        }
                        break;
                    }
                    default:
                        break;
                }
            }
        } catch (EOFException ignored) {
            // Normal disconnect
        } catch (Throwable t) {
            System.err.println("[RemotePhoneAgent] Session error: " + t);
        } finally {
            socketAlive[0] = false;
            cameraNotifier.setListener(null);
            encoder.stop();
            if (audioBridge != null) {
                audioBridge.stop();
            }
            try {
                injector.performSystemAction(2); // sleep & lock screen on disconnect
                System.err.println("[RemotePhoneAgent] Locked remote screen on disconnect");
            } catch (Throwable t) {
                System.err.println("[RemotePhoneAgent] Failed to lock screen on disconnect: " + t);
            }
            closeQuietly(client);
        }
    }

    private static void sendFrame(
            DataOutputStream out,
            Object lock,
            byte channel,
            byte msgType,
            byte flags,
            int seq,
            byte[] payload,
            int length
    ) throws IOException {
        synchronized (lock) {
            out.writeByte(PROTO_VERSION);
            out.writeByte(channel);
            out.writeByte(msgType);
            out.writeByte(flags);
            out.writeInt(seq);
            out.writeInt(length);
            if (length > 0) {
                out.write(payload, 0, length);
            }
            out.flush();
        }
    }

    private static void closeQuietly(LocalSocket s) {
        try {
            s.close();
        } catch (Throwable ignored) {
        }
    }
}
