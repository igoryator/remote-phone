package com.igoryator.remotephone.agent;

import android.media.MediaCodec;
import android.media.MediaFormat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Lightweight synchronous wrapper around Android's built-in c2.android.opus encoder & decoder.
 * Operates on 20 ms 48 kHz PCM_16BIT frames (960 samples/channel).
 */
public final class OpusMediaCodec {

    private static final String MIME_OPUS = "audio/opus";
    public static final int SAMPLE_RATE = 48_000;

    public static byte[] buildOpusHead(int channels, int sampleRate) {
        ByteBuffer bb = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN);
        bb.put((byte) 'O').put((byte) 'p').put((byte) 'u').put((byte) 's');
        bb.put((byte) 'H').put((byte) 'e').put((byte) 'a').put((byte) 'd');
        bb.put((byte) 1);               // version
        bb.put((byte) channels);        // channel count
        bb.putShort((short) 312);       // pre-skip (6.5ms @ 48kHz)
        bb.putInt(sampleRate);          // input sample rate
        bb.putShort((short) 0);         // output gain
        bb.put((byte) 0);               // channel mapping family 0
        return bb.array();
    }

    private static byte[] leLong(long v) {
        return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array();
    }

    public static final class Encoder {
        private final MediaCodec codec;
        private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        private byte[] outCopy = new byte[4096];

        public Encoder(int sampleRate, int channels, int bitrateBps) throws Exception {
            MediaCodec c = MediaCodec.createEncoderByType(MIME_OPUS);
            MediaFormat fmt = MediaFormat.createAudioFormat(MIME_OPUS, sampleRate, channels);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps);
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
            try {
                fmt.setInteger(MediaFormat.KEY_COMPLEXITY, 4);
            } catch (Throwable ignored) {
            }
            c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            c.start();
            this.codec = c;
        }

        public interface PacketConsumer {
            void onPacket(byte[] data, int length, long ptsUs);
        }

        public void encode(byte[] pcm, int length, long ptsUs, PacketConsumer consumer) {
            int inIdx = codec.dequeueInputBuffer(15_000);
            if (inIdx >= 0) {
                ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                if (inBuf != null) {
                    inBuf.clear();
                    int n = Math.min(length, inBuf.capacity());
                    inBuf.put(pcm, 0, n);
                    codec.queueInputBuffer(inIdx, 0, n, ptsUs, 0);
                }
            }

            // Drain all available output packets (wait briefly on first)
            int timeoutUs = 5_000;
            while (true) {
                int outIdx = codec.dequeueOutputBuffer(info, timeoutUs);
                timeoutUs = 0;
                if (outIdx >= 0) {
                    try {
                        ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                        boolean isConfig = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                        if (outBuf != null && info.size > 0 && !isConfig) {
                            int sz = info.size;
                            if (sz > outCopy.length) outCopy = new byte[sz * 2];
                            outBuf.position(info.offset);
                            outBuf.limit(info.offset + sz);
                            outBuf.get(outCopy, 0, sz);
                            consumer.onPacket(outCopy, sz, info.presentationTimeUs);
                        }
                    } finally {
                        codec.releaseOutputBuffer(outIdx, false);
                    }
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    continue;
                } else {
                    break;
                }
            }
        }

        public void release() {
            try { codec.stop(); } catch (Throwable ignored) {}
            try { codec.release(); } catch (Throwable ignored) {}
        }
    }

    public static final class Decoder {
        private final MediaCodec codec;
        private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        private byte[] outCopy = new byte[16384];

        public Decoder(int sampleRate, int channels) throws Exception {
            MediaCodec c = MediaCodec.createDecoderByType(MIME_OPUS);
            MediaFormat fmt = MediaFormat.createAudioFormat(MIME_OPUS, sampleRate, channels);
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(buildOpusHead(channels, sampleRate)));
            fmt.setByteBuffer("csd-1", ByteBuffer.wrap(leLong(6_500_000L)));
            fmt.setByteBuffer("csd-2", ByteBuffer.wrap(leLong(80_000_000L)));
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192);
            c.configure(fmt, null, null, 0);
            c.start();
            this.codec = c;
        }

        public interface PcmConsumer {
            void onPcm(byte[] pcm, int length);
        }

        public void decode(byte[] opus, int offset, int length, long ptsUs, PcmConsumer consumer) {
            int inIdx = codec.dequeueInputBuffer(15_000);
            if (inIdx >= 0) {
                ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                if (inBuf != null) {
                    inBuf.clear();
                    int n = Math.min(length, inBuf.capacity());
                    inBuf.put(opus, offset, n);
                    codec.queueInputBuffer(inIdx, 0, n, ptsUs, 0);
                }
            }

            int timeoutUs = 5_000;
            while (true) {
                int outIdx = codec.dequeueOutputBuffer(info, timeoutUs);
                timeoutUs = 0;
                if (outIdx >= 0) {
                    try {
                        ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                        if (outBuf != null && info.size > 0) {
                            int sz = info.size;
                            if (sz > outCopy.length) outCopy = new byte[sz * 2];
                            outBuf.position(info.offset);
                            outBuf.limit(info.offset + sz);
                            outBuf.get(outCopy, 0, sz);
                            consumer.onPcm(outCopy, sz);
                        }
                    } finally {
                        codec.releaseOutputBuffer(outIdx, false);
                    }
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    continue;
                } else {
                    break;
                }
            }
        }

        public void release() {
            try { codec.stop(); } catch (Throwable ignored) {}
            try { codec.release(); } catch (Throwable ignored) {}
        }
    }
}
