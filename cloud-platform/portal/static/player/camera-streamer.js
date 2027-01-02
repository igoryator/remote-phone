/**
 * On-demand Browser Camera Passthrough (Rear & Front -> CH_CAMERA_UP MJPEG).
 *
 * Opens getUserMedia ONLY when the cloud phone's External Camera HAL sends
 * CTRL_CAMERA_REQUEST(active=1), and stops all camera tracks immediately on
 * active=0 or disconnect.
 *
 * Orientation handling:
 * Android External Camera HAL expects 1280x720 landscape sensor frames
 * (SENSOR_ORIENTATION=90 for Back, 270 for Front). Mobile browsers deliver
 * portrait frames already upright (videoHeight > videoWidth). When portrait is
 * detected, we pre-rotate -90 deg (Back) or +90 deg (Front) onto the 1280x720
 * canvas so Android's sensor rotation renders the image upright. Users can also
 * tap the toolbar Camera Rotate button (+90 deg steps) for unusual webcams.
 */

export class BrowserCameraStreamer {
  constructor(onSendFrame, onStateChange) {
    this.onSendFrame = onSendFrame; // (facing, width, height, ptsUs, jpegBytes) => void
    this.onStateChange = onStateChange; // ({ active, facing, error, extraRotDeg }) => void

    this.active = false;
    this.facing = 0; // 0 = BACK, 1 = FRONT
    this.targetWidth = 1280;
    this.targetHeight = 720;
    this.targetFps = 25;
    this.extraRotDeg = 0;
    this.lastError = "";

    this.stream = null;
    this.video = document.createElement("video");
    this.video.playsInline = true;
    this.video.muted = true;
    this.video.autoplay = true;

    this.canvas = document.createElement("canvas");
    this.canvas.width = 1280;
    this.canvas.height = 720;
    this.ctx = this.canvas.getContext("2d", { alpha: false });

    this._gen = 0;
    this._timer = null;
    this._encoding = false;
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
      error: this.lastError,
    };
  }

  async handleCameraRequest({ facing, active, width, height, fps }) {
    if (!active) {
      this.stop();
      return;
    }

    const gen = ++this._gen;
    this._stopInternal(false);

    this.facing = facing === 1 ? 1 : 0;
    // Always output 1280x720 (matches v4l2loopback negotiated format on host)
    this.targetWidth = width >= 640 ? 1280 : 1280;
    this.targetHeight = height >= 480 ? 720 : 720;
    this.targetFps = Math.max(10, Math.min(25, fps || 25));
    this.lastError = "";

    if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
      this.lastError = "Camera API requires HTTPS";
      this.onStateChange?.(this.getState());
      return;
    }

    const facingMode = this.facing === 1 ? "user" : "environment";
    try {
      let stream;
      try {
        stream = await navigator.mediaDevices.getUserMedia({
          video: {
            facingMode: { ideal: facingMode },
            width: { ideal: 1280 },
            height: { ideal: 720 },
            frameRate: { ideal: 30 },
          },
          audio: false,
        });
      } catch (_) {
        // Fallback for desktop webcams without facingMode
        stream = await navigator.mediaDevices.getUserMedia({
          video: { width: { ideal: 1280 }, height: { ideal: 720 } },
          audio: false,
        });
      }

      if (gen !== this._gen) {
        for (const t of stream.getTracks()) t.stop();
        return;
      }

      this.stream = stream;
      this.video.srcObject = stream;
      await this.video.play();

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
      console.warn("[CameraStreamer] getUserMedia failed:", err);
      this.lastError = err?.message || "Camera permission denied";
      this.active = false;
      this.onStateChange?.(this.getState());
    }
  }

  _captureOnce(gen) {
    if (gen !== this._gen || !this.active || this._encoding) return;
    const vw = this.video.videoWidth;
    const vh = this.video.videoHeight;
    if (!vw || !vh) return;

    this._encoding = true;
    const cw = this.canvas.width;
    const ch = this.canvas.height;
    const ctx = this.ctx;

    // Auto-compensate mobile portrait browser capture for Android External HAL sensor orientation
    const autoRotDeg = vh > vw ? (this.facing === 1 ? 90 : 270) : 0;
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
    // Aspect-preserving cover crop so the full 16:9 sensor frame has no black bars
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
            const buf = await blob.arrayBuffer();
            this.onSendFrame?.(facing, cw, ch, ptsUs, new Uint8Array(buf));
          }
        } catch (e) {
          console.warn("[CameraStreamer] JPEG send failed:", e);
        } finally {
          this._encoding = false;
        }
      },
      "image/jpeg",
      0.72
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
