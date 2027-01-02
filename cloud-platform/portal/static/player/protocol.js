/**
 * Remote Phone Binary Protocol v1 (Browser ES module).
 * Wire-identical to android-client/Protocol.kt and cloud-platform/gateway/gateway.py.
 */

export const PROTO_VERSION = 0x01;
export const HEADER_SIZE = 12;

export const CH_CONTROL = 0x01;
export const CH_VIDEO = 0x02;
export const CH_TELEMETRY = 0x03;
export const CH_AUDIO_DOWN = 0x04;
export const CH_AUDIO_UP = 0x05;
export const CH_CAMERA_UP = 0x07;

// Server -> Client CONTROL
export const CTRL_HELLO_ACK = 0x01;
export const CTRL_STREAM_CONFIG = 0x02;
export const CTRL_CAMERA_REQUEST = 0x03;
export const CTRL_AUTH_RESULT = 0x04;

export const AUTH_OK = 0;
export const AUTH_INVALID = 1;
export const AUTH_UNAVAILABLE = 2;
export const AUTH_ERROR = 3;

// Client -> Server CONTROL
export const CTRL_HELLO = 0x10;
export const CTRL_TOUCH_EVENT = 0x11;
export const CTRL_KEY_EVENT = 0x12;
export const CTRL_TEXT_INPUT = 0x13;
export const CTRL_SET_BITRATE = 0x14;
export const CTRL_SET_STREAM_PROFILE = 0x15;
export const CTRL_REQUEST_KEYFRAME = 0x16;
export const CTRL_SYSTEM_ACTION = 0x17;
export const CTRL_SET_AUDIO_STATE = 0x18;
export const CTRL_AUTH = 0x19;

// System actions
export const SYS_WAKE = 1;
export const SYS_SLEEP = 2;
export const SYS_HOME = 3;
export const SYS_BACK = 4;
export const SYS_RECENTS = 5;
export const SYS_NOTIFICATIONS = 6;

// Video
export const VIDEO_H264_FRAME = 0x01;
export const VIDEO_FLAG_KEYFRAME = 0x01;
export const VIDEO_FLAG_CONFIG = 0x02;

// Telemetry
export const TEL_PING = 0x01;
export const TEL_PONG = 0x02;

// Audio
export const AUDIO_OPUS_FRAME = 0x01;
export const AUDIO_PCM_FRAME = 0x02;

// Camera
export const CAMERA_MJPEG_FRAME = 0x01;

// Touch actions (matching Android MotionEvent masked codes in PROTOCOL.md)
export const TOUCH_DOWN = 0;
export const TOUCH_UP = 1;
export const TOUCH_MOVE = 2;
export const TOUCH_CANCEL = 3;
export const TOUCH_POINTER_DOWN = 5;
export const TOUCH_POINTER_UP = 6;

const textEncoder = new TextEncoder();
const textDecoder = new TextDecoder();

export function packFrame(channel, msgType, flags, seq, payload = new Uint8Array(0)) {
  const out = new Uint8Array(HEADER_SIZE + payload.byteLength);
  const dv = new DataView(out.buffer);
  dv.setUint8(0, PROTO_VERSION);
  dv.setUint8(1, channel);
  dv.setUint8(2, msgType);
  dv.setUint8(3, flags & 0xff);
  dv.setUint32(4, seq >>> 0, false);
  dv.setUint32(8, payload.byteLength >>> 0, false);
  if (payload.byteLength > 0) {
    out.set(payload, HEADER_SIZE);
  }
  return out;
}

export function unpackFrame(buf) {
  const bytes = buf instanceof Uint8Array ? buf : new Uint8Array(buf);
  if (bytes.byteLength < HEADER_SIZE) return null;
  const dv = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  const version = dv.getUint8(0);
  if (version !== PROTO_VERSION) {
    throw new Error(`Unsupported protocol version: ${version}`);
  }
  const channel = dv.getUint8(1);
  const msgType = dv.getUint8(2);
  const flags = dv.getUint8(3);
  const seq = dv.getUint32(4, false);
  const payloadLen = dv.getUint32(8, false);
  if (bytes.byteLength < HEADER_SIZE + payloadLen) return null;
  const payload = bytes.subarray(HEADER_SIZE, HEADER_SIZE + payloadLen);
  return { channel, msgType, flags, seq, payload };
}

export function buildAuth(token) {
  return textEncoder.encode(token);
}

export function parseAuthResult(payload) {
  if (!payload || payload.byteLength === 0) {
    return { status: AUTH_ERROR, message: "Empty auth response" };
  }
  const status = payload[0];
  const message = payload.byteLength > 1 ? textDecoder.decode(payload.subarray(1)) : "";
  return { status, message };
}

export function buildHello(width, height, fps, bitrateBps, tier) {
  const buf = new ArrayBuffer(10);
  const dv = new DataView(buf);
  dv.setUint16(0, width, false);
  dv.setUint16(2, height, false);
  dv.setUint8(4, fps);
  dv.setUint32(5, bitrateBps >>> 0, false);
  dv.setUint8(9, tier);
  return new Uint8Array(buf);
}

export function parseHelloAck(payload) {
  const dv = new DataView(payload.buffer, payload.byteOffset, payload.byteLength);
  return {
    displayWidth: dv.getUint16(0, false),
    displayHeight: dv.getUint16(2, false),
    rotation: dv.getUint8(4),
    capabilities: dv.getUint8(5),
    videoWidth: dv.getUint16(6, false),
    videoHeight: dv.getUint16(8, false),
    fps: dv.getUint8(10),
    bitrateBps: dv.getUint32(11, false),
  };
}

export function parseStreamConfig(payload) {
  const dv = new DataView(payload.buffer, payload.byteOffset, payload.byteLength);
  return {
    displayWidth: dv.getUint16(0, false),
    displayHeight: dv.getUint16(2, false),
    rotation: dv.getUint8(4),
    videoWidth: dv.getUint16(5, false),
    videoHeight: dv.getUint16(7, false),
    fps: dv.getUint8(9),
    bitrateBps: dv.getUint32(10, false),
    tier: dv.getUint8(14),
  };
}

export function parseCameraRequest(payload) {
  const dv = new DataView(payload.buffer, payload.byteOffset, payload.byteLength);
  return {
    facing: dv.getUint8(0), // 0=BACK, 1=FRONT
    active: dv.getUint8(1) !== 0,
    width: dv.getUint16(2, false),
    height: dv.getUint16(4, false),
    fps: dv.getUint8(6),
  };
}

export function buildSetBitrate(bitrateBps) {
  const buf = new ArrayBuffer(4);
  new DataView(buf).setUint32(0, bitrateBps >>> 0, false);
  return new Uint8Array(buf);
}

export function buildSetStreamProfile(width, height, fps, bitrateBps, tier) {
  return buildHello(width, height, fps, bitrateBps, tier);
}

export function buildSetAudioState(speakerOn, micOn) {
  return new Uint8Array([speakerOn ? 1 : 0, micOn ? 1 : 0]);
}

export function buildSystemAction(code) {
  return new Uint8Array([code & 0xff]);
}

export function buildKey(action, keyCode, metaState = 0) {
  const buf = new ArrayBuffer(5);
  const dv = new DataView(buf);
  dv.setUint8(0, action);
  dv.setUint16(1, keyCode, false);
  dv.setUint16(3, metaState, false);
  return new Uint8Array(buf);
}

export function buildText(text) {
  return textEncoder.encode(text);
}

export function buildTouch(action, actionIndex, pointers) {
  const count = Math.min(10, pointers.length);
  const buf = new ArrayBuffer(3 + count * 8);
  const dv = new DataView(buf);
  dv.setUint8(0, action);
  dv.setUint8(1, actionIndex);
  dv.setUint8(2, count);
  let off = 3;
  for (let i = 0; i < count; i++) {
    const p = pointers[i];
    dv.setUint16(off, p.id & 0xffff, false);
    dv.setUint16(off + 2, Math.max(0, Math.min(65535, p.xNorm | 0)), false);
    dv.setUint16(off + 4, Math.max(0, Math.min(65535, p.yNorm | 0)), false);
    dv.setUint16(off + 6, Math.max(0, Math.min(65535, (p.pressure ?? 65535) | 0)), false);
    off += 8;
  }
  return new Uint8Array(buf);
}

export function buildPing(clientTsMs, clientRxBps, clientFps, clientDropped) {
  const buf = new ArrayBuffer(16);
  const dv = new DataView(buf);
  dv.setBigInt64(0, BigInt(Math.round(clientTsMs)), false);
  dv.setUint32(8, Math.min(0xffffffff, Math.max(0, Math.round(clientRxBps))) >>> 0, false);
  dv.setUint16(12, Math.min(65535, Math.max(0, Math.round(clientFps * 10))), false);
  dv.setUint16(14, Math.min(65535, Math.max(0, clientDropped | 0)), false);
  return new Uint8Array(buf);
}

export function parsePong(payload) {
  const dv = new DataView(payload.buffer, payload.byteOffset, payload.byteLength);
  return {
    clientTsMs: Number(dv.getBigInt64(0, false)),
    serverTsMs: Number(dv.getBigInt64(8, false)),
    sendQueueBytes: dv.getUint32(16, false),
    sendQueueMs: dv.getUint16(20, false),
    serverDropped: dv.getUint16(22, false),
    encodeFps: dv.getUint16(24, false) / 10.0,
    txBps: dv.getUint32(26, false),
    configuredBitrateBps: dv.getUint32(30, false),
    currentWidth: dv.getUint16(34, false),
    currentHeight: dv.getUint16(36, false),
  };
}

export function parseVideoFrame(payload) {
  const dv = new DataView(payload.buffer, payload.byteOffset, payload.byteLength);
  const ptsUs = Number(dv.getBigInt64(0, false));
  const encodeTsMs = dv.getUint32(8, false);
  const nal = payload.subarray(12);
  return { ptsUs, encodeTsMs, nal };
}

export function parseAudioPayload(payload) {
  const dv = new DataView(payload.buffer, payload.byteOffset, payload.byteLength);
  const ptsUs = Number(dv.getBigInt64(0, false));
  const data = payload.subarray(8);
  return { ptsUs, data };
}

export function buildAudioPayload(ptsUs, dataBytes) {
  const out = new Uint8Array(8 + dataBytes.byteLength);
  const dv = new DataView(out.buffer);
  dv.setBigInt64(0, BigInt(Math.round(ptsUs)), false);
  out.set(dataBytes, 8);
  return out;
}

export function buildCameraPayload(width, height, ptsUs, jpegBytes) {
  const out = new Uint8Array(12 + jpegBytes.byteLength);
  const dv = new DataView(out.buffer);
  dv.setUint16(0, width, false);
  dv.setUint16(2, height, false);
  dv.setBigInt64(4, BigInt(Math.round(ptsUs)), false);
  out.set(jpegBytes, 12);
  return out;
}
