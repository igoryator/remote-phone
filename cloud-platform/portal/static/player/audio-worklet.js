/**
 * AudioWorklet processors for Remote Phone Browser Player:
 *  - rp-playback-processor: low-latency stereo jitter-buffered playback
 *  - rp-capture-processor:  mono microphone capture emitting 20 ms chunks
 */

class PlaybackProcessor extends AudioWorkletProcessor {
  constructor() {
    super();
    // Ring buffer capacity: 4800 stereo frames (~100 ms at 48 kHz)
    this.capacity = 4800;
    this.maxQueued = 3840; // ~80 ms cap to prevent A/V latency drift
    this.left = new Float32Array(this.capacity);
    this.right = new Float32Array(this.capacity);
    this.readIdx = 0;
    this.writeIdx = 0;
    this.available = 0;

    this.port.onmessage = (ev) => {
      const msg = ev.data;
      if (!msg) return;
      if (msg.type === "clear") {
        this.readIdx = 0;
        this.writeIdx = 0;
        this.available = 0;
        return;
      }
      if (msg.type === "pcm" && msg.left && msg.right) {
        const l = msg.left;
        const r = msg.right;
        const n = Math.min(l.length, r.length);
        // Drop oldest queued samples if buffer would exceed maxQueued
        if (this.available + n > this.maxQueued) {
          const drop = Math.min(this.available, this.available + n - this.maxQueued);
          this.readIdx = (this.readIdx + drop) % this.capacity;
          this.available -= drop;
        }
        for (let i = 0; i < n; i++) {
          if (this.available >= this.capacity) {
            this.readIdx = (this.readIdx + 1) % this.capacity;
            this.available--;
          }
          this.left[this.writeIdx] = l[i];
          this.right[this.writeIdx] = r[i];
          this.writeIdx = (this.writeIdx + 1) % this.capacity;
          this.available++;
        }
      }
    };
  }

  process(_inputs, outputs) {
    const out = outputs[0];
    if (!out || out.length === 0) return true;
    const outL = out[0];
    const outR = out.length > 1 ? out[1] : null;
    const frames = outL.length;

    for (let i = 0; i < frames; i++) {
      if (this.available > 0) {
        const sl = this.left[this.readIdx];
        const sr = this.right[this.readIdx];
        this.readIdx = (this.readIdx + 1) % this.capacity;
        this.available--;
        outL[i] = sl;
        if (outR) outR[i] = sr;
      } else {
        outL[i] = 0;
        if (outR) outR[i] = 0;
      }
    }
    return true;
  }
}

class CaptureProcessor extends AudioWorkletProcessor {
  constructor() {
    super();
    // Emit ~20 ms chunks at whatever native sampleRate the AudioContext uses
    this.chunkLen = Math.max(128, Math.round(sampleRate * 0.02));
    this.buf = new Float32Array(this.chunkLen);
    this.pos = 0;
  }

  process(inputs, outputs) {
    const out = outputs[0];
    if (out && out[0]) {
      out[0].fill(0);
    }
    const input = inputs[0];
    if (!input || input.length === 0 || !input[0]) return true;
    const ch0 = input[0];
    const ch1 = input.length > 1 ? input[1] : null;
    for (let i = 0; i < ch0.length; i++) {
      this.buf[this.pos++] = ch1 ? (ch0[i] + ch1[i]) * 0.5 : ch0[i];
      if (this.pos >= this.chunkLen) {
        const chunk = this.buf;
        this.port.postMessage({ type: "mic", samples: chunk, sampleRate }, [chunk.buffer]);
        this.buf = new Float32Array(this.chunkLen);
        this.pos = 0;
      }
    }
    return true;
  }
}

registerProcessor("rp-playback-processor", PlaybackProcessor);
registerProcessor("rp-capture-processor", CaptureProcessor);
