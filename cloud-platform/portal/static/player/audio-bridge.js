/**
 * Bidirectional Browser Audio Bridge (48 kHz Opus / PCM16 fallback).
 *
 * - Downlink (CH_AUDIO_DOWN): decodes Opus (WebCodecs AudioDecoder) or PCM16
 *   into a low-latency AudioWorklet stereo ring buffer.
 * - Uplink (CH_AUDIO_UP): captures mono mic via getUserMedia + AudioWorklet,
 *   applies adaptive voice AGC + soft limiter, and encodes as Opus 48 kbps
 *   (WebCodecs AudioEncoder) OR automatically falls back to raw 48 kHz mono
 *   PCM16 (AUDIO_PCM_FRAME) which device-agent AudioBridge.java accepts natively.
 */

import { AUDIO_OPUS_FRAME, AUDIO_PCM_FRAME } from "./protocol.js";

const TARGET_SR = 48000;
const FRAME_SAMPLES_48K = 960; // 20 ms at 48 kHz

function resampleLinear(src, srcRate, dstRate) {
  if (srcRate === dstRate || src.length === 0) return src;
  const dstLen = Math.max(1, Math.round((src.length * dstRate) / srcRate));
  const dst = new Float32Array(dstLen);
  const ratio = (src.length - 1) / Math.max(1, dstLen - 1);
  for (let i = 0; i < dstLen; i++) {
    const pos = i * ratio;
    const idx = Math.floor(pos);
    const frac = pos - idx;
    const a = src[idx];
    const b = idx + 1 < src.length ? src[idx + 1] : a;
    dst[i] = a + (b - a) * frac;
  }
  return dst;
}

export class BrowserAudioBridge {
  constructor(onSendUplink, onStatusChange) {
    this.onSendUplink = onSendUplink; // (msgType, ptsUs, bytes) => void
    this.onStatusChange = onStatusChange;

    this.ctx = null;
    this.workletLoaded = false;
    this.playbackNode = null;
    this.decoder = null;
    this.decoderSupported = false;

    this.speakerEnabled = true;
    this.micEnabled = false;

    // Mic capture state
    this.micStream = null;
    this.micSource = null;
    this.captureNode = null;
    this.micMuteSink = null;
    this.encoder = null;
    this.useOpusUplink = false;
    this.micAccum = new Float32Array(0);
    this.micPtsUs = 0;
    this.micAgcGain = 1.6;
    this.micModeLabel = "Off";
    this.speakerModeLabel = "Standby";
  }

  async ensureContext() {
    if (!this.ctx) {
      const AC = window.AudioContext || window.webkitAudioContext;
      if (!AC) return false;
      this.ctx = new AC({ sampleRate: TARGET_SR, latencyHint: "interactive" });
    }
    if (this.ctx.state === "suspended") {
      try {
        await this.ctx.resume();
      } catch (_) {
        return false;
      }
    }
    if (!this.workletLoaded && this.ctx.audioWorklet) {
      try {
        await this.ctx.audioWorklet.addModule("/static/player/audio-worklet.js");
        this.workletLoaded = true;
      } catch (e) {
        console.warn("[AudioBridge] Failed to load AudioWorklet:", e);
        return false;
      }
    }
    if (!this.playbackNode && this.workletLoaded) {
      this.playbackNode = new AudioWorkletNode(this.ctx, "rp-playback-processor", {
        numberOfInputs: 0,
        numberOfOutputs: 1,
        outputChannelCount: [2],
      });
      this.playbackNode.connect(this.ctx.destination);
    }
    return this.ctx.state === "running";
  }

  async initDownlink() {
    if (this.decoder) return;
    if (typeof window.AudioDecoder !== "function" || typeof window.EncodedAudioChunk !== "function") {
      this.decoderSupported = false;
      this.speakerModeLabel = "No Opus decoder";
      this.onStatusChange?.();
      return;
    }
    try {
      const sup = await AudioDecoder.isConfigSupported({
        codec: "opus",
        sampleRate: TARGET_SR,
        numberOfChannels: 2,
      });
      this.decoderSupported = !!sup.supported;
    } catch (_) {
      this.decoderSupported = false;
    }
    if (!this.decoderSupported) {
      this.speakerModeLabel = "Opus unsupported";
      this.onStatusChange?.();
      return;
    }

    this.decoder = new AudioDecoder({
      output: (audioData) => {
        try {
          if (!this.speakerEnabled || !this.playbackNode || !this.ctx || this.ctx.state !== "running") {
            return;
          }
          const frames = audioData.numberOfFrames;
          const ch = audioData.numberOfChannels;
          const fmt = audioData.format || "";
          let left, right;

          if (fmt.endsWith("-planar")) {
            left = new Float32Array(frames);
            audioData.copyTo(left, { planeIndex: 0, format: "f32-planar" });
            if (ch >= 2) {
              right = new Float32Array(frames);
              audioData.copyTo(right, { planeIndex: 1, format: "f32-planar" });
            } else {
              right = left;
            }
          } else {
            const inter = new Float32Array(frames * ch);
            audioData.copyTo(inter, { planeIndex: 0, format: "f32" });
            left = new Float32Array(frames);
            right = new Float32Array(frames);
            for (let i = 0; i < frames; i++) {
              left[i] = inter[i * ch];
              right[i] = ch >= 2 ? inter[i * ch + 1] : left[i];
            }
          }

          if (this.ctx.sampleRate !== audioData.sampleRate) {
            left = resampleLinear(left, audioData.sampleRate, this.ctx.sampleRate);
            right = resampleLinear(right, audioData.sampleRate, this.ctx.sampleRate);
          }

          this.playbackNode.port.postMessage(
            { type: "pcm", left, right },
            left === right ? [left.buffer] : [left.buffer, right.buffer]
          );
        } catch (e) {
          console.warn("[AudioBridge] AudioData copy error:", e);
        } finally {
          audioData.close();
        }
      },
      error: (err) => {
        console.warn("[AudioBridge] AudioDecoder error:", err);
        this.closeDecoder();
      },
    });

    this.decoder.configure({
      codec: "opus",
      sampleRate: TARGET_SR,
      numberOfChannels: 2,
    });
    this.speakerModeLabel = "Opus 48k";
    this.onStatusChange?.();
  }

  async unlockFromGesture() {
    const ok = await this.ensureContext();
    if (ok && this.speakerEnabled) {
      await this.initDownlink();
    }
    return ok;
  }

  isContextRunning() {
    return !!(this.ctx && this.ctx.state === "running");
  }

  feedDownlink(msgType, ptsUs, data) {
    if (!this.speakerEnabled || !data || data.byteLength === 0) return;
    if (!this.ctx || this.ctx.state !== "running" || !this.playbackNode) return;

    if (msgType === AUDIO_OPUS_FRAME) {
      if (!this.decoder) {
        if (this.decoderSupported) this.initDownlink();
        return;
      }
      if (this.decoder.state !== "configured") return;
      if (this.decoder.decodeQueueSize > 8) return; // keep latency bounded
      try {
        this.decoder.decode(
          new EncodedAudioChunk({
            type: "key",
            timestamp: ptsUs,
            data,
          })
        );
      } catch (e) {
        console.warn("[AudioBridge] Opus decode failed:", e);
      }
    } else if (msgType === AUDIO_PCM_FRAME) {
      const samplePairs = Math.floor(data.byteLength / 4);
      if (samplePairs <= 0) return;
      const dv = new DataView(data.buffer, data.byteOffset, data.byteLength);
      let left = new Float32Array(samplePairs);
      let right = new Float32Array(samplePairs);
      for (let i = 0; i < samplePairs; i++) {
        left[i] = dv.getInt16(i * 4, true) / 32768.0;
        right[i] = dv.getInt16(i * 4 + 2, true) / 32768.0;
      }
      if (this.ctx.sampleRate !== TARGET_SR) {
        left = resampleLinear(left, TARGET_SR, this.ctx.sampleRate);
        right = resampleLinear(right, TARGET_SR, this.ctx.sampleRate);
      }
      this.playbackNode.port.postMessage({ type: "pcm", left, right }, [left.buffer, right.buffer]);
    }
  }

  async setSpeakerEnabled(enabled) {
    this.speakerEnabled = !!enabled;
    if (this.speakerEnabled) {
      await this.unlockFromGesture();
    } else if (this.playbackNode) {
      this.playbackNode.port.postMessage({ type: "clear" });
    }
    this.onStatusChange?.();
  }

  async setMicEnabled(enabled) {
    if (enabled === this.micEnabled) return true;
    if (!enabled) {
      this.stopMic();
      return true;
    }

    const ok = await this.ensureContext();
    if (!ok) {
      throw new Error("Audio context blocked — tap screen first");
    }
    if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
      throw new Error("Browser microphone API requires HTTPS");
    }

    this.micStream = await navigator.mediaDevices.getUserMedia({
      audio: {
        echoCancellation: true,
        noiseSuppression: true,
        autoGainControl: true,
        channelCount: { ideal: 1 },
        sampleRate: { ideal: TARGET_SR },
      },
      video: false,
    });

    // Prefer Opus WebCodecs AudioEncoder; fall back cleanly to 48 kHz mono PCM16
    this.useOpusUplink = false;
    if (typeof window.AudioEncoder === "function" && typeof window.AudioData === "function") {
      try {
        const cfg = {
          codec: "opus",
          sampleRate: TARGET_SR,
          numberOfChannels: 1,
          bitrate: 48000,
          opus: { application: "voip", frameDuration: 20000 },
        };
        const sup = await AudioEncoder.isConfigSupported(cfg);
        if (sup.supported) {
          this.encoder = new AudioEncoder({
            output: (chunk) => {
              const bytes = new Uint8Array(chunk.byteLength);
              chunk.copyTo(bytes);
              this.onSendUplink?.(AUDIO_OPUS_FRAME, chunk.timestamp, bytes);
            },
            error: (err) => {
              console.warn("[AudioBridge] AudioEncoder error, falling back to PCM16:", err);
              this.useOpusUplink = false;
              this.micModeLabel = "PCM16";
              this.onStatusChange?.();
            },
          });
          this.encoder.configure(cfg);
          this.useOpusUplink = true;
        }
      } catch (e) {
        console.warn("[AudioBridge] Opus AudioEncoder unavailable, using PCM16 fallback:", e);
      }
    }

    this.micSource = this.ctx.createMediaStreamSource(this.micStream);
    this.captureNode = new AudioWorkletNode(this.ctx, "rp-capture-processor", {
      numberOfInputs: 1,
      numberOfOutputs: 1,
      outputChannelCount: [1],
    });
    // Connect through a zero-gain sink so capture graph stays active without local echo
    this.micMuteSink = this.ctx.createGain();
    this.micMuteSink.gain.value = 0;
    this.micSource.connect(this.captureNode);
    this.captureNode.connect(this.micMuteSink);
    this.micMuteSink.connect(this.ctx.destination);

    this.micAccum = new Float32Array(0);
    this.micPtsUs = Math.round(performance.now() * 1000);
    this.micAgcGain = 1.6;
    this.micEnabled = true;
    this.micModeLabel = this.useOpusUplink ? "Opus" : "PCM16";

    this.captureNode.port.onmessage = (ev) => {
      if (!this.micEnabled || !ev.data || ev.data.type !== "mic") return;
      const raw = ev.data.samples;
      const sr = ev.data.sampleRate || this.ctx.sampleRate;
      const mono48 = sr === TARGET_SR ? raw : resampleLinear(raw, sr, TARGET_SR);

      const merged = new Float32Array(this.micAccum.length + mono48.length);
      merged.set(this.micAccum, 0);
      merged.set(mono48, this.micAccum.length);

      let offset = 0;
      while (offset + FRAME_SAMPLES_48K <= merged.length) {
        const frame = merged.subarray(offset, offset + FRAME_SAMPLES_48K);
        this._processAndSendMicFrame(frame);
        offset += FRAME_SAMPLES_48K;
      }
      this.micAccum = merged.slice(offset);
    };

    this.onStatusChange?.();
    return true;
  }

  _processAndSendMicFrame(frame) {
    // Adaptive soft voice AGC + tanh limiter (mirrors Android client)
    let sumSq = 0;
    for (let i = 0; i < frame.length; i++) sumSq += frame[i] * frame[i];
    const rms = Math.sqrt(sumSq / frame.length);
    if (rms > 0.004) {
      const desired = Math.max(1.0, Math.min(4.0, 0.16 / rms));
      const alpha = desired < this.micAgcGain ? 0.3 : 0.08;
      this.micAgcGain += (desired - this.micAgcGain) * alpha;
    }

    const processed = new Float32Array(frame.length);
    for (let i = 0; i < frame.length; i++) {
      processed[i] = Math.tanh(frame[i] * this.micAgcGain);
    }

    const pts = this.micPtsUs;
    this.micPtsUs += 20000;

    if (this.useOpusUplink && this.encoder && this.encoder.state === "configured") {
      try {
        const audioData = new AudioData({
          format: "f32",
          sampleRate: TARGET_SR,
          numberOfFrames: processed.length,
          numberOfChannels: 1,
          timestamp: pts,
          data: processed,
        });
        this.encoder.encode(audioData);
        audioData.close();
        return;
      } catch (e) {
        console.warn("[AudioBridge] Opus encode error, switching to PCM16:", e);
        this.useOpusUplink = false;
        this.micModeLabel = "PCM16";
        this.onStatusChange?.();
      }
    }

    // Fallback: 16-bit LE mono PCM (CH_AUDIO_UP / AUDIO_PCM_FRAME)
    const pcmBytes = new Uint8Array(processed.length * 2);
    const dv = new DataView(pcmBytes.buffer);
    for (let i = 0; i < processed.length; i++) {
      const s = Math.max(-1, Math.min(1, processed[i]));
      dv.setInt16(i * 2, Math.round(s * 32767), true);
    }
    this.onSendUplink?.(AUDIO_PCM_FRAME, pts, pcmBytes);
  }

  stopMic() {
    this.micEnabled = false;
    this.micModeLabel = "Off";
    if (this.captureNode) {
      try { this.captureNode.port.onmessage = null; this.captureNode.disconnect(); } catch (_) {}
      this.captureNode = null;
    }
    if (this.micSource) {
      try { this.micSource.disconnect(); } catch (_) {}
      this.micSource = null;
    }
    if (this.micMuteSink) {
      try { this.micMuteSink.disconnect(); } catch (_) {}
      this.micMuteSink = null;
    }
    if (this.micStream) {
      for (const t of this.micStream.getTracks()) {
        try { t.stop(); } catch (_) {}
      }
      this.micStream = null;
    }
    if (this.encoder) {
      try { if (this.encoder.state !== "closed") this.encoder.close(); } catch (_) {}
      this.encoder = null;
    }
    this.micAccum = new Float32Array(0);
    this.onStatusChange?.();
  }

  closeDecoder() {
    if (this.decoder) {
      try { if (this.decoder.state !== "closed") this.decoder.close(); } catch (_) {}
      this.decoder = null;
    }
  }

  close() {
    this.stopMic();
    this.closeDecoder();
    if (this.playbackNode) {
      try { this.playbackNode.disconnect(); } catch (_) {}
      this.playbackNode = null;
    }
    if (this.ctx) {
      try { this.ctx.close(); } catch (_) {}
      this.ctx = null;
    }
    this.workletLoaded = false;
  }
}
