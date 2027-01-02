/**
 * Remote Phone Direct Browser Player — Session Orchestrator.
 * Connects over wss://<host>/ws/stream using Binary Protocol v1.
 */

import {
  AUTH_OK,
  CH_AUDIO_DOWN,
  CH_AUDIO_UP,
  CH_CAMERA_UP,
  CH_CONTROL,
  CH_TELEMETRY,
  CH_VIDEO,
  CAMERA_MJPEG_FRAME,
  CTRL_AUTH,
  CTRL_AUTH_RESULT,
  CTRL_CAMERA_REQUEST,
  CTRL_HELLO,
  CTRL_HELLO_ACK,
  CTRL_KEY_EVENT,
  CTRL_REQUEST_KEYFRAME,
  CTRL_SET_AUDIO_STATE,
  CTRL_SET_BITRATE,
  CTRL_SET_STREAM_PROFILE,
  CTRL_STREAM_CONFIG,
  CTRL_SYSTEM_ACTION,
  CTRL_TEXT_INPUT,
  CTRL_TOUCH_EVENT,
  SYS_BACK,
  SYS_HOME,
  SYS_RECENTS,
  TEL_PING,
  TEL_PONG,
  TOUCH_CANCEL,
  TOUCH_DOWN,
  TOUCH_MOVE,
  TOUCH_POINTER_DOWN,
  TOUCH_POINTER_UP,
  TOUCH_UP,
  buildAudioPayload,
  buildAuth,
  buildCameraPayload,
  buildHello,
  buildKey,
  buildPing,
  buildSetAudioState,
  buildSetBitrate,
  buildSetStreamProfile,
  buildSystemAction,
  buildText,
  buildTouch,
  packFrame,
  parseAudioPayload,
  parseAuthResult,
  parseCameraRequest,
  parseHelloAck,
  parsePong,
  parseStreamConfig,
  parseVideoFrame,
  unpackFrame,
} from "./protocol.js";
import { AbrController, MODES } from "./abr.js";
import { WebVideoDecoder } from "./video-decoder.js?v=2";
import { BrowserAudioBridge } from "./audio-bridge.js?v=6";
import { BrowserCameraStreamer } from "./camera-streamer.js?v=5";

// DOM elements
const canvas = document.getElementById("videoCanvas");
const stage = document.getElementById("stage");
const overlay = document.getElementById("statusOverlay");
const overlayTitle = document.getElementById("overlayTitle");
const overlaySub = document.getElementById("overlaySub");
const overlayAction = document.getElementById("overlayAction");
const audioUnlockBanner = document.getElementById("audioUnlockBanner");

const hudPill = document.getElementById("hudPill");
const hudDot = document.getElementById("hudDot");
const hudText = document.getElementById("hudText");
const statsPopover = document.getElementById("statsPopover");
const qualityPopover = document.getElementById("qualityPopover");
const qualityList = document.getElementById("qualityList");

const btnBack = document.getElementById("btnBack");
const btnHome = document.getElementById("btnHome");
const btnRecents = document.getElementById("btnRecents");
const btnSpeaker = document.getElementById("btnSpeaker");
const btnMic = document.getElementById("btnMic");
const btnCam = document.getElementById("btnCam");
const btnKeyboard = document.getElementById("btnKeyboard");
const btnQuality = document.getElementById("btnQuality");
const btnFullscreen = document.getElementById("btnFullscreen");
const btnExit = document.getElementById("btnExit");

const keyboardBar = document.getElementById("keyboardBar");
const textInput = document.getElementById("textInput");
const btnSendText = document.getElementById("btnSendText");
const btnKbBackspace = document.getElementById("btnKbBackspace");
const btnKbEnter = document.getElementById("btnKbEnter");
const toastEl = document.getElementById("toast");

// Session state
let deviceInfo = null;
let ws = null;
let authed = false;
let manualDisconnect = false;
let reconnectTimer = null;
let reconnectAttempt = 0;
let pingTimer = null;

let ctrlSeq = 0;
let pingSeq = 0;
let audioUpSeq = 0;
let camUpSeq = 0;

let rxBytesWindow = 0;
let lastRxCheckMs = performance.now();
let clientRxBps = 0;
let lastKeyframeReqMs = 0;

const abr = new AbrController("AUTO_SMOOTH");

function showToast(msg, durationMs = 2600) {
  toastEl.textContent = msg;
  toastEl.classList.add("show");
  clearTimeout(toastEl._t);
  toastEl._t = setTimeout(() => toastEl.classList.remove("show"), durationMs);
}

function setOverlay(visible, title = "", sub = "", actionLabel = "", actionCb = null) {
  overlay.classList.toggle("hidden", !visible);
  overlayTitle.textContent = title;
  overlaySub.textContent = sub;
  if (actionLabel && actionCb) {
    overlayAction.textContent = actionLabel;
    overlayAction.classList.remove("hidden");
    overlayAction.onclick = actionCb;
  } else {
    overlayAction.classList.add("hidden");
    overlayAction.onclick = null;
  }
}

function sendRaw(channel, msgType, flags, seq, payload) {
  if (!ws || ws.readyState !== WebSocket.OPEN) return;
  // Tight uplink backpressure so camera/audio never inflate TEL_PING RTT or delay touch
  if (channel === CH_CAMERA_UP && ws.bufferedAmount > 64 * 1024) {
    return;
  }
  if (channel === CH_AUDIO_UP && ws.bufferedAmount > 128 * 1024) {
    return;
  }
  ws.send(packFrame(channel, msgType, flags, seq, payload));
}

function requestKeyframe() {
  const now = performance.now();
  if (now - lastKeyframeReqMs < 350) return;
  lastKeyframeReqMs = now;
  sendRaw(CH_CONTROL, CTRL_REQUEST_KEYFRAME, 0, ++ctrlSeq, new Uint8Array(0));
}

const decoder = new WebVideoDecoder(
  canvas,
  () => requestKeyframe(),
  () => {
    setOverlay(false);
    updateToolbarState();
  }
);

const audioBridge = new BrowserAudioBridge(
  (msgType, ptsUs, bytes) => {
    if (!authed) return;
    sendRaw(CH_AUDIO_UP, msgType, 0, ++audioUpSeq, buildAudioPayload(ptsUs, bytes));
  },
  () => updateToolbarState()
);

const cameraStreamer = new BrowserCameraStreamer(
  (facing, width, height, ptsUs, jpegBytes) => {
    if (!authed) return;
    const flags = facing === 1 ? 0x01 : 0x00;
    sendRaw(CH_CAMERA_UP, CAMERA_MJPEG_FRAME, flags, ++camUpSeq, buildCameraPayload(width, height, ptsUs, jpegBytes));
  },
  (state) => {
    updateToolbarState();
    if (state.error) showToast(`Camera: ${state.error}`, 6000);
    else if (state.active) showToast(`Streaming ${state.facing === 1 ? "Front" : "Rear"} camera`);
  },
  () => (ws && ws.readyState === WebSocket.OPEN ? ws.bufferedAmount : 0)
);

function sendAudioState() {
  if (!authed) return;
  sendRaw(
    CH_CONTROL,
    CTRL_SET_AUDIO_STATE,
    0,
    ++ctrlSeq,
    buildSetAudioState(audioBridge.speakerEnabled, audioBridge.micEnabled)
  );
}

function updateToolbarState() {
  btnSpeaker.classList.toggle("active", audioBridge.speakerEnabled);
  btnSpeaker.title = audioBridge.speakerEnabled ? "Mute cloud phone audio" : "Unmute cloud phone audio";

  btnMic.classList.toggle("active", audioBridge.micEnabled);
  btnMic.classList.toggle("live", audioBridge.micEnabled);
  btnMic.title = audioBridge.micEnabled ? `Mic ON (${audioBridge.micModeLabel})` : "Enable microphone";

  const cam = cameraStreamer.getState();
  btnCam.classList.toggle("live", cam.active);
  btnCam.classList.toggle("active", cam.active);
  btnCam.title = cam.active
    ? `Camera ON (${cam.facing === 1 ? "Front" : "Rear"}, rot +${cam.extraRotDeg}°) — tap to rotate`
    : "Camera activates automatically when an app opens camera";

  btnQuality.textContent = abr.mode.shortTag;

  const needAudioUnlock = authed && audioBridge.speakerEnabled && !audioBridge.isContextRunning();
  audioUnlockBanner.classList.toggle("hidden", !needAudioUnlock);
}

function updateHud() {
  const s = abr.snapshot();
  const brMbps = (s.targetBitrateBps / 1_000_000).toFixed(1);
  const rtt = Math.round(s.rttMs);
  hudText.textContent = `${s.mode.shortTag} · ${s.tier.label} · ${brMbps}M · ${rtt}ms`;

  hudDot.className = "hud-dot";
  if (s.grade === "EXCELLENT" || s.grade === "GOOD") hudDot.classList.add("good");
  else if (s.grade === "FAIR") hudDot.classList.add("fair");
  else hudDot.classList.add("poor");

  if (!statsPopover.classList.contains("hidden")) {
    const cam = cameraStreamer.getState();
    statsPopover.innerHTML = `
      <div class="stat-row"><span>Resolution</span><b>${s.videoWidth}×${s.videoHeight}</b></div>
      <div class="stat-row"><span>FPS (enc / dec)</span><b>${s.encodeFps.toFixed(0)} / ${s.decodeFps}</b></div>
      <div class="stat-row"><span>Bitrate (target / rx)</span><b>${brMbps} / ${(s.rxBps / 1e6).toFixed(1)} Mbps</b></div>
      <div class="stat-row"><span>RTT / Min / Queue</span><b>${rtt} / ${Math.round(s.minRttMs)} / ${s.sendQueueMs} ms</b></div>
      <div class="stat-row"><span>Audio</span><b>Spk: ${audioBridge.speakerEnabled ? audioBridge.speakerModeLabel : "Off"} · Mic: ${audioBridge.micEnabled ? `${audioBridge.micModeLabel} (${audioBridge.micPacketsSent}p, ${audioBridge.micLevelPct}%)` : "Off"}</b></div>
      <div class="stat-row"><span>Camera</span><b>${cam.active ? `${cam.facing === 1 ? "Front" : "Rear"} (${cam.lastFrameKB}KB q${cam.jpegQuality}, ${cam.framesSent}f)` : (cam.error ? `Err: ${cam.error}` : "Idle")}</b></div>
      <div class="stat-row"><span>Status</span><b>${s.statusNote}</b></div>
    `;
  }
}

// ---- WebSocket Lifecycle ----

async function fetchDeviceAndConnect() {
  if (!WebVideoDecoder.isSupported()) {
    setOverlay(
      true,
      "Browser Not Supported",
      "Your browser does not support WebCodecs H.264 decoding. Use Chrome, Edge, Safari 16.4+, or the native Android app.",
      "Back to Dashboard",
      () => { location.href = "/"; }
    );
    return;
  }

  setOverlay(true, "Loading Cloud Phone…", "Checking your session and device status");
  try {
    const res = await fetch("/api/device", { credentials: "same-origin" });
    if (res.status === 401) {
      location.href = "/";
      return;
    }
    const data = await res.json();
    if (!data.device) {
      setOverlay(
        true,
        "No Cloud Phone Deployed",
        "Deploy your cloud phone from the dashboard first.",
        "Open Dashboard",
        () => { location.href = "/"; }
      );
      return;
    }
    deviceInfo = data.device;
    connectWs();
  } catch (err) {
    setOverlay(
      true,
      "Connection Error",
      err.message || "Could not load device info",
      "Retry",
      () => fetchDeviceAndConnect()
    );
  }
}

function connectWs() {
  cleanupWs();
  if (!deviceInfo) return;

  const isHib = deviceInfo.state === "hibernated" || deviceInfo.state === "stopped";
  setOverlay(
    true,
    isHib ? "Waking Cloud Phone…" : "Connecting…",
    isHib ? "Resuming from NVMe snapshot (~1–2 seconds)" : "Establishing encrypted WebSocket stream"
  );

  const proto = location.protocol === "https:" ? "wss:" : "ws:";
  const url = `${proto}//${location.host}/ws/stream`;
  ws = new WebSocket(url);
  ws.binaryType = "arraybuffer";

  ws.onopen = () => {
    setOverlay(true, "Authenticating…", "Waking device & attaching video pipeline");
    sendRaw(CH_CONTROL, CTRL_AUTH, 0, ++ctrlSeq, buildAuth(deviceInfo.pairing_token));
  };

  ws.onmessage = (ev) => {
    if (!(ev.data instanceof ArrayBuffer)) return;
    const bytes = new Uint8Array(ev.data);
    rxBytesWindow += bytes.byteLength;

    // Support 1 or multiple concatenated protocol frames per WS message
    let offset = 0;
    while (offset < bytes.byteLength) {
      const frame = unpackFrame(bytes.subarray(offset));
      if (!frame) break;
      offset += 12 + frame.payload.byteLength;
      handleFrame(frame);
    }
  };

  ws.onerror = () => {
    // Handled in onclose
  };

  ws.onclose = () => {
    const wasAuthed = authed;
    cleanupWs();
    if (manualDisconnect) return;

    reconnectAttempt++;
    const delayMs = Math.min(8000, wasAuthed ? 1200 : 1500 * reconnectAttempt);
    setOverlay(
      true,
      "Reconnecting…",
      `Stream interrupted — retrying in ${(delayMs / 1000).toFixed(1)}s`,
      "Reconnect Now",
      () => {
        clearTimeout(reconnectTimer);
        connectWs();
      }
    );
    reconnectTimer = setTimeout(connectWs, delayMs);
  };
}

function cleanupWs() {
  authed = false;
  if (pingTimer) {
    clearInterval(pingTimer);
    pingTimer = null;
  }
  cameraStreamer.stop();
  decoder.reset();
  if (ws) {
    ws.onopen = ws.onmessage = ws.onerror = ws.onclose = null;
    try { ws.close(); } catch (_) {}
    ws = null;
  }
  updateToolbarState();
}

function handleFrame(frame) {
  const { channel, msgType, flags, payload } = frame;

  if (channel === CH_VIDEO) {
    const { ptsUs, nal } = parseVideoFrame(payload);
    decoder.feed(nal, ptsUs, flags);
    return;
  }

  if (channel === CH_AUDIO_DOWN) {
    const { ptsUs, data } = parseAudioPayload(payload);
    audioBridge.feedDownlink(msgType, ptsUs, data);
    return;
  }

  if (channel === CH_TELEMETRY && msgType === TEL_PONG) {
    const now = performance.now();
    const dt = Math.max(1, now - lastRxCheckMs);
    if (dt >= 200) {
      clientRxBps = (rxBytesWindow * 8 * 1000) / dt;
      rxBytesWindow = 0;
      lastRxCheckMs = now;
    }
    const pong = parsePong(payload);
    const decision = abr.onPong(pong, now, clientRxBps, decoder.getDecodeFps());
    if (decision.type === "UPDATE_BITRATE") {
      sendRaw(CH_CONTROL, CTRL_SET_BITRATE, 0, ++ctrlSeq, buildSetBitrate(decision.bitrateBps));
    } else if (decision.type === "SWITCH_PROFILE") {
      const t = decision.tier;
      sendRaw(
        CH_CONTROL,
        CTRL_SET_STREAM_PROFILE,
        0,
        ++ctrlSeq,
        buildSetStreamProfile(t.width, t.height, t.maxFps, decision.bitrateBps, t.id)
      );
    }
    updateHud();
    return;
  }

  if (channel === CH_CONTROL) {
    if (msgType === CTRL_AUTH_RESULT) {
      const res = parseAuthResult(payload);
      if (res.status !== AUTH_OK) {
        manualDisconnect = true;
        cleanupWs();
        setOverlay(
          true,
          "Authentication Failed",
          res.message || "Invalid or revoked device token",
          "Back to Dashboard",
          () => { location.href = "/"; }
        );
        return;
      }

      authed = true;
      reconnectAttempt = 0;
      const t = abr.initialTier();
      sendRaw(
        CH_CONTROL,
        CTRL_HELLO,
        0,
        ++ctrlSeq,
        buildHello(t.width, t.height, t.maxFps, abr.initialBitrateBps(), t.id)
      );
      sendAudioState();
      startPingLoop();
      updateToolbarState();
      setOverlay(true, "Starting Video…", "Waiting for first keyframe");
    } else if (msgType === CTRL_HELLO_ACK) {
      const ack = parseHelloAck(payload);
      abr.videoWidth = ack.videoWidth;
      abr.videoHeight = ack.videoHeight;
      updateHud();
    } else if (msgType === CTRL_STREAM_CONFIG) {
      const cfg = parseStreamConfig(payload);
      abr.videoWidth = cfg.videoWidth;
      abr.videoHeight = cfg.videoHeight;
      updateHud();
    } else if (msgType === CTRL_CAMERA_REQUEST) {
      const req = parseCameraRequest(payload);
      cameraStreamer.handleCameraRequest(req);
    }
  }
}

function startPingLoop() {
  if (pingTimer) clearInterval(pingTimer);
  pingTimer = setInterval(() => {
    if (!authed) return;
    const now = performance.now();
    sendRaw(
      CH_TELEMETRY,
      TEL_PING,
      0,
      ++pingSeq,
      buildPing(now, clientRxBps, decoder.getDecodeFps(), decoder.consumeDroppedFrames())
    );
  }, 250);
}

// ---- Pointer Events Multitouch & Mouse ----

const activePointers = new Map(); // pointerId -> { id, xNorm, yNorm, pressure }
let nextSlotId = 0;
let lastMoveSentMs = 0;
let pendingMoveTimer = null;

function mapPointerToNorm(e) {
  const rect = canvas.getBoundingClientRect();
  if (rect.width <= 0 || rect.height <= 0) return null;
  const x = (e.clientX - rect.left) / rect.width;
  const y = (e.clientY - rect.top) / rect.height;
  return {
    xNorm: Math.max(0, Math.min(65535, Math.round(x * 65535))),
    yNorm: Math.max(0, Math.min(65535, Math.round(y * 65535))),
    pressure: Math.max(1, Math.min(65535, Math.round((e.pressure || 0.5) * 65535))),
  };
}

function sendTouchSnapshot(action, actionIndex) {
  if (!authed || activePointers.size === 0) return;
  const list = Array.from(activePointers.values());
  sendRaw(CH_CONTROL, CTRL_TOUCH_EVENT, 0, ++ctrlSeq, buildTouch(action, actionIndex, list));
}

function unlockAudioQuietly() {
  if (audioBridge.speakerEnabled && !audioBridge.isContextRunning()) {
    audioBridge.unlockFromGesture().then(() => updateToolbarState());
  }
}

canvas.addEventListener("pointerdown", (e) => {
  if (e.button !== 0 && e.pointerType === "mouse") return;
  e.preventDefault();
  unlockAudioQuietly();
  closePopovers();
  canvas.setPointerCapture(e.pointerId);

  const pos = mapPointerToNorm(e);
  if (!pos) return;
  const slotId = nextSlotId++ & 0x7fff;
  activePointers.set(e.pointerId, { id: slotId, ...pos });
  const list = Array.from(activePointers.keys());
  const idx = list.indexOf(e.pointerId);
  const action = activePointers.size === 1 ? TOUCH_DOWN : TOUCH_POINTER_DOWN;
  sendTouchSnapshot(action, idx);
});

canvas.addEventListener("pointermove", (e) => {
  if (!activePointers.has(e.pointerId)) return;
  e.preventDefault();
  const pos = mapPointerToNorm(e);
  if (!pos) return;
  const entry = activePointers.get(e.pointerId);
  entry.xNorm = pos.xNorm;
  entry.yNorm = pos.yNorm;
  entry.pressure = pos.pressure;

  const now = performance.now();
  if (now - lastMoveSentMs >= 14) {
    lastMoveSentMs = now;
    if (pendingMoveTimer) {
      clearTimeout(pendingMoveTimer);
      pendingMoveTimer = null;
    }
    sendTouchSnapshot(TOUCH_MOVE, 0);
  } else if (!pendingMoveTimer) {
    pendingMoveTimer = setTimeout(() => {
      pendingMoveTimer = null;
      lastMoveSentMs = performance.now();
      sendTouchSnapshot(TOUCH_MOVE, 0);
    }, 14);
  }
});

function handlePointerEnd(e, isCancel) {
  if (!activePointers.has(e.pointerId)) return;
  e.preventDefault();
  const pos = mapPointerToNorm(e);
  if (pos) {
    const entry = activePointers.get(e.pointerId);
    entry.xNorm = pos.xNorm;
    entry.yNorm = pos.yNorm;
  }
  const keys = Array.from(activePointers.keys());
  const idx = keys.indexOf(e.pointerId);
  const action = isCancel
    ? TOUCH_CANCEL
    : activePointers.size === 1
      ? TOUCH_UP
      : TOUCH_POINTER_UP;
  sendTouchSnapshot(action, Math.max(0, idx));
  activePointers.delete(e.pointerId);
  if (activePointers.size === 0) nextSlotId = 0;
}

canvas.addEventListener("pointerup", (e) => handlePointerEnd(e, false));
canvas.addEventListener("pointercancel", (e) => handlePointerEnd(e, true));
canvas.addEventListener("contextmenu", (e) => e.preventDefault());

// ---- Keyboard & Text Input ----

function sendKeyTap(androidKeyCode) {
  if (!authed) return;
  sendRaw(CH_CONTROL, CTRL_KEY_EVENT, 0, ++ctrlSeq, buildKey(0, androidKeyCode, 0));
  sendRaw(CH_CONTROL, CTRL_KEY_EVENT, 0, ++ctrlSeq, buildKey(1, androidKeyCode, 0));
}

function sendSystem(code) {
  if (!authed) return;
  unlockAudioQuietly();
  sendRaw(CH_CONTROL, CTRL_SYSTEM_ACTION, 0, ++ctrlSeq, buildSystemAction(code));
}

const KEY_MAP = {
  Backspace: 67,
  Enter: 66,
  Tab: 61,
  Escape: 4,
  ArrowUp: 19,
  ArrowDown: 20,
  ArrowLeft: 21,
  ArrowRight: 22,
  Delete: 112,
};

window.addEventListener("keydown", (e) => {
  if (!authed) return;
  if (document.activeElement === textInput) return;
  if (e.metaKey || e.ctrlKey || e.altKey) return;

  if (KEY_MAP[e.key] !== undefined) {
    e.preventDefault();
    sendKeyTap(KEY_MAP[e.key]);
  } else if (e.key.length === 1) {
    e.preventDefault();
    sendRaw(CH_CONTROL, CTRL_TEXT_INPUT, 0, ++ctrlSeq, buildText(e.key));
  }
});

function submitTextBar() {
  const val = textInput.value;
  if (val && authed) {
    sendRaw(CH_CONTROL, CTRL_TEXT_INPUT, 0, ++ctrlSeq, buildText(val));
    textInput.value = "";
  }
}

btnSendText.addEventListener("click", () => {
  submitTextBar();
  textInput.focus();
});

textInput.addEventListener("keydown", (e) => {
  if (e.key === "Enter") {
    e.preventDefault();
    if (textInput.value.length > 0) {
      submitTextBar();
    } else {
      sendKeyTap(66);
    }
  } else if (e.key === "Backspace" && textInput.value.length === 0) {
    e.preventDefault();
    sendKeyTap(67);
  }
});

btnKbBackspace.addEventListener("click", () => sendKeyTap(67));
btnKbEnter.addEventListener("click", () => {
  if (textInput.value.length > 0) submitTextBar();
  sendKeyTap(66);
});

// ---- Toolbar & Popovers ----

function closePopovers() {
  statsPopover.classList.add("hidden");
  qualityPopover.classList.add("hidden");
}

function buildQualityMenu() {
  qualityList.innerHTML = "";
  for (const mode of Object.values(MODES)) {
    const btn = document.createElement("button");
    btn.className = "q-item" + (abr.mode.id === mode.id ? " selected" : "");
    btn.textContent = mode.label;
    btn.onclick = () => {
      const dec = abr.setMode(mode.id);
      if (dec.type === "SWITCH_PROFILE" && authed) {
        const t = dec.tier;
        sendRaw(
          CH_CONTROL,
          CTRL_SET_STREAM_PROFILE,
          0,
          ++ctrlSeq,
          buildSetStreamProfile(t.width, t.height, t.maxFps, dec.bitrateBps, t.id)
        );
      }
      buildQualityMenu();
      updateToolbarState();
      updateHud();
      qualityPopover.classList.add("hidden");
    };
    qualityList.appendChild(btn);
  }
}

hudPill.addEventListener("click", (e) => {
  e.stopPropagation();
  qualityPopover.classList.add("hidden");
  statsPopover.classList.toggle("hidden");
  updateHud();
});

btnQuality.addEventListener("click", (e) => {
  e.stopPropagation();
  statsPopover.classList.add("hidden");
  buildQualityMenu();
  qualityPopover.classList.toggle("hidden");
});

btnBack.addEventListener("click", () => sendSystem(SYS_BACK));
btnHome.addEventListener("click", () => sendSystem(SYS_HOME));
btnRecents.addEventListener("click", () => sendSystem(SYS_RECENTS));

btnSpeaker.addEventListener("click", async () => {
  await audioBridge.setSpeakerEnabled(!audioBridge.speakerEnabled);
  sendAudioState();
  showToast(audioBridge.speakerEnabled ? "Speaker ON" : "Speaker muted");
});

audioUnlockBanner.addEventListener("click", async () => {
  await audioBridge.unlockFromGesture();
  updateToolbarState();
  showToast("Audio unlocked");
});

btnMic.addEventListener("click", async () => {
  try {
    await audioBridge.setMicEnabled(!audioBridge.micEnabled);
    sendAudioState();
    showToast(audioBridge.micEnabled ? `Mic ON (${audioBridge.micModeLabel})` : "Mic muted");
  } catch (err) {
    showToast(`Mic error: ${err.message}`);
  }
});

btnCam.addEventListener("click", () => {
  if (cameraStreamer.active) {
    cameraStreamer.rotate90();
    showToast(`Camera rotation +${cameraStreamer.extraRotDeg}°`);
  } else {
    showToast("Open any camera app inside your cloud phone to stream camera");
  }
});

btnKeyboard.addEventListener("click", () => {
  const show = keyboardBar.classList.toggle("hidden");
  btnKeyboard.classList.toggle("active", !show);
  if (!show) {
    textInput.focus();
  } else {
    textInput.blur();
  }
});

btnFullscreen.addEventListener("click", () => {
  if (!document.fullscreenElement) {
    document.documentElement.requestFullscreen?.().catch(() => {});
  } else {
    document.exitFullscreen?.().catch(() => {});
  }
});

btnExit.addEventListener("click", () => {
  manualDisconnect = true;
  clearTimeout(reconnectTimer);
  audioBridge.close();
  cleanupWs();
  location.href = "/";
});

document.addEventListener("visibilitychange", () => {
  if (!document.hidden && authed) {
    requestKeyframe();
  }
});

window.addEventListener("beforeunload", () => {
  manualDisconnect = true;
  audioBridge.close();
  cameraStreamer.stop();
  if (ws) try { ws.close(); } catch (_) {}
});

// Boot
buildQualityMenu();
updateToolbarState();
fetchDeviceAndConnect();
