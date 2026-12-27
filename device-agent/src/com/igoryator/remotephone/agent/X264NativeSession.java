package com.igoryator.remotephone.agent;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;

/**
 * Manages the static ARM64 NEON libx264 helper binary (/data/local/tmp/remote-x264-enc)
 * with zero-copy shared-memory framebuffer handoff (/data/local/tmp/rp_fb.shm).
 */
public final class X264NativeSession {

    public static final String BIN_PATH = "/data/local/tmp/remote-x264-enc";
    private static final String SHM_PATH = "/data/local/tmp/rp_fb.shm";
    private static final int SHM_SIZE = 16 * 1024 * 1024;

    private static final int CMD_RECONFIG = 1;
    private static final int CMD_ENCODE_FRAME = 2;
    private static final int CMD_SET_BITRATE = 3;
    private static final int CMD_FORCE_IDR = 4;
    private static final int CMD_QUIT = 5;

    public static final class EncodedPacket {
        public final int flags;
        public final long ptsUs;
        public final byte[] data;
        public final int length;

        public EncodedPacket(int flags, long ptsUs, byte[] data, int length) {
            this.flags = flags;
            this.ptsUs = ptsUs;
            this.data = data;
            this.length = length;
        }
    }

    private final Process process;
    private final DataOutputStream stdin;
    private final DataInputStream stdout;
    private final RandomAccessFile shmFile;
    private final MappedByteBuffer shmBuf;
    private byte[] readBuf = new byte[512 * 1024];

    public static boolean isAvailable() {
        File f = new File(BIN_PATH);
        return f.exists() && f.canExecute();
    }

    public X264NativeSession() throws IOException {
        File shm = new File(SHM_PATH);
        shmFile = new RandomAccessFile(shm, "rw");
        shmFile.setLength(SHM_SIZE);
        shmBuf = shmFile.getChannel().map(FileChannel.MapMode.READ_WRITE, 0, SHM_SIZE);

        ProcessBuilder pb = new ProcessBuilder(BIN_PATH, SHM_PATH);
        process = pb.start();

        // Drain stderr so helper logs appear cleanly in agent stderr and never block
        Thread errDrain = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(process.getErrorStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    System.err.println(line);
                }
            } catch (Throwable ignored) {
            }
        }, "X264Stderr");
        errDrain.setDaemon(true);
        errDrain.start();

        stdin = new DataOutputStream(new BufferedOutputStream(process.getOutputStream(), 4096));
        stdout = new DataInputStream(new BufferedInputStream(process.getInputStream(), 512 * 1024));
    }

    public EncodedPacket reconfig(int width, int height, int fps, int bitrateBps) throws IOException {
        int bitrateKbps = Math.max(150, bitrateBps / 1000);
        stdin.writeByte(CMD_RECONFIG);
        stdin.writeShort(width);
        stdin.writeShort(height);
        stdin.writeByte(fps);
        stdin.writeInt(bitrateKbps);
        stdin.flush();
        // Expect immediate CSD (SPS+PPS) packet
        return readPacket();
    }

    public void setBitrate(int bitrateBps) throws IOException {
        int bitrateKbps = Math.max(150, bitrateBps / 1000);
        stdin.writeByte(CMD_SET_BITRATE);
        stdin.writeInt(bitrateKbps);
        stdin.flush();
    }

    public void requestKeyframe() throws IOException {
        stdin.writeByte(CMD_FORCE_IDR);
        stdin.flush();
    }

    public void copyPlaneToShm(ByteBuffer planeBuffer) {
        int len = planeBuffer.remaining();
        if (len > SHM_SIZE) {
            throw new IllegalArgumentException("Frame too large for SHM: " + len);
        }
        shmBuf.position(0);
        shmBuf.put(planeBuffer);
    }

    public EncodedPacket encodeFromShm(int rowStride, long ptsUs, boolean forceIdr) throws IOException {
        stdin.writeByte(CMD_ENCODE_FRAME);
        stdin.writeInt(rowStride);
        stdin.writeLong(ptsUs);
        stdin.writeByte(forceIdr ? 1 : 0);
        stdin.flush();
        return readPacket();
    }

    private EncodedPacket readPacket() throws IOException {
        int flags = stdout.readUnsignedByte();
        long ptsUs = stdout.readLong();
        int len = stdout.readInt();
        if (len < 0 || len > 4 * 1024 * 1024) {
            throw new IOException("Invalid encoded packet length from x264: " + len);
        }
        if (len > readBuf.length) {
            readBuf = new byte[Math.max(len, readBuf.length * 2)];
        }
        if (len > 0) {
            stdout.readFully(readBuf, 0, len);
        }
        return new EncodedPacket(flags, ptsUs, readBuf, len);
    }

    public void close() {
        try {
            stdin.writeByte(CMD_QUIT);
            stdin.flush();
        } catch (Throwable ignored) {
        }
        try {
            stdin.close();
        } catch (Throwable ignored) {
        }
        try {
            stdout.close();
        } catch (Throwable ignored) {
        }
        try {
            process.destroy();
        } catch (Throwable ignored) {
        }
        try {
            shmFile.close();
        } catch (Throwable ignored) {
        }
    }
}
