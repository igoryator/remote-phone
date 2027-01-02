/**
 * GCC-inspired Adaptive Bitrate & Resolution (ABR) controller for Browser Player.
 * Mirrors android-client/stream/AbrController.kt.
 */

export const TIERS = [
  { id: 0, label: "360p", width: 368, height: 640, maxFps: 30, minBr: 220_000, defBr: 450_000, maxBr: 750_000, downTh: 0, upTh: 620_000 },
  { id: 1, label: "540p", width: 544, height: 960, maxFps: 60, minBr: 550_000, defBr: 1_200_000, maxBr: 2_000_000, downTh: 480_000, upTh: 1_650_000 },
  { id: 2, label: "720p", width: 720, height: 1280, maxFps: 60, minBr: 1_300_000, defBr: 2_600_000, maxBr: 4_500_000, downTh: 1_150_000, upTh: 3_600_000 },
  { id: 3, label: "1080p", width: 1080, height: 1920, maxFps: 60, minBr: 2_800_000, defBr: 5_200_000, maxBr: 8_500_000, downTh: 2_400_000, upTh: 99_000_000 },
];

export const MODES = {
  AUTO_SMOOTH: { id: "AUTO_SMOOTH", label: "Auto 60fps", shortTag: "AUTO", fixedTier: null, autoMaxTier: 2, autoStartTier: 2 },
  AUTO_FHD: { id: "AUTO_FHD", label: "Auto 1080p", shortTag: "FHD", fixedTier: null, autoMaxTier: 3, autoStartTier: 2 },
  TIER_360P: { id: "TIER_360P", label: "360p", shortTag: "360p", fixedTier: 0, autoMaxTier: 0, autoStartTier: 0 },
  TIER_540P: { id: "TIER_540P", label: "540p", shortTag: "540p", fixedTier: 1, autoMaxTier: 1, autoStartTier: 1 },
  TIER_720P: { id: "TIER_720P", label: "720p", shortTag: "720p", fixedTier: 2, autoMaxTier: 2, autoStartTier: 2 },
  TIER_1080P: { id: "TIER_1080P", label: "1080p", shortTag: "1080p", fixedTier: 3, autoMaxTier: 3, autoStartTier: 3 },
};

export class AbrController {
  constructor(modeId = "AUTO_SMOOTH") {
    this.mode = MODES[modeId] || MODES.AUTO_SMOOTH;
    this.tierIdx = this.mode.fixedTier ?? this.mode.autoStartTier;
    this.targetBitrate = TIERS[this.tierIdx].defBr;

    this.minRttMs = 0;
    this.rttMs = 0;
    this.jitterMs = 0;
    this.sendQueueMs = 0;
    this.sendQueueBytes = 0;
    this.serverDroppedTotal = 0;
    this.encodeFps = 0;
    this.decodeFps = 0;
    this.rxBps = 0;
    this.txBps = 0;
    this.videoWidth = TIERS[this.tierIdx].width;
    this.videoHeight = TIERS[this.tierIdx].height;
    this.grade = "GOOD";
    this.statusNote = "Connecting";

    this._lastUpdateMs = 0;
    this._lastTierChangeMs = 0;
    this._healthySinceMs = 0;
    this._congestedStreak = 0;
    this._tierStepCooldownMs = 4000;
  }

  initialTier() {
    return TIERS[this.tierIdx];
  }

  initialBitrateBps() {
    return this.targetBitrate;
  }

  setMode(modeId) {
    const next = MODES[modeId] || MODES.AUTO_SMOOTH;
    this.mode = next;
    const desiredIdx = next.fixedTier ?? Math.min(this.tierIdx, next.autoMaxTier);
    const tier = TIERS[desiredIdx];
    this.tierIdx = desiredIdx;
    this.targetBitrate = Math.max(tier.minBr, Math.min(tier.maxBr, tier.defBr));
    this._lastTierChangeMs = performance.now();
    this._healthySinceMs = 0;
    this._congestedStreak = 0;
    return { type: "SWITCH_PROFILE", tier, bitrateBps: this.targetBitrate };
  }

  onPong(pong, nowMs, clientRxBps, clientDecodeFps) {
    const rtt = Math.max(1, nowMs - pong.clientTsMs);
    if (this.minRttMs === 0 || rtt < this.minRttMs) {
      this.minRttMs = rtt;
    } else {
      this.minRttMs = this.minRttMs * 0.995 + rtt * 0.005;
    }
    const prevRtt = this.rttMs || rtt;
    this.jitterMs = this.jitterMs * 0.8 + Math.abs(rtt - prevRtt) * 0.2;
    this.rttMs = this.rttMs === 0 ? rtt : this.rttMs * 0.7 + rtt * 0.3;

    this.sendQueueMs = pong.sendQueueMs;
    this.sendQueueBytes = pong.sendQueueBytes;
    this.serverDroppedTotal += pong.serverDropped;
    this.encodeFps = pong.encodeFps;
    this.decodeFps = clientDecodeFps;
    this.rxBps = clientRxBps;
    this.txBps = pong.txBps;
    if (pong.currentWidth > 0 && pong.currentHeight > 0) {
      this.videoWidth = pong.currentWidth;
      this.videoHeight = pong.currentHeight;
    }

    const rttInflation = Math.max(0, this.rttMs - this.minRttMs);
    const severe = pong.serverDropped > 0 || pong.sendQueueMs >= 130 || rttInflation >= 90;
    const mild = pong.sendQueueMs >= 65 || rttInflation >= 45;

    if (severe) {
      this.grade = "POOR";
      this.statusNote = pong.serverDropped > 0 ? "Dropping frames" : "High queue";
      this._congestedStreak++;
      this._healthySinceMs = 0;
    } else if (mild) {
      this.grade = "FAIR";
      this.statusNote = "Mild congestion";
      this._congestedStreak++;
      this._healthySinceMs = 0;
    } else {
      this._congestedStreak = 0;
      if (this._healthySinceMs === 0) this._healthySinceMs = nowMs;
      this.grade = (this.rttMs < 45 && pong.sendQueueMs < 20) ? "EXCELLENT" : "GOOD";
      this.statusNote = "Stable";
    }

    if (this.mode.fixedTier !== null) {
      return { type: "NONE" };
    }
    if (nowMs - this._lastUpdateMs < 500) {
      return { type: "NONE" };
    }
    this._lastUpdateMs = nowMs;

    const tier = TIERS[this.tierIdx];

    if (severe || (mild && this._congestedStreak >= 2)) {
      const factor = severe ? 0.72 : 0.88;
      const nextBr = Math.max(TIERS[0].minBr, Math.round(this.targetBitrate * factor));

      if (this.tierIdx > 0 && nextBr < tier.downTh && (nowMs - this._lastTierChangeMs) >= 2000) {
        this.tierIdx--;
        const lower = TIERS[this.tierIdx];
        this.targetBitrate = Math.max(lower.minBr, Math.min(lower.maxBr, nextBr));
        this._lastTierChangeMs = nowMs;
        this._healthySinceMs = 0;
        this._tierStepCooldownMs = Math.min(14000, this._tierStepCooldownMs * 1.4);
        return { type: "SWITCH_PROFILE", tier: lower, bitrateBps: this.targetBitrate };
      }

      const clamped = Math.max(tier.minBr, Math.min(tier.maxBr, nextBr));
      if (Math.abs(clamped - this.targetBitrate) >= 60_000) {
        this.targetBitrate = clamped;
        return { type: "UPDATE_BITRATE", bitrateBps: clamped };
      }
      return { type: "NONE" };
    }

    // Healthy ramp-up
    const healthyFor = this._healthySinceMs > 0 ? nowMs - this._healthySinceMs : 0;
    if (healthyFor >= 1500) {
      const step = Math.max(120_000, Math.round(this.targetBitrate * 0.12));
      const nextBr = Math.min(tier.maxBr, this.targetBitrate + step);

      if (
        this.tierIdx < this.mode.autoMaxTier &&
        nextBr >= tier.upTh &&
        healthyFor >= this._tierStepCooldownMs &&
        (nowMs - this._lastTierChangeMs) >= this._tierStepCooldownMs
      ) {
        this.tierIdx++;
        const higher = TIERS[this.tierIdx];
        this.targetBitrate = higher.defBr;
        this._lastTierChangeMs = nowMs;
        this._healthySinceMs = nowMs;
        this._tierStepCooldownMs = Math.max(4000, this._tierStepCooldownMs * 0.85);
        return { type: "SWITCH_PROFILE", tier: higher, bitrateBps: this.targetBitrate };
      }

      if (nextBr - this.targetBitrate >= 100_000) {
        this.targetBitrate = nextBr;
        return { type: "UPDATE_BITRATE", bitrateBps: nextBr };
      }
    }

    return { type: "NONE" };
  }

  snapshot() {
    return {
      mode: this.mode,
      tier: TIERS[this.tierIdx],
      targetBitrateBps: this.targetBitrate,
      rttMs: this.rttMs,
      minRttMs: this.minRttMs,
      jitterMs: this.jitterMs,
      sendQueueMs: this.sendQueueMs,
      sendQueueBytes: this.sendQueueBytes,
      serverDroppedTotal: this.serverDroppedTotal,
      encodeFps: this.encodeFps,
      decodeFps: this.decodeFps,
      rxBps: this.rxBps,
      txBps: this.txBps,
      videoWidth: this.videoWidth,
      videoHeight: this.videoHeight,
      grade: this.grade,
      statusNote: this.statusNote,
    };
  }
}
