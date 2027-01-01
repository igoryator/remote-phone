package com.igoryator.remotephone.stream

import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.igoryator.remotephone.audio.AudioPlayer
import com.igoryator.remotephone.audio.MicStreamer
import com.igoryator.remotephone.protocol.Protocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Manages the TCP/TLS connection to remote-phone-server (LAN) or cloud-gateway (TLS + token),
 * handles auto-reconnect, video decoding, input forwarding, and 250ms ABR telemetry.
 */
class RemoteSession(
    private val host: String,
    private val port: Int,
    initialMode: AbrController.QualityMode,
    private val useTls: Boolean = false,
    private val authToken: String? = null,
) {
    private class FatalAuthException(message: String) : IOException(message)

    companion object {
        private const val TAG = "RemoteSession"
        private const val PING_INTERVAL_MS = 250L
    }

    sealed class ConnectionState {
        data object Connecting : ConnectionState()
        data class Connected(val displayWidth: Int, val displayHeight: Int) : ConnectionState()
        data class Reconnecting(val reason: String, val attempt: Int) : ConnectionState()
        data class FatalError(val reason: String) : ConnectionState()
        data object Disconnected : ConnectionState()
    }

    private data class OutboundPacket(
        val channel: Byte,
        val msgType: Byte,
        val flags: Int,
        val payload: ByteArray,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val decoder = VideoDecoder()
    private val abr = AbrController(initialMode)
    private val audioPlayer = AudioPlayer()
    private val micStreamer = MicStreamer { msgType, ptsUs, data, len ->
        sendAudioUp(msgType, ptsUs, data, len)
    }

    @Volatile
    private var speakerEnabled = true
    @Volatile
    private var micEnabled = false

    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Connecting)
    val state: StateFlow<ConnectionState> = _state

    private val _stats = MutableStateFlow(abr.snapshot())
    val stats: StateFlow<AbrController.Snapshot> = _stats

    private val _videoSize = MutableStateFlow(720 to 1280)
    val videoSize: StateFlow<Pair<Int, Int>> = _videoSize

    private val _cameraRequest = MutableSharedFlow<Protocol.CameraRequest>(
        replay = 1,
        extraBufferCapacity = 16,
    )
    val cameraRequest: SharedFlow<Protocol.CameraRequest> = _cameraRequest

    private val outbound = Channel<OutboundPacket>(capacity = 128)
    private val seqCounter = AtomicInteger(0)

    private val rxWindowLock = Any()
    private val rxBytesWindow = ArrayDeque<Pair<Long, Int>>()
    private var rxBytesSum = 0L

    @Volatile
    private var stopped = false

    @Volatile
    private var activeSocket: Socket? = null

    private var runnerJob: Job? = null

    fun setSurface(surface: Surface?) {
        decoder.setSurface(surface)
        if (surface != null && surface.isValid) {
            requestKeyframe()
            // Safety retry in case surface attached right as a prior frame was in flight
            scope.launch {
                delay(180)
                if (!stopped && decoder.isWaitingForKeyframe()) {
                    requestKeyframe()
                }
            }
        }
    }

    fun requestKeyframe() {
        if (stopped) return
        outbound.trySend(
            OutboundPacket(
                Protocol.CH_CONTROL,
                Protocol.CTRL_REQUEST_KEYFRAME,
                0,
                ByteArray(0),
            )
        )
    }

    fun start() {
        if (runnerJob != null) return
        audioPlayer.setEnabled(speakerEnabled)
        audioPlayer.start()
        runnerJob = scope.launch {
            var attempt = 0
            while (!stopped && isActive) {
                attempt++
                try {
                    if (attempt == 1) {
                        _state.value = ConnectionState.Connecting
                    } else {
                        _state.value = ConnectionState.Reconnecting("Reconnecting...", attempt)
                    }
                    runSingleConnection()
                    attempt = 0
                } catch (fatal: FatalAuthException) {
                    if (stopped) break
                    val msg = fatal.message ?: "Authentication failed"
                    Log.e(TAG, "Fatal auth failure: $msg")
                    _state.value = ConnectionState.FatalError(msg)
                    return@launch
                } catch (t: Throwable) {
                    if (stopped) break
                    val msg = t.message ?: t.javaClass.simpleName
                    Log.w(TAG, "Connection lost (attempt $attempt): $msg")
                    _state.value = ConnectionState.Reconnecting(msg, attempt)
                    val backoffMs = (attempt.coerceAtMost(4) * 1000L)
                    delay(backoffMs)
                }
            }
            _state.value = ConnectionState.Disconnected
        }
    }

    fun stop() {
        stopped = true
        micStreamer.stop()
        audioPlayer.stop()
        try {
            activeSocket?.close()
        } catch (_: Throwable) {
        }
        activeSocket = null
        decoder.release()
        scope.cancel()
    }

    fun setSpeakerEnabled(enabled: Boolean) {
        speakerEnabled = enabled
        audioPlayer.setEnabled(enabled)
        sendAudioState()
    }

    fun setMicEnabled(enabled: Boolean) {
        micEnabled = enabled
        if (enabled) {
            micStreamer.start()
        } else {
            micStreamer.stop()
        }
        sendAudioState()
    }

    fun isSpeakerEnabled(): Boolean = speakerEnabled
    fun isMicEnabled(): Boolean = micEnabled

    private fun sendAudioState() {
        outbound.trySend(
            OutboundPacket(
                Protocol.CH_CONTROL,
                Protocol.CTRL_SET_AUDIO_STATE,
                0,
                Protocol.buildSetAudioState(speakerEnabled, micEnabled),
            )
        )
    }

    private fun sendAudioUp(msgType: Byte, ptsUs: Long, data: ByteArray, length: Int) {
        if (!micEnabled || stopped) return
        outbound.trySend(
            OutboundPacket(
                Protocol.CH_AUDIO_UP,
                msgType,
                0,
                Protocol.buildAudioPayload(ptsUs, data, length),
            )
        )
    }

    fun setQualityMode(mode: AbrController.QualityMode) {
        val action = abr.setMode(mode)
        _stats.value = abr.snapshot()
        applyAbrAction(action)
    }

    fun sendTouch(payload: ByteArray) {
        outbound.trySend(OutboundPacket(Protocol.CH_CONTROL, Protocol.CTRL_TOUCH_EVENT, 0, payload))
    }

    fun sendKeyClick(keyCode: Int, metaState: Int = 0) {
        outbound.trySend(
            OutboundPacket(
                Protocol.CH_CONTROL,
                Protocol.CTRL_KEY_EVENT,
                0,
                Protocol.buildKey(2, keyCode, metaState),
            )
        )
    }

    fun sendText(text: String) {
        if (text.isEmpty()) return
        outbound.trySend(
            OutboundPacket(Protocol.CH_CONTROL, Protocol.CTRL_TEXT_INPUT, 0, Protocol.buildText(text))
        )
    }

    fun sendSystemAction(code: Int) {
        outbound.trySend(
            OutboundPacket(
                Protocol.CH_CONTROL,
                Protocol.CTRL_SYSTEM_ACTION,
                0,
                Protocol.buildSystemAction(code),
            )
        )
    }

    fun sendCameraFrame(facing: Int, width: Int, height: Int, ptsUs: Long, jpeg: ByteArray) {
        if (stopped) return
        outbound.trySend(
            OutboundPacket(
                Protocol.CH_CAMERA_UP,
                Protocol.CAMERA_MJPEG_FRAME,
                if (facing == 1) 1 else 0,
                Protocol.buildCameraPayload(width, height, ptsUs, jpeg),
            )
        )
    }

    private fun applyAbrAction(action: AbrController.Action) {
        when (action) {
            is AbrController.Action.None -> Unit
            is AbrController.Action.UpdateBitrate -> {
                outbound.trySend(
                    OutboundPacket(
                        Protocol.CH_CONTROL,
                        Protocol.CTRL_SET_BITRATE,
                        0,
                        Protocol.buildSetBitrate(action.bitrateBps),
                    )
                )
            }
            is AbrController.Action.SwitchProfile -> {
                outbound.trySend(
                    OutboundPacket(
                        Protocol.CH_CONTROL,
                        Protocol.CTRL_SET_STREAM_PROFILE,
                        0,
                        Protocol.buildSetStreamProfile(
                            action.tier.width,
                            action.tier.height,
                            action.tier.maxFps,
                            action.bitrateBps,
                            action.tier.id,
                        ),
                    )
                )
            }
        }
    }

    private suspend fun runSingleConnection() {
        val sock: Socket = if (useTls) {
            val raw = Socket()
            raw.connect(InetSocketAddress(host, port), 8_000)
            raw.tcpNoDelay = true
            raw.keepAlive = true
            raw.soTimeout = 15_000
            raw.receiveBufferSize = 512 * 1024
            val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val sslSock = sslFactory.createSocket(raw, host, port, true) as SSLSocket
            val params: SSLParameters = sslSock.sslParameters
            params.endpointIdentificationAlgorithm = "HTTPS"
            sslSock.sslParameters = params
            sslSock.startHandshake()
            sslSock
        } else {
            val plain = Socket()
            plain.connect(InetSocketAddress(host, port), 5_000)
            plain.tcpNoDelay = true
            plain.keepAlive = true
            plain.soTimeout = 10_000
            plain.receiveBufferSize = 512 * 1024
            plain
        }
        activeSocket = sock

        val input = DataInputStream(BufferedInputStream(sock.getInputStream(), 256 * 1024))
        val output = DataOutputStream(BufferedOutputStream(sock.getOutputStream(), 64 * 1024))

        // Drain stale outbound packets from previous connection
        while (outbound.tryReceive().isSuccess) {
            // discard
        }

        // Cloud TLS mode: authenticate with pairing token before HELLO
        if (!authToken.isNullOrEmpty()) {
            Protocol.writeFrame(
                output,
                Protocol.CH_CONTROL,
                Protocol.CTRL_AUTH,
                0,
                seqCounter.incrementAndGet(),
                Protocol.buildAuth(authToken),
            )
            // Gateway may wait for Android boot/agent readiness (~30s), so temporarily widen read timeout
            sock.soTimeout = 40_000
            val authFrame = Protocol.readFrame(input, ByteArray(Protocol.HEADER_SIZE))
            sock.soTimeout = 10_000
            if (authFrame.channel != Protocol.CH_CONTROL || authFrame.msgType != Protocol.CTRL_AUTH_RESULT) {
                throw IOException("Unexpected gateway response during authentication")
            }
            val authRes = Protocol.parseAuthResult(authFrame.payload)
            when (authRes.status) {
                Protocol.AUTH_OK -> Log.i(TAG, "Cloud gateway authentication succeeded")
                Protocol.AUTH_INVALID -> throw FatalAuthException(
                    authRes.message.ifEmpty { "Invalid or revoked pairing token" }
                )
                else -> throw IOException(authRes.message.ifEmpty { "Cloud phone unavailable" })
            }
        }

        // Send HELLO
        val initTier = abr.initialTier()
        val helloPayload = Protocol.buildHello(
            initTier.width,
            initTier.height,
            initTier.maxFps,
            abr.initialBitrateBps(),
            initTier.id,
        )
        Protocol.writeFrame(output, Protocol.CH_CONTROL, Protocol.CTRL_HELLO, 0, seqCounter.incrementAndGet(), helloPayload)
        Protocol.writeFrame(
            output,
            Protocol.CH_CONTROL,
            Protocol.CTRL_SET_AUDIO_STATE,
            0,
            seqCounter.incrementAndGet(),
            Protocol.buildSetAudioState(speakerEnabled, micEnabled),
        )

        val writerJob = scope.launch {
            try {
                for (pkt in outbound) {
                    Protocol.writeFrame(
                        output,
                        pkt.channel,
                        pkt.msgType,
                        pkt.flags,
                        seqCounter.incrementAndGet(),
                        pkt.payload,
                    )
                }
            } catch (_: Throwable) {
                try {
                    sock.close()
                } catch (_: Throwable) {
                }
            }
        }

        val pingJob = scope.launch {
            while (isActive && !sock.isClosed) {
                delay(PING_INTERVAL_MS)
                val now = SystemClock.elapsedRealtime()
                val pingPayload = Protocol.buildPing(
                    clientTsMs = now,
                    clientRxBps = currentRxBps(now),
                    clientFps = decoder.getDecodeFps(),
                    clientDropped = decoder.consumeDroppedFrames(),
                )
                outbound.trySend(OutboundPacket(Protocol.CH_TELEMETRY, Protocol.TEL_PING, 0, pingPayload))
            }
        }

        try {
            val headerBuf = ByteArray(Protocol.HEADER_SIZE)
            while (!stopped && !sock.isClosed) {
                val frame = Protocol.readFrame(input, headerBuf)
                val now = SystemClock.elapsedRealtime()

                when (frame.channel) {
                    Protocol.CH_CONTROL -> handleControl(frame)
                    Protocol.CH_VIDEO -> {
                        recordRxBytes(now, frame.payload.size + Protocol.HEADER_SIZE)
                        handleVideo(frame)
                    }
                    Protocol.CH_AUDIO_DOWN -> {
                        recordRxBytes(now, frame.payload.size + Protocol.HEADER_SIZE)
                        handleAudioDown(frame)
                    }
                    Protocol.CH_TELEMETRY -> {
                        if (frame.msgType == Protocol.TEL_PONG && frame.payload.size >= 36) {
                            val pong = Protocol.parsePong(frame.payload)
                            val action = abr.onPong(
                                pong = pong,
                                nowMs = now,
                                clientRxBps = currentRxBps(now),
                                clientDecodeFps = decoder.getDecodeFps(),
                            )
                            _stats.value = abr.snapshot()
                            applyAbrAction(action)
                        }
                    }
                }
            }
        } finally {
            pingJob.cancel()
            writerJob.cancel()
            try {
                sock.close()
            } catch (_: Throwable) {
            }
            if (activeSocket === sock) {
                activeSocket = null
            }
        }
    }

    private fun handleControl(frame: Protocol.Frame) {
        when (frame.msgType) {
            Protocol.CTRL_HELLO_ACK -> {
                if (frame.payload.size >= 15) {
                    val ack = Protocol.parseHelloAck(frame.payload)
                    Log.i(TAG, "HELLO_ACK: disp=${ack.displayWidth}x${ack.displayHeight} vid=${ack.videoWidth}x${ack.videoHeight}")
                    _state.value = ConnectionState.Connected(ack.displayWidth, ack.displayHeight)
                    if (ack.videoWidth > 0 && ack.videoHeight > 0) {
                        _videoSize.value = ack.videoWidth to ack.videoHeight
                        decoder.onStreamConfig(ack.videoWidth, ack.videoHeight)
                    }
                }
            }
            Protocol.CTRL_STREAM_CONFIG -> {
                if (frame.payload.size >= 15) {
                    val cfg = Protocol.parseStreamConfig(frame.payload)
                    Log.i(TAG, "STREAM_CONFIG: ${cfg.videoWidth}x${cfg.videoHeight}@${cfg.fps} br=${cfg.bitrateBps} tier=${cfg.tier}")
                    _state.value = ConnectionState.Connected(cfg.displayWidth, cfg.displayHeight)
                    _videoSize.value = cfg.videoWidth to cfg.videoHeight
                    abr.onStreamConfig(cfg)
                    _stats.value = abr.snapshot()
                    decoder.onStreamConfig(cfg.videoWidth, cfg.videoHeight)
                }
            }
            Protocol.CTRL_CAMERA_REQUEST -> {
                if (frame.payload.size >= 7) {
                    val req = Protocol.parseCameraRequest(frame.payload)
                    Log.i(TAG, "CAMERA_REQUEST: facing=${req.facing} active=${req.active} ${req.width}x${req.height}@${req.fps}")
                    _cameraRequest.tryEmit(req)
                }
            }
        }
    }

    private fun handleVideo(frame: Protocol.Frame) {
        if (frame.msgType != Protocol.VIDEO_H264_FRAME || frame.payload.size <= 12) return
        val bb = ByteBuffer.wrap(frame.payload, 0, 12)
        val ptsUs = bb.long
        // bb.int = encodeTsMs
        decoder.feedFrame(
            nalData = frame.payload,
            offset = 12,
            length = frame.payload.size - 12,
            ptsUs = ptsUs,
            flags = frame.flags,
        )
    }

    private fun handleAudioDown(frame: Protocol.Frame) {
        if (frame.payload.size <= 8) return
        val ptsUs = ByteBuffer.wrap(frame.payload, 0, 8).long
        audioPlayer.feed(
            msgType = frame.msgType,
            ptsUs = ptsUs,
            payload = frame.payload,
            offset = 8,
            length = frame.payload.size - 8,
        )
    }

    private fun recordRxBytes(nowMs: Long, bytes: Int) {
        synchronized(rxWindowLock) {
            rxBytesWindow.addLast(nowMs to bytes)
            rxBytesSum += bytes
            val cutoff = nowMs - 1000L
            while (rxBytesWindow.isNotEmpty() && rxBytesWindow.first().first < cutoff) {
                rxBytesSum -= rxBytesWindow.removeFirst().second
            }
        }
    }

    private fun currentRxBps(nowMs: Long): Long {
        synchronized(rxWindowLock) {
            val cutoff = nowMs - 1000L
            while (rxBytesWindow.isNotEmpty() && rxBytesWindow.first().first < cutoff) {
                rxBytesSum -= rxBytesWindow.removeFirst().second
            }
            return rxBytesSum * 8L
        }
    }
}
