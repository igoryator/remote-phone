/**
 * On-demand Browser Camera Passthrough (Rear & Front -> CH_CAMERA_UP MJPEG).
 *
 * Opens getUserMedia ONLY when the cloud phone's External Camera HAL sends
 * CTRL_CAMERA_REQUEST(active=1), and stops all camera tracks immediately on
 * active=0 or disconnect.
 *
 * Hardened for Firefox (Desktop & Android), Chrome, and Safari:
 *  - Keeps the hidden <video> element attached to document.body (1x1, opacity 0)
 *    so Firefox/Safari never throttle or reject playback of detached media elements.
 *  - Waits for camera hardware release between rapid Rear<->Front switches and
 *    retries transient NotReadableError/AbortError.
 *  - Never re-prompts on NotAllowedError; uses a progressive constraint ladder
 *    for OverconstrainedError / desktop webcams.
 *  - Auto-compensates mobile portrait capture for Android External Camera HAL
 *    sensor orientation (90 deg Back / 270 deg Front).
 */

function sleep(ms) {
  return new Promise((r) => setTimeout(r, ms));
}

export class BrowserCameraStreamer {
  constructor(onSendFrame, onStateChange, getBufferedAmount = () => 0) {
    this.onSendFrame = onSendFrame; // (facing, width, height, ptsUs, jpegBytes) => void
    this.onStateChange = onStateChange;
    this.getBufferedAmount = getBufferedAmount;

    this.active = false;
    this.facing = 0; // 0 = BACK, 1 = FRONT
    this.targetWidth = 1280;
    this.targetHeight = 720;
    this.targetFps = 20;
    this.jpegQuality = 0.52;
    this.lastFrameBytes = 0;
    this.extraRotDeg = 0;
    this.lastError = "";
    this.framesSent = 0;

    this.stream = null;
    this.video = document.createElement("video");
    this.video.playsInline = true;
    this.video.muted = true;
    this.video.defaultMuted = true;
    this.video.autoplay = true;
    this.video.setAttribute("playsinline", "");
    this.video.setAttribute("muted", "");
    this.video.setAttribute("autoplay", "");
    Object.assign(this.video.style, {
      position: "fixed",
      top: "0",
      left: "0",
      width: "1px",
      height: "1px",
      opacity: "0.001",
      pointerEvents: "none",
      zIndex: "-1",
    });
    document.body.appendChild(this.video);

    this.canvas = document.createElement("canvas");
    this.canvas.width = 1280;
    this.canvas.height = 720;
    this.ctx = this.canvas.getContext("2d", { alpha: false });

    this._gen = 0;
    this._timer = null;
    this._encoding = false;
    this._lastStopMs = 0;
  }

  rotate90() {
    this.extraRotDeg = (this.extraRotDeg + 90) % 360;
    this.onStateChange?.(this.getState());
  }

  getState() {
    return {
      active: this.active,
      facing: this.facing,
      extraRotDeg: this.extraRotDeg,
      framesSent: this.framesSent,
      lastFrameKB: Math.round(this.lastFrameBytes / 1024),
      jpegQuality: Math.round(this.jpegQuality * 100),
      error: this.lastError,
    };
  }

  async _acquireStream(facingMode, gen) {
    const attempts = [
      {
        video: {
          facingMode: { ideal: facingMode },
          width: { ideal: 1280 },
          height: { ideal: 720 },
          frameRate: { ideal: 30 },
        },
        audio: false,
      },
      { video: { facingMode: { ideal: facingMode } }, audio: false },
      { video: true, audio: false },
    ];

    let lastErr = null;
    for (let i = 0; i < attempts.length; i++) {
      // Retry up to 2 times for transient hardware-busy errors during camera switching
      for (let retry = 0; retry < 3; retry++) {
        if (gen !== this._gen) return null;
        try {
          return await navigator.mediaDevices.getUserMedia(attempts[i]);
        } catch (err) {
          lastErr = err;
          const name = err?.name || "";
          if (name === "NotAllowedError" || name === "PermissionDeniedError" || name === "SecurityError") {
            throw err;
          }
          if (name === "NotReadableError" || name === "AbortError") {
            if (retry < 2) {
              await sleep(350);
              continue;
            }
          }
          // Fall through to simpler constraints
          break;
        }
      }
    }
    throw lastErr || new Error("Unable to open camera");
  }

  async _attachAndPlay(stream, gen) {
    this.video.srcObject = stream;
    if (this.video.readyState < 1) {
      await new Promise((resolve) => {
        let done = false;
        const finish = () => {
          if (done) return;
          done = true;
          this.video.removeEventListener("loadedmetadata", finish);
          resolve();
        };
        this.video.addEventListener("loadedmetadata", finish, { once: true });
        setTimeout(finish, 2000);
      });
    }
    if (gen !== this._gen) return;

    try {
      await this.video.play();
    } catch (err) {
      if (gen !== this._gen) return;
      // Retry once after brief yield on Firefox AbortError
      if (err?.name === "AbortError") {
        await sleep(120);
        if (gen !== this._gen) return;
        await this.video.play();
      } else {
        throw err;
      }
    }
  }

  async handleCameraRequest({ facing, active, fps }) {
    if (!active) {
      this.stop();
      return;
    }

    const gen = ++this._gen;
    const hadStream = !!this.stream;
    this._stopInternal(false);

    this.facing = facing === 1 ? 1 : 0;
    this.targetWidth = 1280;
    this.targetHeight = 720;
    this.targetFps = Math.max(10, Math.min(20, fps || 20));
    this.jpegQuality = 0.52;
    this.lastFrameBytes = 0;
    this.lastError = "";
    this.framesSent = 0;

    if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
      this.lastError = "Camera API requires HTTPS";
      this.onStateChange?.(this.getState());
      return;
    }

    // Give mobile/desktop OS camera drivers time to release the previous sensor on Rear<->Front switches
    const sinceStop = performance.now() - this._lastStopMs;
    if (hadStream || (this._lastStopMs > 0 && sinceStop < 260)) {
      await sleep(Math.max(150, 260 - sinceStop));
      if (gen !== this._gen) return;
    }

    const facingMode = this.facing === 1 ? "user" : "environment";
    try {
      const stream = await this._acquireStream(facingMode, gen);
      if (!stream || gen !== this._gen) {
        if (stream) for (const t of stream.getTracks()) t.stop();
        return;
      }

      this.stream = stream;
      await this._attachAndPlay(stream, gen);

      if (gen !== this._gen) {
        this._stopInternal(false);
        return;
      }

      this.canvas.width = this.targetWidth;
      this.canvas.height = this.targetHeight;
      this.active = true;
      this.onStateChange?.(this.getState());

      const intervalMs = Math.round(1000 / this.targetFps);
      this._timer = setInterval(() => this._captureOnce(gen), intervalMs);
    } catch (err) {
      if (gen !== this._gen) return;
      console.warn("[CameraStreamer] open failed:", err);
      const label = err?.name ? `${err.name}: ${err.message || ""}` : String(err || "Camera open failed");
      this.lastError = label.trim();
      this.active = false;
      this._stopInternal(false);
      this.onStateChange?.(this.getState());
    }
  }

  _captureOnce(gen) {
    if (gen !== this._gen || !this.active || this._encoding) return;
    // Skip capture if WebSocket uplink already has >= 64 KB queued so TEL_PING & touch stay instant
    if (this.getBufferedAmount() > 64 * 1024) return;
    const vw = this.video.videoWidth;
    const vh = this.video.videoHeight;
    if (!vw || !vh || this.video.readyState < 2) return;

    this._encoding = true;
    const cw = this.canvas.width;
    const ch = this.canvas.height;
    const ctx = this.ctx;

    // Browser getUserMedia always delivers upright frames (both mobile & desktop webcams),
    // while Android's External Camera HAL expects sideways sensor frames
    // (SENSOR_ORIENTATION=90 for Back -> pre-rotate 270 CW; 270 for Front -> pre-rotate 90 CW).
    const autoRotDeg = this.facing === 1 ? 90 : 270;
    const totalRot = (autoRotDeg + this.extraRotDeg) % 360;

    ctx.fillStyle = "#000";
    ctx.fillRect(0, 0, cw, ch);
    ctx.save();
    ctx.translate(cw / 2, ch / 2);
    if (totalRot !== 0) {
      ctx.rotate((totalRot * Math.PI) / 180);
    }

    const rotated = totalRot === 90 || totalRot === 270;
    const boxW = rotated ? ch : cw;
    const boxH = rotated ? cw : ch;
    const scale = Math.max(boxW / vw, boxH / vh);
    const drawW = vw * scale;
    const drawH = vh * scale;
    ctx.drawImage(this.video, -drawW / 2, -drawH / 2, drawW, drawH);
    ctx.restore();

    const facing = this.facing;
    const ptsUs = Math.round(performance.now() * 1000);
    this.canvas.toBlob(
      async (blob) => {
        try {
          if (blob && gen === this._gen && this.active) {
            // Auto-tune JPEG quality to keep frames ~30-45 KB across Safari/Chrome/Firefox
            // (Safari ImageIO emits ~150 KB at q=0.72, which can saturate upload and inflate RTT)
            const sz = blob.size;
            this.lastFrameBytes = sz;
            if (sz > 90_000) {
              this.jpegQuality = Math.max(0.22, this.jpegQuality - 0.12);
            } else if (sz > 48_000) {
              this.jpegQuality = Math.max(0.22, this.jpegQuality - 0.05);
            } else if (sz < 24_000) {
              this.jpegQuality = Math.min(0.70, this.jpegQuality + 0.03);
            }

            if (this.getBufferedAmount() <= 64 * 1024) {
              const buf = await blob.arrayBuffer();
              this.framesSent++;
              this.onSendFrame?.(facing, cw, ch, ptsUs, new Uint8Array(buf));
            }
          }
        } catch (e) {
          console.warn("[CameraStreamer] JPEG send failed:", e);
        } finally {
          this._encoding = false;
        }
      },
      "image/jpeg",
      this.jpegQuality
    );
  }

  _stopInternal(notify) {
    if (this._timer) {
      clearInterval(this._timer);
      this._timer = null;
    }
    this._encoding = false;
    this.active = false;
    if (this.video) {
      try {
        this.video.pause();
        this.video.srcObject = null;
      } catch (_) {}
    }
    if (this.stream) {
      for (const t of this.stream.getTracks()) {
        try { t.stop(); } catch (_) {}
      }
      this.stream = null;
      this._lastStopMs = performance.now();
    }
    if (notify) {
      this.onStateChange?.(this.getState());
    }
  }

  stop() {
    this._gen++;
    this._stopInternal(true);
  }
}
