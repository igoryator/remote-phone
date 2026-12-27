package com.igoryator.remotephone.agent;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.SystemClock;

import java.lang.reflect.Method;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Bidirectional Android 14 AudioPolicy bridge for Redroid (no image rebuild):
 *  - Downlink: Captures all system playback audio via MIX_TYPE_PLAYERS loopback -> Opus 48kHz stereo.
 *  - Uplink:   Injects remote phone microphone audio via MIX_TYPE_RECORDERS loopback into all Redroid
 *              apps recording from MIC / VOICE_COMMUNICATION / DEFAULT / VOICE_RECOGNITION / CAMCORDER.
 */
public final class AudioBridge {

    public static final byte AUDIO_MSG_OPUS = 0x01;
    public static final byte AUDIO_MSG_PCM16 = 0x02;

    private static final int SAMPLE_RATE = 48_000;
    private static final int FRAME_SAMPLES = 960; // 20ms @ 48kHz
    private static final int STEREO_FRAME_BYTES = FRAME_SAMPLES * 2 * 2; // 3840 bytes
    private static final int SILENCE_THRESHOLD = 4;
    private static final int SILENCE_HOLD_FRAMES = 30; // ~600ms tail before DTX pause

    public interface DownlinkCallback {
        void onAudioDown(byte msgType, byte[] data, int length, long ptsUs);
    }

    private static final class UplinkPacket {
        final byte msgType;
        final long ptsUs;
        final byte[] data;

        UplinkPacket(byte msgType, long ptsUs, byte[] data) {
            this.msgType = msgType;
            this.ptsUs = ptsUs;
            this.data = data;
        }
    }

    private final Context systemContext;
    private final DownlinkCallback callback;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile boolean speakerEnabled = true;
    private volatile boolean micEnabled = false;

    private Object audioPolicy;
    private AudioManager audioManager;
    private AudioRecord speakerSink;
    private AudioTrack micSource;

    private Thread downlinkThread;
    private Thread uplinkThread;
    private final ArrayBlockingQueue<UplinkPacket> uplinkQueue = new ArrayBlockingQueue<>(8);

    public AudioBridge(Context systemContext, DownlinkCallback callback) {
        this.systemContext = systemContext;
        this.callback = callback;
    }

    public void setAudioState(boolean speakerOn, boolean micOn) {
        this.speakerEnabled = speakerOn;
        boolean prevMic = this.micEnabled;
        this.micEnabled = micOn;
        if (!micOn && prevMic) {
            uplinkQueue.clear();
            AudioTrack src = this.micSource;
            if (src != null) {
                try {
                    src.pause();
                    src.flush();
                } catch (Throwable ignored) {
                }
            }
        } else if (micOn && !prevMic) {
            AudioTrack src = this.micSource;
            if (src != null) {
                try {
                    src.play();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public boolean start(boolean initialSpeaker, boolean initialMic) {
        this.speakerEnabled = initialSpeaker;
        this.micEnabled = initialMic;
        if (!running.compareAndSet(false, true)) return true;

        try {
            registerLoopbackPolicy();
        } catch (Throwable t) {
            System.err.println("[AudioBridge] Failed to register AudioPolicy: " + t);
            t.printStackTrace(System.err);
            running.set(false);
            cleanupPolicy();
            return false;
        }

        downlinkThread = new Thread(this::downlinkLoop, "AudioDownlink");
        downlinkThread.start();

        uplinkThread = new Thread(this::uplinkLoop, "AudioUplink");
        uplinkThread.start();

        System.err.println("[AudioBridge] Started (speaker=" + initialSpeaker + ", mic=" + initialMic + ")");
        return true;
    }

    public void feedUplink(byte msgType, long ptsUs, byte[] payload, int offset, int length) {
        if (!running.get() || !micEnabled || length <= 0) return;
        byte[] copy = new byte[length];
        System.arraycopy(payload, offset, copy, 0, length);
        while (!uplinkQueue.offer(new UplinkPacket(msgType, ptsUs, copy))) {
            uplinkQueue.poll(); // drop oldest packet to keep mic latency ultra-low
        }
    }

    public void stop() {
        if (!running.compareAndSet(true, false)) return;
        uplinkQueue.clear();
        if (downlinkThread != null) {
            downlinkThread.interrupt();
            try { downlinkThread.join(1000); } catch (InterruptedException ignored) {}
            downlinkThread = null;
        }
        if (uplinkThread != null) {
            uplinkThread.interrupt();
            try { uplinkThread.join(1000); } catch (InterruptedException ignored) {}
            uplinkThread = null;
        }
        cleanupPolicy();
        System.err.println("[AudioBridge] Stopped");
    }

    private void registerLoopbackPolicy() throws Exception {
        audioManager = (AudioManager) systemContext.getSystemService(Context.AUDIO_SERVICE);

        Class<?> ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule");
        Class<?> ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
        Class<?> mixClass = Class.forName("android.media.audiopolicy.AudioMix");
        Class<?> mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix$Builder");
        Class<?> policyClass = Class.forName("android.media.audiopolicy.AudioPolicy");
        Class<?> policyBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");

        int ROUTE_FLAG_LOOP_BACK = mixClass.getField("ROUTE_FLAG_LOOP_BACK").getInt(null);
        int RULE_MATCH_USAGE = ruleClass.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null);
        int RULE_MATCH_CAPTURE = ruleClass.getField("RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET").getInt(null);
        Method addRule = ruleBuilderClass.getMethod("addRule", AudioAttributes.class, int.class);

        // 1. Player loopback mix (captures all Redroid output audio)
        Object playerRuleBuilder = ruleBuilderClass.getConstructor().newInstance();
        int[] usages = {
            AudioAttributes.USAGE_MEDIA,
            AudioAttributes.USAGE_GAME,
            AudioAttributes.USAGE_ALARM,
            AudioAttributes.USAGE_NOTIFICATION,
            AudioAttributes.USAGE_NOTIFICATION_RINGTONE,
            AudioAttributes.USAGE_NOTIFICATION_EVENT,
            AudioAttributes.USAGE_VOICE_COMMUNICATION,
            AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING,
            AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
            AudioAttributes.USAGE_ASSISTANCE_SONIFICATION,
            AudioAttributes.USAGE_ASSISTANT,
            AudioAttributes.USAGE_UNKNOWN,
        };
        for (int u : usages) {
            addRule.invoke(playerRuleBuilder, new AudioAttributes.Builder().setUsage(u).build(), RULE_MATCH_USAGE);
        }
        Object playerRule = ruleBuilderClass.getMethod("build").invoke(playerRuleBuilder);

        AudioFormat playFmt = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build();
        Object playerMixBuilder = mixBuilderClass.getConstructor(ruleClass).newInstance(playerRule);
        mixBuilderClass.getMethod("setFormat", AudioFormat.class).invoke(playerMixBuilder, playFmt);
        mixBuilderClass.getMethod("setRouteFlags", int.class).invoke(playerMixBuilder, ROUTE_FLAG_LOOP_BACK);
        Object playerMix = mixBuilderClass.getMethod("build").invoke(playerMixBuilder);

        // 2. Recorder loopback mix (injects real phone mic into Redroid recording apps)
        Object recRuleBuilder = ruleBuilderClass.getConstructor().newInstance();
        Method setInternalPreset = AudioAttributes.Builder.class.getMethod("setInternalCapturePreset", int.class);
        int[] presets = {
            MediaRecorder.AudioSource.DEFAULT,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.CAMCORDER,
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.VOICE_PERFORMANCE,
        };
        for (int p : presets) {
            AudioAttributes.Builder ab = new AudioAttributes.Builder();
            setInternalPreset.invoke(ab, p);
            addRule.invoke(recRuleBuilder, ab.build(), RULE_MATCH_CAPTURE);
        }
        Object recRule = ruleBuilderClass.getMethod("build").invoke(recRuleBuilder);

        AudioFormat recFmt = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build();
        Object recMixBuilder = mixBuilderClass.getConstructor(ruleClass).newInstance(recRule);
        mixBuilderClass.getMethod("setFormat", AudioFormat.class).invoke(recMixBuilder, recFmt);
        mixBuilderClass.getMethod("setRouteFlags", int.class).invoke(recMixBuilder, ROUTE_FLAG_LOOP_BACK);
        Object recMix = mixBuilderClass.getMethod("build").invoke(recMixBuilder);

        Object pb = policyBuilderClass.getConstructor(Context.class).newInstance(systemContext);
        Method addMix = policyBuilderClass.getMethod("addMix", mixClass);
        addMix.invoke(pb, playerMix);
        addMix.invoke(pb, recMix);
        audioPolicy = policyBuilderClass.getMethod("build").invoke(pb);

        int reg = (Integer) AudioManager.class.getMethod("registerAudioPolicy", policyClass)
                .invoke(audioManager, audioPolicy);
        if (reg != 0) {
            audioPolicy = null;
            throw new IllegalStateException("registerAudioPolicy failed with code " + reg);
        }

        speakerSink = (AudioRecord) policyClass.getMethod("createAudioRecordSink", mixClass)
                .invoke(audioPolicy, playerMix);
        micSource = (AudioTrack) policyClass.getMethod("createAudioTrackSource", mixClass)
                .invoke(audioPolicy, recMix);

        if (speakerSink == null || speakerSink.getState() != AudioRecord.STATE_INITIALIZED) {
            throw new IllegalStateException("speakerSink not initialized");
        }
        if (micSource == null || micSource.getState() != AudioTrack.STATE_INITIALIZED) {
            throw new IllegalStateException("micSource not initialized");
        }
    }

    private void downlinkLoop() {
        OpusMediaCodec.Encoder opusEnc = null;
        try {
            opusEnc = new OpusMediaCodec.Encoder(SAMPLE_RATE, 2, 96_000);
            System.err.println("[AudioBridge] Downlink Opus encoder ready (48kHz stereo 96kbps)");
        } catch (Throwable t) {
            System.err.println("[AudioBridge] Downlink Opus unavailable, using PCM16 fallback: " + t);
        }

        byte[] pcm = new byte[STEREO_FRAME_BYTES];
        int silentStreak = SILENCE_HOLD_FRAMES;

        try {
            speakerSink.startRecording();
            while (running.get()) {
                int readTotal = 0;
                while (readTotal < STEREO_FRAME_BYTES && running.get()) {
                    int n = speakerSink.read(pcm, readTotal, STEREO_FRAME_BYTES - readTotal,
                            AudioRecord.READ_BLOCKING);
                    if (n < 0) {
                        System.err.println("[AudioBridge] speakerSink.read error: " + n);
                        return;
                    }
                    readTotal += n;
                }
                if (!running.get() || !speakerEnabled) {
                    silentStreak = SILENCE_HOLD_FRAMES;
                    continue;
                }

                // Silence suppression (DTX): skip transmitting completely silent frames after 600ms tail
                if (isSilentPcm16(pcm, readTotal)) {
                    silentStreak++;
                    if (silentStreak > SILENCE_HOLD_FRAMES) {
                        continue;
                    }
                } else {
                    silentStreak = 0;
                }

                long ptsUs = SystemClock.elapsedRealtimeNanos() / 1000L;
                if (opusEnc != null) {
                    opusEnc.encode(pcm, readTotal, ptsUs, (data, len, outPts) ->
                            callback.onAudioDown(AUDIO_MSG_OPUS, data, len, outPts));
                } else {
                    callback.onAudioDown(AUDIO_MSG_PCM16, pcm, readTotal, ptsUs);
                }
            }
        } catch (Throwable t) {
            if (running.get()) {
                System.err.println("[AudioBridge] Downlink error: " + t);
            }
        } finally {
            try { speakerSink.stop(); } catch (Throwable ignored) {}
            if (opusEnc != null) opusEnc.release();
        }
    }

    private void uplinkLoop() {
        OpusMediaCodec.Decoder opusDec = null;
        try {
            opusDec = new OpusMediaCodec.Decoder(SAMPLE_RATE, 1);
            System.err.println("[AudioBridge] Uplink Opus decoder ready (48kHz mono -> stereo r_submix)");
        } catch (Throwable t) {
            System.err.println("[AudioBridge] Uplink Opus decoder unavailable, expecting PCM16: " + t);
        }

        byte[] stereoScratch = new byte[STEREO_FRAME_BYTES * 2];

        try {
            if (micEnabled) {
                micSource.play();
            }
            while (running.get()) {
                UplinkPacket pkt = uplinkQueue.poll(100, TimeUnit.MILLISECONDS);
                if (pkt == null || !micEnabled) continue;

                if (micSource.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                    micSource.play();
                }

                if (pkt.msgType == AUDIO_MSG_OPUS && opusDec != null) {
                    opusDec.decode(pkt.data, 0, pkt.data.length, pkt.ptsUs, (monoPcm, monoLen) -> {
                        int stereoLen = monoToStereoPcm16(monoPcm, monoLen, stereoScratch);
                        if (stereoLen > 0) {
                            micSource.write(stereoScratch, 0, stereoLen, AudioTrack.WRITE_BLOCKING);
                        }
                    });
                } else if (pkt.msgType == AUDIO_MSG_PCM16) {
                    int stereoLen = monoToStereoPcm16(pkt.data, pkt.data.length, stereoScratch);
                    if (stereoLen > 0) {
                        micSource.write(stereoScratch, 0, stereoLen, AudioTrack.WRITE_BLOCKING);
                    }
                }
            }
        } catch (InterruptedException ignored) {
        } catch (Throwable t) {
            if (running.get()) {
                System.err.println("[AudioBridge] Uplink error: " + t);
            }
        } finally {
            try { micSource.stop(); } catch (Throwable ignored) {}
            if (opusDec != null) opusDec.release();
        }
    }

    private static boolean isSilentPcm16(byte[] pcm, int len) {
        for (int i = 0; i + 1 < len; i += 4) { // sample every 2nd sample for speed
            int s = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
            if (s > SILENCE_THRESHOLD || s < -SILENCE_THRESHOLD) {
                return false;
            }
        }
        return true;
    }

    private static int monoToStereoPcm16(byte[] mono, int monoLen, byte[] stereoOut) {
        int samples = monoLen / 2;
        int outLen = samples * 4;
        if (outLen > stereoOut.length) {
            samples = stereoOut.length / 4;
            outLen = samples * 4;
        }
        for (int i = 0; i < samples; i++) {
            byte lo = mono[i * 2];
            byte hi = mono[i * 2 + 1];
            int dst = i * 4;
            stereoOut[dst] = lo;
            stereoOut[dst + 1] = hi;
            stereoOut[dst + 2] = lo;
            stereoOut[dst + 3] = hi;
        }
        return outLen;
    }

    private void cleanupPolicy() {
        if (speakerSink != null) {
            try { speakerSink.release(); } catch (Throwable ignored) {}
            speakerSink = null;
        }
        if (micSource != null) {
            try { micSource.release(); } catch (Throwable ignored) {}
            micSource = null;
        }
        if (audioPolicy != null && audioManager != null) {
            try {
                Class<?> policyClass = Class.forName("android.media.audiopolicy.AudioPolicy");
                AudioManager.class.getMethod("unregisterAudioPolicy", policyClass)
                        .invoke(audioManager, audioPolicy);
            } catch (Throwable ignored) {
            }
            audioPolicy = null;
        }
    }
}
