package com.igoryator.remotephone.protocol

import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

/**
 * Remote Phone Binary Protocol v1.
 * Shared wire contract across device-agent (redroid), pi-server (Pi), and android-client.
 */
object Protocol {
    const val VERSION: Byte = 0x01
    const val HEADER_SIZE = 12
    const val MAX_PAYLOAD = 4 * 1024 * 1024

    // Channels
    const val CH_CONTROL: Byte = 0x01
    const val CH_VIDEO: Byte = 0x02
    const val CH_TELEMETRY: Byte = 0x03
    // Reserved for future stages:
    const val CH_AUDIO_DOWN: Byte = 0x04
    const val CH_AUDIO_UP: Byte = 0x05
    const val CH_FILE: Byte = 0x06
    const val CH_CAMERA_UP: Byte = 0x07

    // Server -> Client CONTROL
    const val CTRL_HELLO_ACK: Byte = 0x01
    const val CTRL_STREAM_CONFIG: Byte = 0x02
    const val CTRL_CAMERA_REQUEST: Byte = 0x03
    const val CTRL_AUTH_RESULT: Byte = 0x04

    const val AUTH_OK = 0
    const val AUTH_INVALID = 1
    const val AUTH_UNAVAILABLE = 2
    const val AUTH_ERROR = 3

    // CAMERA (CH_CAMERA_UP)
    const val CAMERA_MJPEG_FRAME: Byte = 0x01

    // Client -> Server CONTROL
    const val CTRL_HELLO: Byte = 0x10
    const val CTRL_TOUCH_EVENT: Byte = 0x11
    const val CTRL_KEY_EVENT: Byte = 0x12
    const val CTRL_TEXT_INPUT: Byte = 0x13
    const val CTRL_SET_BITRATE: Byte = 0x14
    const val CTRL_SET_STREAM_PROFILE: Byte = 0x15
    const val CTRL_REQUEST_KEYFRAME: Byte = 0x16
    const val CTRL_SYSTEM_ACTION: Byte = 0x17
    const val CTRL_SET_AUDIO_STATE: Byte = 0x18
    const val CTRL_AUTH: Byte = 0x19

    // AUDIO (CH_AUDIO_DOWN & CH_AUDIO_UP)
    const val AUDIO_OPUS_FRAME: Byte = 0x01
    const val AUDIO_PCM_FRAME: Byte = 0x02

    // System actions
    const val SYS_WAKE = 1
    const val SYS_SLEEP = 2
    const val SYS_HOME = 3
    const val SYS_BACK = 4
    const val SYS_RECENTS = 5
    const val SYS_NOTIFICATIONS = 6

    // VIDEO
    const val VIDEO_H264_FRAME: Byte = 0x01
    const val VIDEO_FLAG_KEYFRAME = 0x01
    const val VIDEO_FLAG_CONFIG = 0x02

    // TELEMETRY
    const val TEL_PING: Byte = 0x01
    const val TEL_PONG: Byte = 0x02

    data class Frame(
        val channel: Byte,
        val msgType: Byte,
        val flags: Int,
        val seq: Int,
        val payload: ByteArray,
    )

    data class HelloAck(
        val displayWidth: Int,
        val displayHeight: Int,
        val rotation: Int,
        val capabilities: Int,
        val videoWidth: Int,
        val videoHeight: Int,
        val fps: Int,
        val bitrateBps: Int,
    )

    data class StreamConfig(
        val displayWidth: Int,
        val displayHeight: Int,
        val rotation: Int,
        val videoWidth: Int,
        val videoHeight: Int,
        val fps: Int,
        val bitrateBps: Int,
        val tier: Int,
    )

    data class CameraRequest(
        val facing: Int, // 0=BACK, 1=FRONT
        val active: Boolean,
        val width: Int,
        val height: Int,
        val fps: Int,
    )

    data class AuthResult(
        val status: Int,
        val message: String,
    )

    fun buildAuth(token: String): ByteArray = token.toByteArray(StandardCharsets.UTF_8)

    fun parseAuthResult(payload: ByteArray): AuthResult {
        if (payload.isEmpty()) return AuthResult(AUTH_ERROR, "Empty auth response")
        val status = payload[0].toInt() and 0xFF
        val msg = if (payload.size > 1) {
            String(payload, 1, payload.size - 1, StandardCharsets.UTF_8)
        } else {
            ""
        }
        return AuthResult(status, msg)
    }

    data class PongPayload(
        val clientTsMs: Long,
        val serverTsMs: Long,
        val sendQueueBytes: Long,
        val sendQueueMs: Int,
        val serverDropped: Int,
        val encodeFps: Float,
        val txBps: Long,
        val configuredBitrateBps: Long,
        val currentWidth: Int,
        val currentHeight: Int,
    )

    data class TouchPointer(
        val id: Int,
        val xNorm: Int, // 0..65535
        val yNorm: Int, // 0..65535
        val pressure: Int, // 0..65535
    )

    fun readFrame(input: DataInputStream, headerBuf: ByteArray): Frame {
        input.readFully(headerBuf, 0, HEADER_SIZE)
        val ver = headerBuf[0]
        if (ver != VERSION) {
            throw IllegalStateException("Unsupported protocol version: $ver")
        }
        val channel = headerBuf[1]
        val msgType = headerBuf[2]
        val flags = headerBuf[3].toInt() and 0xFF
        val seq = ((headerBuf[4].toInt() and 0xFF) shl 24) or
            ((headerBuf[5].toInt() and 0xFF) shl 16) or
            ((headerBuf[6].toInt() and 0xFF) shl 8) or
            (headerBuf[7].toInt() and 0xFF)
        val payloadLen = ((headerBuf[8].toInt() and 0xFF) shl 24) or
            ((headerBuf[9].toInt() and 0xFF) shl 16) or
            ((headerBuf[10].toInt() and 0xFF) shl 8) or
            (headerBuf[11].toInt() and 0xFF)

        if (payloadLen < 0 || payloadLen > MAX_PAYLOAD) {
            throw IllegalStateException("Invalid payload length: $payloadLen")
        }
        val payload = if (payloadLen > 0) ByteArray(payloadLen) else ByteArray(0)
        if (payloadLen > 0) {
            input.readFully(payload, 0, payloadLen)
        }
        return Frame(channel, msgType, flags, seq, payload)
    }

    fun writeFrame(
        out: DataOutputStream,
        channel: Byte,
        msgType: Byte,
        flags: Int,
        seq: Int,
        payload: ByteArray,
    ) {
        out.writeByte(VERSION.toInt())
        out.writeByte(channel.toInt())
        out.writeByte(msgType.toInt())
        out.writeByte(flags and 0xFF)
        out.writeInt(seq)
        out.writeInt(payload.size)
        if (payload.isNotEmpty()) {
            out.write(payload)
        }
        out.flush()
    }

    fun buildHello(width: Int, height: Int, fps: Int, bitrateBps: Int, tier: Int): ByteArray {
        return ByteBuffer.allocate(10)
            .putShort(width.toShort())
            .putShort(height.toShort())
            .put(fps.toByte())
            .putInt(bitrateBps)
            .put(tier.toByte())
            .array()
    }

    fun buildSetBitrate(bitrateBps: Int): ByteArray {
        return ByteBuffer.allocate(4).putInt(bitrateBps).array()
    }

    fun buildSetStreamProfile(width: Int, height: Int, fps: Int, bitrateBps: Int, tier: Int): ByteArray {
        return ByteBuffer.allocate(10)
            .putShort(width.toShort())
            .putShort(height.toShort())
            .put(fps.toByte())
            .putInt(bitrateBps)
            .put(tier.toByte())
            .array()
    }

    fun buildTouch(actionMasked: Int, actionIndex: Int, pointers: List<TouchPointer>): ByteArray {
        val count = pointers.size.coerceAtMost(10)
        val bb = ByteBuffer.allocate(3 + count * 8)
        bb.put(actionMasked.toByte())
        bb.put(actionIndex.toByte())
        bb.put(count.toByte())
        for (i in 0 until count) {
            val p = pointers[i]
            bb.putShort(p.id.toShort())
            bb.putShort(p.xNorm.coerceIn(0, 65535).toShort())
            bb.putShort(p.yNorm.coerceIn(0, 65535).toShort())
            bb.putShort(p.pressure.coerceIn(0, 65535).toShort())
        }
        return bb.array()
    }

    fun buildKey(action: Int, keyCode: Int, metaState: Int = 0): ByteArray {
        return ByteBuffer.allocate(5)
            .put(action.toByte())
            .putShort(keyCode.toShort())
            .putShort(metaState.toShort())
            .array()
    }

    fun buildText(text: String): ByteArray = text.toByteArray(StandardCharsets.UTF_8)

    fun buildSystemAction(code: Int): ByteArray = byteArrayOf(code.toByte())

    fun buildSetAudioState(speakerEnabled: Boolean, micEnabled: Boolean): ByteArray {
        return byteArrayOf(
            if (speakerEnabled) 1 else 0,
            if (micEnabled) 1 else 0,
        )
    }

    fun buildAudioPayload(ptsUs: Long, data: ByteArray, length: Int): ByteArray {
        val out = ByteArray(8 + length)
        ByteBuffer.wrap(out, 0, 8).putLong(ptsUs)
        System.arraycopy(data, 0, out, 8, length)
        return out
    }

    fun buildCameraPayload(width: Int, height: Int, ptsUs: Long, jpeg: ByteArray): ByteArray {
        val out = ByteArray(12 + jpeg.size)
        ByteBuffer.wrap(out, 0, 12)
            .putShort(width.toShort())
            .putShort(height.toShort())
            .putLong(ptsUs)
        System.arraycopy(jpeg, 0, out, 12, jpeg.size)
        return out
    }

    fun parseCameraRequest(payload: ByteArray): CameraRequest {
        val bb = ByteBuffer.wrap(payload)
        return CameraRequest(
            facing = bb.get().toInt() and 0xFF,
            active = (bb.get().toInt() and 0xFF) != 0,
            width = bb.short.toInt() and 0xFFFF,
            height = bb.short.toInt() and 0xFFFF,
            fps = bb.get().toInt() and 0xFF,
        )
    }

    fun buildPing(clientTsMs: Long, clientRxBps: Long, clientFps: Float, clientDropped: Int): ByteArray {
        return ByteBuffer.allocate(16)
            .putLong(clientTsMs)
            .putInt(clientRxBps.coerceIn(0, Int.MAX_VALUE.toLong()).toInt())
            .putShort((clientFps * 10f).toInt().coerceIn(0, 65535).toShort())
            .putShort(clientDropped.coerceIn(0, 65535).toShort())
            .array()
    }

    fun parseHelloAck(payload: ByteArray): HelloAck {
        val bb = ByteBuffer.wrap(payload)
        return HelloAck(
            displayWidth = bb.short.toInt() and 0xFFFF,
            displayHeight = bb.short.toInt() and 0xFFFF,
            rotation = bb.get().toInt() and 0xFF,
            capabilities = bb.get().toInt() and 0xFF,
            videoWidth = bb.short.toInt() and 0xFFFF,
            videoHeight = bb.short.toInt() and 0xFFFF,
            fps = bb.get().toInt() and 0xFF,
            bitrateBps = bb.int,
        )
    }

    fun parseStreamConfig(payload: ByteArray): StreamConfig {
        val bb = ByteBuffer.wrap(payload)
        return StreamConfig(
            displayWidth = bb.short.toInt() and 0xFFFF,
            displayHeight = bb.short.toInt() and 0xFFFF,
            rotation = bb.get().toInt() and 0xFF,
            videoWidth = bb.short.toInt() and 0xFFFF,
            videoHeight = bb.short.toInt() and 0xFFFF,
            fps = bb.get().toInt() and 0xFF,
            bitrateBps = bb.int,
            tier = bb.get().toInt() and 0xFF,
        )
    }

    fun parsePong(payload: ByteArray): PongPayload {
        val bb = ByteBuffer.wrap(payload)
        return PongPayload(
            clientTsMs = bb.long,
            serverTsMs = bb.long,
            sendQueueBytes = bb.int.toLong() and 0xFFFFFFFFL,
            sendQueueMs = bb.short.toInt() and 0xFFFF,
            serverDropped = bb.short.toInt() and 0xFFFF,
            encodeFps = (bb.short.toInt() and 0xFFFF) / 10f,
            txBps = bb.int.toLong() and 0xFFFFFFFFL,
            configuredBitrateBps = bb.int.toLong() and 0xFFFFFFFFL,
            currentWidth = bb.short.toInt() and 0xFFFF,
            currentHeight = bb.short.toInt() and 0xFFFF,
        )
    }
}
