/**
 * Hardware-accelerated H.264 Annex-B decoder using Browser WebCodecs VideoDecoder.
 * Parses SPS profile/level, prepends cached SPS+PPS to every IDR keyframe,
 * handles ABR resolution switches cleanly, and draws onto a <canvas>.
 */

import { VIDEO_FLAG_CONFIG, VIDEO_FLAG_KEYFRAME } from "./protocol.js";

function hex2(b) {
  return (b & 0xff).toString(16).padStart(2, "0").toUpperCase();
}

/** Extract `avc1.PPCCLL` codec string from Annex-B SPS NAL unit (type 7). */
function extractAvcCodecFromAnnexB(bytes) {
  for (let i = 0; i < bytes.length - 6; i++) {
    let startLen = 0;
    if (bytes[i] === 0 && bytes[i + 1] === 0 && bytes[i + 2] === 1) {
      startLen = 3;
    } else if (bytes[i] === 0 && bytes[i + 1] === 0 && bytes[i + 2] === 0 && bytes[i + 3] === 1) {
      startLen = 4;
    }
    if (startLen > 0) {
      const nalIdx = i + startLen;
      if (nalIdx + 3 < bytes.length && (bytes[nalIdx] & 0x1f) === 7) {
        const profile = hex2(bytes[nalIdx + 1]);
        const compat = hex2(bytes[nalIdx + 2]);
        const level = hex2(bytes[nalIdx + 3]);
        return `avc1.${profile}${compat}${level}`;
      }
    }
  }
  return "avc1.42E028";
}

function concatBytes(a, b) {
  const out = new Uint8Array(a.byteLength + b.byteLength);
  out.set(a, 0);
  out.set(b, a.byteLength);
  return out;
}

export class WebVideoDecoder {
  constructor(canvas, onNeedKeyframe, onFirstFrame) {
    this.canvas = canvas;
    this.ctx = canvas.getContext("2d", { alpha: false, desynchronized: true });
    this.onNeedKeyframe = onNeedKeyframe;
    this.onFirstFrame = onFirstFrame;

    this.decoder = null;
    this.csd = null;
    this.codecStr = "avc1.42E028";
    this.waitingForKey = true;
    this.hasRenderedFrame = false;
    this.decodedTimestamps = [];
    this.droppedFrames = 0;
    this.lastWidth = 0;
    this.lastHeight = 0;
  }

  static isSupported() {
    return typeof window.VideoDecoder === "function" && typeof window.EncodedVideoChunk === "function";
  }

  _ensureConfigured(codecStr) {
    if (this.decoder && this.decoder.state === "configured" && this.codecStr === codecStr) {
      return;
    }
    this.closeDecoder();
    this.codecStr = codecStr;
    this.waitingForKey = true;

    this.decoder = new VideoDecoder({
      output: (frame) => {
        try {
          const w = frame.displayWidth || frame.codedWidth;
          const h = frame.displayHeight || frame.codedHeight;
          if (w > 0 && h > 0 && (this.canvas.width !== w || this.canvas.height !== h)) {
            this.canvas.width = w;
            this.canvas.height = h;
            this.lastWidth = w;
            this.lastHeight = h;
          }
          this.ctx.drawImage(frame, 0, 0, this.canvas.width, this.canvas.height);
          if (!this.hasRenderedFrame) {
            this.hasRenderedFrame = true;
            this.onFirstFrame?.(w, h);
          }
          const now = performance.now();
          this.decodedTimestamps.push(now);
          while (this.decodedTimestamps.length > 0 && now - this.decodedTimestamps[0] > 1000) {
            this.decodedTimestamps.shift();
          }
        } finally {
          frame.close();
        }
      },
      error: (err) => {
        console.warn("[WebVideoDecoder] decode error:", err);
        this.waitingForKey = true;
        this.closeDecoder();
        this.onNeedKeyframe?.();
      },
    });

    // Omitting `description` tells WebCodecs to expect Annex-B stream with SPS/PPS on keyframes.
    this.decoder.configure({
      codec: codecStr,
      optimizeForLatency: true,
      hardwareAcceleration: "prefer-hardware",
    });
  }

  feed(nal, ptsUs, flags) {
    if (!WebVideoDecoder.isSupported() || !nal || nal.byteLength === 0) return;

    const isConfig = (flags & VIDEO_FLAG_CONFIG) !== 0;
    const isKey = (flags & VIDEO_FLAG_KEYFRAME) !== 0;

    if (isConfig) {
      this.csd = new Uint8Array(nal);
      const codec = extractAvcCodecFromAnnexB(this.csd);
      this._ensureConfigured(codec);
      this.waitingForKey = true;
      return;
    }

    if (!this.decoder || this.decoder.state !== "configured") {
      if (this.csd) {
        this._ensureConfigured(extractAvcCodecFromAnnexB(this.csd));
      } else {
        this.onNeedKeyframe?.();
        return;
      }
    }

    if (this.waitingForKey) {
      if (!isKey) {
        this.droppedFrames++;
        return;
      }
      this.waitingForKey = false;
    }

    // Drop delta frames if decoder queue builds up to keep browser latency ultra-low
    if (!isKey && this.decoder.decodeQueueSize > 3) {
      this.droppedFrames++;
      this.waitingForKey = true;
      this.onNeedKeyframe?.();
      return;
    }

    const chunkData = isKey && this.csd ? concatBytes(this.csd, nal) : nal;
    try {
      this.decoder.decode(
        new EncodedVideoChunk({
          type: isKey ? "key" : "delta",
          timestamp: ptsUs,
          data: chunkData,
        })
      );
    } catch (e) {
      console.warn("[WebVideoDecoder] decode throw:", e);
      this.waitingForKey = true;
      this.onNeedKeyframe?.();
    }
  }

  getDecodeFps() {
    const now = performance.now();
    while (this.decodedTimestamps.length > 0 && now - this.decodedTimestamps[0] > 1000) {
      this.decodedTimestamps.shift();
    }
    return this.decodedTimestamps.length;
  }

  consumeDroppedFrames() {
    const d = this.droppedFrames;
    this.droppedFrames = 0;
    return d;
  }

  reset() {
    this.waitingForKey = true;
    this.hasRenderedFrame = false;
    this.closeDecoder();
  }

  closeDecoder() {
    if (this.decoder) {
      try {
        if (this.decoder.state !== "closed") this.decoder.close();
      } catch (_) {}
      this.decoder = null;
    }
  }
}
