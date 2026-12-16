// z:\ba-noi\desktop\renderer\app.js
// Ultra-low-latency WebRTC controller: binary 9-byte real-time touch streaming + H.264 zero-B-frame + zero playout delay

'use strict';

const OP_TOUCH_DOWN = 1;
const OP_TOUCH_MOVE = 2;
const OP_TOUCH_UP = 3;
const OP_POINTER_SHOW = 4;
const OP_POINTER_HIDE = 5;

const el = {
  statusDot: document.getElementById('statusDot'),
  statusText: document.getElementById('statusText'),
  serverUrl: document.getElementById('serverUrl'),
  pinInput: document.getElementById('pinInput'),
  tokenInput: document.getElementById('tokenInput'),
  connectBtn: document.getElementById('connectBtn'),
  disconnectBtn: document.getElementById('disconnectBtn'),
  modeSwitch: document.getElementById('modeSwitch'),
  modeHint: document.getElementById('modeHint'),
  micBtn: document.getElementById('micBtn'),
  qualitySelect: document.getElementById('qualitySelect'),
  statTotal: document.getElementById('statTotal'),
  statRtt: document.getElementById('statRtt'),
  statDecode: document.getElementById('statDecode'),
  statFps: document.getElementById('statFps'),
  textInput: document.getElementById('textInput'),
  sendTextBtn: document.getElementById('sendTextBtn'),
  phoneFrame: document.getElementById('phoneFrame'),
  remoteVideo: document.getElementById('remoteVideo'),
  remoteAudio: document.getElementById('remoteAudio'),
  overlayCanvas: document.getElementById('overlayCanvas'),
  emptyOverlay: document.getElementById('emptyOverlay')
};

const STORAGE_KEY = 'banoi_remote_settings_v1';

let ws = null;
let pc = null;
let ctrlChannel = null;   // ordered: true (nav, text, quality, scroll)
let moveChannel = null;   // ordered: false, maxRetransmits: 0 (binary 9-byte touch/pointer)
let iceServers = [{ urls: 'stun:stun.l.google.com:19302' }];
let localMicStream = null;
let micEnabled = false;
let interactionMode = 'control';
let statsTimer = null;

// Stats delta tracking for exact decode & jitter buffer ms
let prevStats = {
  jitterDelay: 0,
  jitterEmitted: 0,
  decodeTime: 0,
  framesDecoded: 0
};

// Reusable 9-byte binary buffer (zero GC per mousemove)
const binBuf = new ArrayBuffer(9);
const binView = new DataView(binBuf);

// Real-time pointer tracking
let isPointerDown = false;
let lastMoveSent = 0;

// Local ripple visual feedback
const ctx = el.overlayCanvas.getContext('2d');
let ripples = [];

function loadSavedSettings() {
  try {
    const raw = localStorage.getItem(STORAGE_KEY);
    if (!raw) {
      el.serverUrl.value = 'wss://remote-ydfr.onrender.com';
      el.tokenInput.value = 'giadinh2026';
      return;
    }
    const s = JSON.parse(raw);
    el.serverUrl.value = s.serverUrl || 'wss://remote-ydfr.onrender.com';
    el.pinInput.value = s.pin || '';
    el.tokenInput.value = s.token !== undefined ? s.token : 'giadinh2026';
    if (s.quality) el.qualitySelect.value = s.quality;
  } catch {
    el.serverUrl.value = 'wss://remote-ydfr.onrender.com';
    el.tokenInput.value = 'giadinh2026';
  }
}

function saveSettings() {
  localStorage.setItem(
    STORAGE_KEY,
    JSON.stringify({
      serverUrl: el.serverUrl.value.trim(),
      pin: el.pinInput.value.trim(),
      token: el.tokenInput.value,
      quality: el.qualitySelect.value
    })
  );
}

function setStatus(state, text) {
  el.statusDot.className = `brand-dot ${state}`;
  el.statusText.textContent = text;
}

function sendControl(obj) {
  if (ctrlChannel && ctrlChannel.readyState === 'open') {
    ctrlChannel.send(JSON.stringify(obj));
  }
}

// Send 9-byte binary packet: [u8 opcode][f32 x][f32 y]
function sendBinaryTouch(opcode, x, y) {
  const ch = moveChannel && moveChannel.readyState === 'open' ? moveChannel : ctrlChannel;
  if (!ch || ch.readyState !== 'open') return;
  binView.setUint8(0, opcode);
  binView.setFloat32(1, x, false);
  binView.setFloat32(5, y, false);
  ch.send(binBuf.slice(0));
}

// Prioritize H.264 Constrained Baseline (profile-level-id=42e01f) for zero B-frames & hardware decode
function preferH264ConstrainedBaseline(sdp) {
  const lines = sdp.split('\r\n');
  const mVideoIdx = lines.findIndex((l) => l.startsWith('m=video '));
  if (mVideoIdx === -1) return sdp;

  const h264Payloads = [];
  const cbPayloads = [];

  for (const line of lines) {
    const rtpmap = /^a=rtpmap:(\d+)\s+H264\/90000/i.exec(line);
    if (rtpmap) h264Payloads.push(rtpmap[1]);
  }
  for (const pt of h264Payloads) {
    const fmtp = lines.find((l) => l.startsWith(`a=fmtp:${pt} `));
    if (fmtp && /profile-level-id=42e0/i.test(fmtp)) {
      cbPayloads.push(pt);
    }
  }

  const preferred = cbPayloads.length > 0 ? cbPayloads : h264Payloads;
  if (preferred.length === 0) return sdp;

  const parts = lines[mVideoIdx].split(' ');
  const header = parts.slice(0, 3);
  const payloads = parts.slice(3);
  const reordered = [
    ...preferred.filter((p) => payloads.includes(p)),
    ...payloads.filter((p) => !preferred.includes(p))
  ];
  lines[mVideoIdx] = [...header, ...reordered].join(' ');
  return lines.join('\r\n');
}

function cleanupPeer() {
  if (statsTimer) {
    clearInterval(statsTimer);
    statsTimer = null;
  }
  if (ctrlChannel) {
    try { ctrlChannel.close(); } catch {}
    ctrlChannel = null;
  }
  if (moveChannel) {
    try { moveChannel.close(); } catch {}
    moveChannel = null;
  }
  if (pc) {
    try { pc.close(); } catch {}
    pc = null;
  }
  prevStats = { jitterDelay: 0, jitterEmitted: 0, decodeTime: 0, framesDecoded: 0 };
  el.remoteVideo.srcObject = null;
  el.remoteAudio.srcObject = null;
  el.emptyOverlay.classList.remove('hidden');
  el.sendTextBtn.disabled = true;
  el.micBtn.disabled = true;
  el.statTotal.textContent = '-- ms';
  el.statRtt.textContent = '-- ms';
  el.statDecode.textContent = '-- ms';
  el.statFps.textContent = '--';
}

function disconnectAll() {
  cleanupPeer();
  if (ws) {
    try { ws.close(); } catch {}
    ws = null;
  }
  if (localMicStream) {
    localMicStream.getTracks().forEach((t) => t.stop());
    localMicStream = null;
    micEnabled = false;
    el.micBtn.classList.remove('active');
    el.micBtn.textContent = 'Bật Mic nói chuyện';
  }
  el.connectBtn.disabled = false;
  el.disconnectBtn.disabled = true;
  setStatus('', 'Đã ngắt kết nối');
}

function connect() {
  const url = el.serverUrl.value.trim();
  const pin = el.pinInput.value.trim();
  const token = el.tokenInput.value;

  if (!url || !pin) {
    setStatus('error', 'Nhập đủ Server URL và Mã máy bà');
    return;
  }

  saveSettings();
  disconnectAll();

  el.connectBtn.disabled = true;
  el.disconnectBtn.disabled = false;
  setStatus('connecting', 'Đang kết nối server...');

  ws = new WebSocket(url);

  ws.onopen = () => {
    setStatus('connecting', 'Đang chờ máy bà sẵn sàng...');
    ws.send(JSON.stringify({ type: 'join-controller', pin, token }));
  };

  ws.onmessage = async (event) => {
    let msg;
    try {
      msg = JSON.parse(event.data);
    } catch {
      return;
    }

    switch (msg.type) {
      case 'joined':
        if (Array.isArray(msg.iceServers) && msg.iceServers.length > 0) {
          iceServers = msg.iceServers;
        }
        if (msg.hostPresent) {
          setStatus('connecting', 'Đã thấy máy bà — đang mở luồng...');
        } else {
          setStatus('connecting', 'Đang chờ bà bấm "NHỜ CHÁU HỖ TRỢ"...');
        }
        break;

      case 'host-ready':
        setStatus('connecting', 'Máy bà vừa sẵn sàng — đang kết nối...');
        break;

      case 'offer':
        await handleOffer(msg.sdp);
        break;

      case 'ice-candidate':
        if (pc && msg.candidate) {
          try {
            await pc.addIceCandidate(new RTCIceCandidate(msg.candidate));
          } catch (err) {
            console.warn('addIceCandidate error:', err);
          }
        }
        break;

      case 'peer-left':
        cleanupPeer();
        setStatus('connecting', 'Máy bà đã ngắt — đang chờ kết nối lại...');
        break;

      case 'error':
        setStatus('error', `Lỗi: ${msg.message}`);
        break;
    }
  };

  ws.onerror = () => {
    setStatus('error', 'Không kết nối được Signaling Server');
  };

  ws.onclose = () => {
    if (el.disconnectBtn.disabled === false) {
      cleanupPeer();
      el.connectBtn.disabled = false;
      el.disconnectBtn.disabled = true;
      setStatus('', 'Mất kết nối server');
    }
  };
}

function applyZeroPlayoutDelay(receiver) {
  if (!receiver) return;
  try {
    if ('playoutDelayHint' in receiver) receiver.playoutDelayHint = 0.0;
    if ('jitterBufferTarget' in receiver) receiver.jitterBufferTarget = 0;
  } catch {
    // ignore if unsupported
  }
}

async function handleOffer(sdp) {
  cleanupPeer();

  pc = new RTCPeerConnection({
    iceServers,
    iceCandidatePoolSize: 8,
    bundlePolicy: 'max-bundle',
    rtcpMuxPolicy: 'require'
  });

  pc.onicecandidate = (e) => {
    if (e.candidate && ws && ws.readyState === WebSocket.OPEN) {
      ws.send(
        JSON.stringify({
          type: 'ice-candidate',
          candidate: {
            candidate: e.candidate.candidate,
            sdpMid: e.candidate.sdpMid,
            sdpMLineIndex: e.candidate.sdpMLineIndex
          }
        })
      );
    }
  };

  pc.onconnectionstatechange = () => {
    const st = pc.connectionState;
    if (st === 'connected') {
      setStatus('connected', 'Đã kết nối siêu mượt với máy bà');
      el.emptyOverlay.classList.add('hidden');
      el.sendTextBtn.disabled = false;
      el.micBtn.disabled = false;
      startStatsLoop();
      sendQualityPreset();
    } else if (st === 'connecting') {
      setStatus('connecting', 'Đang thiết lập P2P...');
    } else if (st === 'failed' || st === 'disconnected') {
      setStatus('error', 'Kết nối bị gián đoạn');
    }
  };

  pc.ontrack = (event) => {
    const { track, receiver } = event;
    applyZeroPlayoutDelay(receiver);
    track.onunmute = () => applyZeroPlayoutDelay(receiver);

    if (track.kind === 'video') {
      const stream = new MediaStream([track]);
      el.remoteVideo.srcObject = stream;
      el.remoteVideo.play().catch(() => {});
    } else if (track.kind === 'audio') {
      const stream = new MediaStream([track]);
      el.remoteAudio.srcObject = stream;
      el.remoteAudio.play().catch(() => {});
    }
  };

  pc.ondatachannel = (event) => {
    const ch = event.channel;
    ch.binaryType = 'arraybuffer';
    if (ch.label === 'control') {
      ctrlChannel = ch;
      ch.onopen = () => {
        el.sendTextBtn.disabled = false;
        sendQualityPreset();
      };
    } else if (ch.label === 'realtime') {
      moveChannel = ch;
    }
  };

  if (localMicStream) {
    for (const track of localMicStream.getAudioTracks()) {
      pc.addTrack(track, localMicStream);
    }
  }

  await pc.setRemoteDescription(new RTCSessionDescription({ type: 'offer', sdp }));
  const answer = await pc.createAnswer();
  const tunedSdp = preferH264ConstrainedBaseline(answer.sdp);
  await pc.setLocalDescription({ type: 'answer', sdp: tunedSdp });

  if (ws && ws.readyState === WebSocket.OPEN) {
    ws.send(JSON.stringify({ type: 'answer', sdp: tunedSdp }));
  }
}

function sendQualityPreset() {
  const preset = el.qualitySelect.value;
  const presets = {
    ultra: { width: 540, fps: 60, maxBitrateKbps: 2200 },
    fast720: { width: 720, fps: 60, maxBitrateKbps: 3500 },
    balanced: { width: 720, fps: 30, maxBitrateKbps: 2200 },
    sharp: { width: 1080, fps: 30, maxBitrateKbps: 4500 }
  };
  const cfg = presets[preset] || presets.ultra;
  sendControl({ type: 'quality', ...cfg });
}

function startStatsLoop() {
  if (statsTimer) clearInterval(statsTimer);
  statsTimer = setInterval(async () => {
    if (!pc) return;
    try {
      const stats = await pc.getStats();
      let oneWayNetMs = null;
      let fps = null;
      let jbMs = 0;
      let decMs = 0;
      let route = '--';

      stats.forEach((report) => {
        if (report.type === 'inbound-rtp' && report.kind === 'video') {
          if (typeof report.framesPerSecond === 'number') fps = Math.round(report.framesPerSecond);

          const dj = (report.jitterBufferDelay || 0) - prevStats.jitterDelay;
          const de = (report.jitterBufferEmittedCount || 0) - prevStats.jitterEmitted;
          if (de > 0) jbMs = Math.round((dj / de) * 1000);
          prevStats.jitterDelay = report.jitterBufferDelay || 0;
          prevStats.jitterEmitted = report.jitterBufferEmittedCount || 0;

          const dd = (report.totalDecodeTime || 0) - prevStats.decodeTime;
          const df = (report.framesDecoded || 0) - prevStats.framesDecoded;
          if (df > 0) decMs = Math.round((dd / df) * 1000);
          prevStats.decodeTime = report.totalDecodeTime || 0;
          prevStats.framesDecoded = report.framesDecoded || 0;
        }
        if (report.type === 'candidate-pair' && report.state === 'succeeded' && report.nominated) {
          if (typeof report.currentRoundTripTime === 'number') {
            oneWayNetMs = Math.round((report.currentRoundTripTime * 1000) / 2);
          }
          const localCand = stats.get(report.localCandidateId);
          const remoteCand = stats.get(report.remoteCandidateId);
          if (localCand && remoteCand) {
            const isRelay = localCand.candidateType === 'relay' || remoteCand.candidateType === 'relay';
            route = isRelay ? 'TURN' : 'P2P';
          }
        }
      });

      const bufAndDec = jbMs + decMs;
      const totalEst = oneWayNetMs !== null ? oneWayNetMs + bufAndDec + 18 : null;

      el.statTotal.textContent = totalEst !== null ? `~${totalEst} ms` : '-- ms';
      el.statRtt.textContent = oneWayNetMs !== null ? `${oneWayNetMs} ms` : '-- ms';
      el.statDecode.textContent = `${jbMs} + ${decMs} ms`;
      el.statFps.textContent = fps !== null ? `${fps} fps · ${route}` : route;
    } catch {
      // ignore transient getStats errors
    }
  }, 1000);
}

function getVideoRenderRect() {
  const rect = el.remoteVideo.getBoundingClientRect();
  const vw = el.remoteVideo.videoWidth;
  const vh = el.remoteVideo.videoHeight;
  if (!vw || !vh || !rect.width || !rect.height) return null;

  const videoAspect = vw / vh;
  const boxAspect = rect.width / rect.height;

  let renderW, renderH, offsetX, offsetY;
  if (videoAspect > boxAspect) {
    renderW = rect.width;
    renderH = rect.width / videoAspect;
    offsetX = rect.left;
    offsetY = rect.top + (rect.height - renderH) / 2;
  } else {
    renderH = rect.height;
    renderW = rect.height * videoAspect;
    offsetX = rect.left + (rect.width - renderW) / 2;
    offsetY = rect.top;
  }
  return { left: offsetX, top: offsetY, width: renderW, height: renderH };
}

function clientToNormalized(clientX, clientY) {
  const vr = getVideoRenderRect();
  if (!vr) return null;
  const x = (clientX - vr.left) / vr.width;
  const y = (clientY - vr.top) / vr.height;
  if (x < 0 || x > 1 || y < 0 || y > 1) return null;
  return { x, y };
}

function addLocalRipple(clientX, clientY, color) {
  const frameRect = el.phoneFrame.getBoundingClientRect();
  ripples.push({
    x: clientX - frameRect.left,
    y: clientY - frameRect.top,
    t: performance.now(),
    color
  });
}

function renderOverlay() {
  const rect = el.phoneFrame.getBoundingClientRect();
  if (el.overlayCanvas.width !== Math.floor(rect.width) || el.overlayCanvas.height !== Math.floor(rect.height)) {
    el.overlayCanvas.width = Math.floor(rect.width);
    el.overlayCanvas.height = Math.floor(rect.height);
  }

  ctx.clearRect(0, 0, el.overlayCanvas.width, el.overlayCanvas.height);
  const now = performance.now();
  ripples = ripples.filter((r) => now - r.t < 400);

  for (const r of ripples) {
    const p = (now - r.t) / 400;
    ctx.beginPath();
    ctx.arc(r.x, r.y, 8 + p * 24, 0, Math.PI * 2);
    ctx.strokeStyle = r.color.replace('ALPHA', (1 - p).toFixed(2));
    ctx.lineWidth = 3;
    ctx.stroke();
  }

  requestAnimationFrame(renderOverlay);
}
requestAnimationFrame(renderOverlay);

// Real-time continuous touch streaming (zero wait for mouseup!)
el.phoneFrame.addEventListener('contextmenu', (e) => {
  e.preventDefault();
  sendControl({ type: 'nav', action: 'back' });
});

el.phoneFrame.addEventListener('mousedown', (e) => {
  if (e.button !== 0) return;
  const pt = clientToNormalized(e.clientX, e.clientY);
  if (!pt) return;

  isPointerDown = true;
  lastMoveSent = performance.now();

  if (interactionMode === 'guide') {
    sendBinaryTouch(OP_POINTER_SHOW, pt.x, pt.y);
    addLocalRipple(e.clientX, e.clientY, 'rgba(255, 70, 70, ALPHA)');
  } else {
    // Finger touches down on phone IMMEDIATELY on mousedown
    sendBinaryTouch(OP_TOUCH_DOWN, pt.x, pt.y);
    addLocalRipple(e.clientX, e.clientY, 'rgba(63, 185, 80, ALPHA)');
  }
});

window.addEventListener('mousemove', (e) => {
  if (!isPointerDown) return;
  const now = performance.now();
  if (now - lastMoveSent < 16) return; // 60Hz stream
  lastMoveSent = now;

  const pt = clientToNormalized(e.clientX, e.clientY);
  if (!pt) return;

  if (interactionMode === 'guide') {
    sendBinaryTouch(OP_POINTER_SHOW, pt.x, pt.y);
  } else {
    sendBinaryTouch(OP_TOUCH_MOVE, pt.x, pt.y);
  }
});

window.addEventListener('mouseup', (e) => {
  if (!isPointerDown) return;
  isPointerDown = false;

  if (interactionMode === 'guide') return;

  const pt = clientToNormalized(e.clientX, e.clientY) || { x: 0.5, y: 0.5 };
  sendBinaryTouch(OP_TOUCH_UP, pt.x, pt.y);
});

// Mouse wheel -> instant vertical swipe
let wheelCooldown = 0;
el.phoneFrame.addEventListener(
  'wheel',
  (e) => {
    e.preventDefault();
    const now = performance.now();
    if (now - wheelCooldown < 110) return;
    wheelCooldown = now;

    const pt = clientToNormalized(e.clientX, e.clientY) || { x: 0.5, y: 0.5 };
    const delta = e.deltaY > 0 ? -0.22 : 0.22;
    const y2 = Math.max(0.05, Math.min(0.95, pt.y + delta));
    sendControl({
      type: 'swipe',
      x1: pt.x,
      y1: pt.y,
      x2: pt.x,
      y2,
      duration: 120
    });
  },
  { passive: false }
);

el.modeSwitch.addEventListener('click', (e) => {
  const btn = e.target.closest('.seg');
  if (!btn) return;
  interactionMode = btn.dataset.mode;
  el.modeSwitch.querySelectorAll('.seg').forEach((b) => b.classList.toggle('active', b === btn));
  if (interactionMode === 'guide') {
    el.modeHint.textContent = 'Chế độ Chỉ tay: Di chuột/bấm để hiện vòng tròn đỏ trên máy bà mà KHÔNG bấm nhầm nút.';
  } else {
    el.modeHint.textContent = 'Chạm & kéo trực tiếp theo thời gian thực (60Hz). Cuộn chuột để lướt. Chuột phải = Quay lại.';
    sendBinaryTouch(OP_POINTER_HIDE, 0, 0);
  }
});

document.querySelectorAll('.nav-btn').forEach((btn) => {
  btn.addEventListener('click', () => {
    sendControl({ type: 'nav', action: btn.dataset.action });
  });
});

function submitText() {
  const text = el.textInput.value;
  if (!text) return;
  sendControl({ type: 'text', value: text });
  el.textInput.value = '';
}
el.sendTextBtn.addEventListener('click', submitText);
el.textInput.addEventListener('keydown', (e) => {
  if (e.key === 'Enter') submitText();
});

el.qualitySelect.addEventListener('change', () => {
  saveSettings();
  sendQualityPreset();
});

el.micBtn.addEventListener('click', async () => {
  if (!micEnabled) {
    try {
      localMicStream = await navigator.mediaDevices.getUserMedia({
        audio: {
          echoCancellation: true,
          noiseSuppression: true,
          autoGainControl: true
        },
        video: false
      });
      micEnabled = true;
      el.micBtn.classList.add('active');
      el.micBtn.textContent = 'Đang bật Mic (Bấm để tắt)';
      if (pc) {
        for (const track of localMicStream.getAudioTracks()) {
          pc.addTrack(track, localMicStream);
        }
        sendControl({ type: 'audio_enable', enabled: true });
      }
    } catch {
      setStatus('error', 'Không mở được Micro trên máy tính');
    }
  } else {
    if (localMicStream) {
      localMicStream.getTracks().forEach((t) => t.stop());
      localMicStream = null;
    }
    micEnabled = false;
    el.micBtn.classList.remove('active');
    el.micBtn.textContent = 'Bật Mic nói chuyện';
    sendControl({ type: 'audio_enable', enabled: false });
  }
});

el.connectBtn.addEventListener('click', connect);
el.disconnectBtn.addEventListener('click', disconnectAll);

loadSavedSettings();
