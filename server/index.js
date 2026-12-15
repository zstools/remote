// z:\ba-noi\server\index.js
// Node.js 18+ / WebSocket signaling server (low-latency, zero-compression)

'use strict';

const http = require('http');
const { WebSocketServer } = require('ws');

const PORT = parseInt(process.env.PORT || '8787', 10);
const ACCESS_TOKEN = process.env.ACCESS_TOKEN || '';

// Map<pin, { host: WebSocket | null, controller: WebSocket | null, createdAt: number }>
const rooms = new Map();

function buildIceServers() {
  const servers = [
    { urls: 'stun:stun.l.google.com:19302' },
    { urls: 'stun:stun1.l.google.com:19302' },
    { urls: 'stun:stun.cloudflare.com:3478' }
  ];

  // Optional static TURN server (Coturn / Cloudflare Calls / Metered.ca)
  if (process.env.TURN_URLS) {
    const urls = process.env.TURN_URLS.split(',').map((u) => u.trim()).filter(Boolean);
    if (urls.length > 0) {
      servers.push({
        urls,
        username: process.env.TURN_USERNAME || '',
        credential: process.env.TURN_CREDENTIAL || ''
      });
    }
  }
  return servers;
}

const server = http.createServer((req, res) => {
  res.setHeader('Access-Control-Allow-Origin', '*');
  res.setHeader('Access-Control-Allow-Methods', 'GET, OPTIONS');
  res.setHeader('Access-Control-Allow-Headers', 'Content-Type, Authorization');

  if (req.method === 'OPTIONS') {
    res.writeHead(204);
    res.end();
    return;
  }

  if (req.url === '/health') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ ok: true, rooms: rooms.size, uptime: Math.floor(process.uptime()) }));
    return;
  }

  if (req.url === '/ice-servers') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ iceServers: buildIceServers() }));
    return;
  }

  res.writeHead(404, { 'Content-Type': 'text/plain' });
  res.end('Ba Noi Remote Signaling Server');
});

const wss = new WebSocketServer({
  server,
  perMessageDeflate: false, // disable zlib compression for lowest latency
  maxPayload: 256 * 1024
});

function sendJson(ws, payload) {
  if (ws && ws.readyState === ws.OPEN) {
    ws.send(JSON.stringify(payload));
  }
}

function normalizePin(pin) {
  return String(pin || '').replace(/[^0-9A-Za-z]/g, '').toUpperCase().slice(0, 12);
}

function cleanupSocket(ws) {
  const { pin, role } = ws;
  if (!pin || !rooms.has(pin)) return;

  const room = rooms.get(pin);
  if (role === 'host' && room.host === ws) {
    room.host = null;
    sendJson(room.controller, { type: 'peer-left', role: 'host' });
  } else if (role === 'controller' && room.controller === ws) {
    room.controller = null;
    sendJson(room.host, { type: 'peer-left', role: 'controller' });
  }

  if (!room.host && !room.controller) {
    rooms.delete(pin);
  }
}

wss.on('connection', (ws, req) => {
  // Disable Nagle's algorithm for immediate packet flush
  if (req.socket && typeof req.socket.setNoDelay === 'function') {
    req.socket.setNoDelay(true);
  }

  ws.isAlive = true;
  ws.pin = null;
  ws.role = null;

  ws.on('pong', () => {
    ws.isAlive = true;
  });

  ws.on('message', (raw) => {
    let msg;
    try {
      msg = JSON.parse(raw.toString('utf8'));
    } catch {
      sendJson(ws, { type: 'error', message: 'Invalid JSON' });
      return;
    }

    if (ACCESS_TOKEN && msg.type && (msg.type === 'register-host' || msg.type === 'join-controller')) {
      if (msg.token !== ACCESS_TOKEN) {
        sendJson(ws, { type: 'error', message: 'Unauthorized token' });
        ws.close(4001, 'Unauthorized');
        return;
      }
    }

    switch (msg.type) {
      case 'ping': {
        sendJson(ws, { type: 'pong', t: msg.t || Date.now() });
        break;
      }

      case 'register-host': {
        const pin = normalizePin(msg.pin);
        if (!pin) {
          sendJson(ws, { type: 'error', message: 'Missing PIN' });
          return;
        }
        cleanupSocket(ws);

        let room = rooms.get(pin);
        if (!room) {
          room = { host: null, controller: null, createdAt: Date.now() };
          rooms.set(pin, room);
        }
        if (room.host && room.host !== ws) {
          sendJson(room.host, { type: 'replaced' });
          room.host.close(4002, 'Replaced by new host');
        }

        room.host = ws;
        ws.pin = pin;
        ws.role = 'host';

        sendJson(ws, {
          type: 'registered',
          pin,
          controllerPresent: Boolean(room.controller),
          iceServers: buildIceServers()
        });

        if (room.controller) {
          sendJson(room.controller, { type: 'host-ready', pin });
          sendJson(ws, { type: 'controller-joined', pin });
        }
        break;
      }

      case 'join-controller': {
        const pin = normalizePin(msg.pin);
        if (!pin) {
          sendJson(ws, { type: 'error', message: 'Missing PIN' });
          return;
        }
        cleanupSocket(ws);

        let room = rooms.get(pin);
        if (!room) {
          room = { host: null, controller: null, createdAt: Date.now() };
          rooms.set(pin, room);
        }
        if (room.controller && room.controller !== ws) {
          sendJson(room.controller, { type: 'replaced' });
          room.controller.close(4003, 'Replaced by new controller');
        }

        room.controller = ws;
        ws.pin = pin;
        ws.role = 'controller';

        sendJson(ws, {
          type: 'joined',
          pin,
          hostPresent: Boolean(room.host),
          iceServers: buildIceServers()
        });

        if (room.host) {
          sendJson(room.host, { type: 'controller-joined', pin });
        }
        break;
      }

      case 'offer':
      case 'answer':
      case 'ice-candidate':
      case 'renegotiate': {
        if (!ws.pin || !rooms.has(ws.pin)) {
          sendJson(ws, { type: 'error', message: 'Not in a room' });
          return;
        }
        const room = rooms.get(ws.pin);
        const target = ws.role === 'host' ? room.controller : room.host;
        if (target) {
          sendJson(target, msg);
        }
        break;
      }

      default:
        sendJson(ws, { type: 'error', message: `Unknown type: ${msg.type}` });
    }
  });

  ws.on('close', () => cleanupSocket(ws));
  ws.on('error', () => cleanupSocket(ws));
});

// 15s heartbeat to keep Render/Fly.io proxies alive and prune dead sockets
const heartbeat = setInterval(() => {
  for (const ws of wss.clients) {
    if (!ws.isAlive) {
      cleanupSocket(ws);
      ws.terminate();
      continue;
    }
    ws.isAlive = false;
    ws.ping();
  }
}, 15000);

wss.on('close', () => clearInterval(heartbeat));

server.listen(PORT, '0.0.0.0', () => {
  console.log(`[signaling] listening on 0.0.0.0:${PORT}`);
});
