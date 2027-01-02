package com.igoryator.remotephone.stream

import com.igoryator.remotephone.protocol.Protocol
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * GCC-inspired Adaptive Bitrate & Resolution (ABR) Controller tuned for
 * Redroid + ARM64 NEON libx264 (locked 60fps at 540p/720p, ~42fps at 1080p on Pi 5).
 *
 * Features:
 *  - 4 clean tiers: 360p@30, 540p@60, 720p@60, 1080p@60
 *  - 2 Auto presets:
 *      * AUTO_SMOOTH (default): 360p <-> 540p@60 <-> 720p@60 — locked 60fps HD!
 *      * AUTO_FHD             : 360p <-> 540p@60 <-> 720p@60 <-> 1080p (Full HD)
 *  - Manual overrides: 360p, 540p, 720p, 1080p
 *  - Early queueing-delay congestion detection (RTT inflation + Pi TIOCOUTQ send-queue delay)
 *  - Throughput-anchored multiplicative decrease + exponential anti-flapping cooldown
 */
class AbrController(initialMode: QualityMode = QualityMode.AUTO_SMOOTH) {

    enum class QualityMode(
        val label: String,
        val shortTag: String,
        val fixedTier: Int?,
        val autoMaxTier: Int,
        val autoStartTier: Int,
    ) {
        AUTO_SMOOTH("Auto 60fps", "AUTO", null, autoMaxTier = 2, autoStartTier = 2),
        AUTO_FHD("Auto 1080p", "FHD", null, autoMaxTier = 3, autoStartTier = 2),
        TIER_360P("360p", "360p", fixedTier = 0, autoMaxTier = 0, autoStartTier = 0),
        TIER_540P("540p", "540p", fixedTier = 1, autoMaxTier = 1, autoStartTier = 1),
        TIER_720P("720p", "720p", fixedTier = 2, autoMaxTier = 2, autoStartTier = 2),
        TIER_1080P("1080p", "1080p", fixedTier = 3, autoMaxTier = 3, autoStartTier = 3),
    }

    enum class NetworkGrade { EXCELLENT, GOOD, FAIR, POOR }

    data class VideoTier(
        val id: Int,
        val label: String,
        val width: Int,
        val height: Int,
        val maxFps: Int,
        val minBitrateBps: Int,
        val defaultBitrateBps: Int,
        val maxBitrateBps: Int,
        val stepDownThresholdBps: Int,
        val stepUpThresholdBps: Int,
    )

    sealed class Action {
        data object None : Action()
        data class UpdateBitrate(val bitrateBps: Int) : Action()
        data class SwitchProfile(
            val tier: VideoTier,
            val bitrateBps: Int,
        ) : Action()
    }

    data class Snapshot(
        val mode: QualityMode = QualityMode.AUTO_SMOOTH,
        val tier: VideoTier = TIERS[2],
        val targetBitrateBps: Int = TIERS[2].defaultBitrateBps,
        val rttMs: Float = 0f,
        val minRttMs: Float = 0f,
        val jitterMs: Float = 0f,
        val sendQueueMs: Int = 0,
        val sendQueueBytes: Long = 0L,
        val serverDroppedTotal: Int = 0,
        val encodeFps: Float = 0f,
        val decodeFps: Float = 0f,
        val rxBps: Long = 0L,
        val txBps: Long = 0L,
        val videoWidth: Int = TIERS[2].width,
        val videoHeight: Int = TIERS[2].height,
        val grade: NetworkGrade = NetworkGrade.GOOD,
        val statusNote: String = "Initializing",
    )

    companion object {
        val TIERS: List<VideoTier> = listOf(
            VideoTier(
                id = 0,
                label = "360p",
                width = 368,
                height = 640,
                maxFps = 30,
                minBitrateBps = 220_000,
                defaultBitrateBps = 450_000,
                maxBitrateBps = 750_000,
                stepDownThresholdBps = 0,
                stepUpThresholdBps = 620_000,
            ),
            VideoTier(
                id = 1,
                label = "540p",
                width = 544,
                height = 960,
                maxFps = 60,
                minBitrateBps = 550_000,
                defaultBitrateBps = 1_200_000,
                maxBitrateBps = 2_000_000,
                stepDownThresholdBps = 480_000,
                stepUpThresholdBps = 1_650_000,
            ),
            VideoTier(
                id = 2,
                label = "720p",
                width = 720,
                height = 1280,
                maxFps = 60,
                minBitrateBps = 1_300_000,
                defaultBitrateBps = 2_600_000,
                maxBitrateBps = 4_500_000,
                stepDownThresholdBps = 1_150_000,
                stepUpThresholdBps = 3_600_000,
            ),
            VideoTier(
                id = 3,
                label = "1080p",
                width = 1080,
                height = 1920,
                maxFps = 60,
                minBitrateBps = 2_800_000,
                defaultBitrateBps = 5_000_000,
                maxBitrateBps = 8_500_000,
                stepDownThresholdBps = 2_400_000,
                stepUpThresholdBps = Int.MAX_VALUE,
            ),
        )
    }

    var mode: QualityMode = initialMode
        private set

    private var currentTierIndex: Int = initialMode.fixedTier ?: initialMode.autoStartTier
    private var targetBitrateBps: Int = TIERS[currentTierIndex].defaultBitrateBps
    private var lastAppliedBitrateBps: Int = targetBitrateBps

    // RTT / Jitter tracking
    private val rttWindow = ArrayDeque<Pair<Long, Float>>()
    private var ewmaRttMs: Float = 0f
    private var ewmaJitterMs: Float = 0f
    private var prevRttMs: Float = -1f
    private var minRttMs: Float = 0f

    // Hysteresis & anti-flapping state
    private var lowBitrateSinceMs: Long = 0L
    private var highBitrateSinceMs: Long = 0L
    private var severeSinceMs: Long = 0L
    private var congestedStreak: Int = 0
    private var lastStepDownMs: Long = 0L
    private var lastStepUpMs: Long = 0L
    private var stepUpCooldownMs: Long = 5_000L
    private var lastBitrateIncreaseMs: Long = 0L
    private var lastBitrateDecreaseMs: Long = 0L

    private var serverDroppedTotal: Int = 0
    private var latestSnapshot: Snapshot = Snapshot(
        mode = initialMode,
        tier = TIERS[currentTierIndex],
        targetBitrateBps = targetBitrateBps,
    )

    fun initialTier(): VideoTier = TIERS[currentTierIndex]
    fun initialBitrateBps(): Int = targetBitrateBps
    fun snapshot(): Snapshot = latestSnapshot

    @Synchronized
    fun setMode(newMode: QualityMode): Action {
        mode = newMode
        stepUpCooldownMs = 8_000L
        lowBitrateSinceMs = 0L
        highBitrateSinceMs = 0L
        severeSinceMs = 0L

        val fixed = newMode.fixedTier
        if (fixed != null) {
            currentTierIndex = fixed.coerceIn(0, TIERS.lastIndex)
            val tier = TIERS[currentTierIndex]
            targetBitrateBps = tier.defaultBitrateBps
            lastAppliedBitrateBps = targetBitrateBps
            latestSnapshot = latestSnapshot.copy(
                mode = newMode,
                tier = tier,
                targetBitrateBps = targetBitrateBps,
                statusNote = "Manual ${tier.label}",
            )
            return Action.SwitchProfile(tier, targetBitrateBps)
        }

        val desired = when {
            currentTierIndex > newMode.autoMaxTier -> newMode.autoMaxTier
            currentTierIndex < newMode.autoStartTier && ewmaRttMs < 60f -> newMode.autoStartTier
            else -> currentTierIndex
        }
        if (desired != currentTierIndex) {
            currentTierIndex = desired
            val tier = TIERS[currentTierIndex]
            targetBitrateBps = tier.defaultBitrateBps
            lastAppliedBitrateBps = targetBitrateBps
            latestSnapshot = latestSnapshot.copy(
                mode = newMode,
                tier = tier,
                targetBitrateBps = targetBitrateBps,
                statusNote = newMode.label,
            )
            return Action.SwitchProfile(tier, targetBitrateBps)
        }
        latestSnapshot = latestSnapshot.copy(mode = newMode, statusNote = newMode.label)
        return Action.None
    }

    @Synchronized
    fun onStreamConfig(cfg: Protocol.StreamConfig) {
        val tIdx = cfg.tier.coerceIn(0, TIERS.lastIndex)
        currentTierIndex = tIdx
        lastAppliedBitrateBps = cfg.bitrateBps
        latestSnapshot = latestSnapshot.copy(
            tier = TIERS[tIdx],
            videoWidth = cfg.videoWidth,
            videoHeight = cfg.videoHeight,
        )
    }

    @Synchronized
    fun onPong(
        pong: Protocol.PongPayload,
        nowMs: Long,
        clientRxBps: Long,
        clientDecodeFps: Float,
    ): Action {
        val sampleRtt = max(0.5f, (nowMs - pong.clientTsMs).toFloat())
        if (prevRttMs < 0f) {
            ewmaRttMs = sampleRtt
            ewmaJitterMs = 0f
        } else {
            ewmaRttMs = ewmaRttMs * 0.72f + sampleRtt * 0.28f
            ewmaJitterMs = ewmaJitterMs * 0.80f + abs(sampleRtt - prevRttMs) * 0.20f
        }
        prevRttMs = sampleRtt

        rttWindow.addLast(nowMs to sampleRtt)
        while (rttWindow.isNotEmpty() && nowMs - rttWindow.first().first > 30_000L) {
            rttWindow.removeFirst()
        }
        minRttMs = rttWindow.minOf { it.second }

        val rttInflation = max(0f, ewmaRttMs - minRttMs)
        serverDroppedTotal += pong.serverDropped

        val tier = TIERS[currentTierIndex]
        val grade = computeGrade(ewmaRttMs, rttInflation, pong.sendQueueMs, pong.serverDropped)

        var note = if (mode.fixedTier == null) "${mode.label} · stable" else "Manual ${tier.label}"
        var action: Action = Action.None

        if (mode.fixedTier == null) {
            val maxAutoTier = mode.autoMaxTier.coerceIn(0, TIERS.lastIndex)

            // Tuned to tolerate normal Wi-Fi / 4G jitter & power-save bursts (matching browser abr.js)
            // while reacting quickly to sustained queue buildup or server frame drops.
            val severeCongestion =
                pong.serverDropped > 0 ||
                    pong.sendQueueMs >= 130 ||
                    rttInflation >= 90f

            val mildCongestion =
                pong.sendQueueMs >= 65 ||
                    rttInflation >= 45f

            val healthy = !severeCongestion && !mildCongestion

            if (severeCongestion || mildCongestion) {
                congestedStreak++
                highBitrateSinceMs = 0L

                if (lastStepUpMs > 0L && nowMs - lastStepUpMs < 4_500L) {
                    stepUpCooldownMs = min(20_000L, stepUpCooldownMs * 2L)
                    lastStepUpMs = 0L
                }

                if (severeCongestion) {
                    if (severeSinceMs == 0L) severeSinceMs = nowMs
                } else {
                    severeSinceMs = 0L
                }

                // Require either severe congestion or 2 consecutive mild pongs so a single Wi-Fi blip never throttles
                if ((severeCongestion || congestedStreak >= 2) && nowMs - lastBitrateDecreaseMs >= 450L) {
                    lastBitrateDecreaseMs = nowMs
                    val factor = if (severeCongestion) 0.72f else 0.88f
                    var nextBr = (targetBitrateBps * factor).toInt()
                    val measuredThroughput = max(clientRxBps, pong.txBps)
                    // Only anchor to measured throughput when the stream is actually active (>= 65% of target);
                    // never crush target bitrate down to an idle static screen's low bitrate!
                    if (
                        measuredThroughput >= (targetBitrateBps * 0.65).toLong() &&
                        (pong.sendQueueMs >= 80 || pong.serverDropped > 0)
                    ) {
                        nextBr = min(nextBr, (measuredThroughput * 0.85).toInt())
                    }
                    targetBitrateBps = nextBr.coerceIn(TIERS.first().minBitrateBps, TIERS[maxAutoTier].maxBitrateBps)
                    note = if (severeCongestion) "Congestion (severe) ↓" else "Queue delay ↓"
                }

                val belowStepDown = targetBitrateBps < tier.stepDownThresholdBps
                if (belowStepDown) {
                    if (lowBitrateSinceMs == 0L) lowBitrateSinceMs = nowMs
                } else {
                    lowBitrateSinceMs = 0L
                }

                val shouldStepDown = currentTierIndex > 0 && (
                    (severeSinceMs > 0L && nowMs - severeSinceMs >= 1_500L) ||
                        (lowBitrateSinceMs > 0L && nowMs - lowBitrateSinceMs >= 1_800L)
                    )

                if (shouldStepDown) {
                    currentTierIndex -= 1
                    val lower = TIERS[currentTierIndex]
                    targetBitrateBps = targetBitrateBps.coerceIn(lower.minBitrateBps, lower.maxBitrateBps)
                    lastAppliedBitrateBps = targetBitrateBps
                    lastStepDownMs = nowMs
                    lowBitrateSinceMs = 0L
                    severeSinceMs = 0L
                    highBitrateSinceMs = 0L
                    note = "Step down -> ${lower.label}"
                    action = Action.SwitchProfile(lower, targetBitrateBps)
                } else if (abs(targetBitrateBps - lastAppliedBitrateBps) >= max(60_000, lastAppliedBitrateBps / 14)) {
                    lastAppliedBitrateBps = targetBitrateBps
                    action = Action.UpdateBitrate(targetBitrateBps)
                }
            } else if (healthy) {
                congestedStreak = 0
                severeSinceMs = 0L
                lowBitrateSinceMs = 0L

                if (lastStepDownMs > 0L && nowMs - lastStepDownMs > 18_000L && stepUpCooldownMs > 5_000L) {
                    stepUpCooldownMs = max(5_000L, stepUpCooldownMs / 2L)
                }

                if (nowMs - lastBitrateIncreaseMs >= 750L) {
                    lastBitrateIncreaseMs = nowMs
                    val maxAllowed = if (currentTierIndex < maxAutoTier) {
                        max(tier.maxBitrateBps, tier.stepUpThresholdBps + 250_000)
                    } else {
                        tier.maxBitrateBps
                    }
                    val nextBr = ((targetBitrateBps * 1.15f).toInt() + 120_000).coerceAtMost(maxAllowed)
                    if (nextBr > targetBitrateBps) {
                        targetBitrateBps = nextBr
                        note = "Probing ↑"
                    }
                }

                if (currentTierIndex < maxAutoTier && targetBitrateBps >= tier.stepUpThresholdBps) {
                    if (highBitrateSinceMs == 0L) highBitrateSinceMs = nowMs
                } else {
                    highBitrateSinceMs = 0L
                }

                val cooldownPassed =
                    (nowMs - lastStepDownMs >= stepUpCooldownMs) &&
                        (nowMs - lastStepUpMs >= 4_000L)

                val shouldStepUp = currentTierIndex < maxAutoTier &&
                    cooldownPassed &&
                    highBitrateSinceMs > 0L &&
                    (nowMs - highBitrateSinceMs >= 3_000L)

                if (shouldStepUp) {
                    currentTierIndex += 1
                    val higher = TIERS[currentTierIndex]
                    targetBitrateBps = max(targetBitrateBps, higher.defaultBitrateBps)
                        .coerceIn(higher.minBitrateBps, higher.maxBitrateBps)
                    lastAppliedBitrateBps = targetBitrateBps
                    lastStepUpMs = nowMs
                    highBitrateSinceMs = 0L
                    note = "Step up -> ${higher.label}"
                    action = Action.SwitchProfile(higher, targetBitrateBps)
                } else {
                    val clampedTarget = targetBitrateBps.coerceIn(tier.minBitrateBps, tier.maxBitrateBps)
                    if (abs(clampedTarget - lastAppliedBitrateBps) >= max(80_000, lastAppliedBitrateBps / 12)) {
                        lastAppliedBitrateBps = clampedTarget
                        action = Action.UpdateBitrate(clampedTarget)
                    }
                }
            } else {
                congestedStreak = 0
                severeSinceMs = 0L
                highBitrateSinceMs = 0L
                lowBitrateSinceMs = 0L
                note = "Holding steady"
            }
        }

        val activeTier = TIERS[currentTierIndex]
        latestSnapshot = Snapshot(
            mode = mode,
            tier = activeTier,
            targetBitrateBps = lastAppliedBitrateBps,
            rttMs = ewmaRttMs,
            minRttMs = minRttMs,
            jitterMs = ewmaJitterMs,
            sendQueueMs = pong.sendQueueMs,
            sendQueueBytes = pong.sendQueueBytes,
            serverDroppedTotal = serverDroppedTotal,
            encodeFps = pong.encodeFps,
            decodeFps = clientDecodeFps,
            rxBps = clientRxBps,
            txBps = pong.txBps,
            videoWidth = if (pong.currentWidth > 0) pong.currentWidth else activeTier.width,
            videoHeight = if (pong.currentHeight > 0) pong.currentHeight else activeTier.height,
            grade = grade,
            statusNote = note,
        )
        return action
    }

    private fun computeGrade(rttMs: Float, rttInflation: Float, queueMs: Int, dropped: Int): NetworkGrade {
        return when {
            dropped > 0 || queueMs >= 130 || rttInflation >= 90f -> NetworkGrade.POOR
            queueMs >= 65 || rttInflation >= 45f -> NetworkGrade.FAIR
            queueMs <= 20 && rttMs < 45f -> NetworkGrade.EXCELLENT
            else -> NetworkGrade.GOOD
        }
    }
}
