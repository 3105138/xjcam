import http from 'node:http';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { WebSocketServer, WebSocket } from 'ws';

const PORT = Number(process.env.PORT ?? 8080);
const DEVICE_TOKEN = process.env.XJCAM_DEVICE_TOKEN ?? '';
const PHONE_TOKEN = process.env.XJCAM_PHONE_TOKEN ?? '';
const RTMP_PUBLIC_BASE = (process.env.RTMP_PUBLIC_BASE ?? 'rtmps://193.112.171.83:1936').replace(/\/$/, '');
const HLS_PUBLIC_BASE = (process.env.HLS_PUBLIC_BASE ?? 'https://193.112.171.83').replace(/\/$/, '');
const RTMP_PUBLISH_USER = process.env.RTMP_PUBLISH_USER ?? '';
const RTMP_PUBLISH_PASS = process.env.RTMP_PUBLISH_PASS ?? '';
const WS_PUBLIC_URL = process.env.WS_PUBLIC_URL ?? 'wss://193.112.171.83/ws';
const PHONE_TOKEN_FILE = '/srv/xjcam/data/phone-tokens.json';
const DEVICE_REGISTRATION_FILE = '/srv/xjcam/data/device-registrations.json';
const sessions = new Map();
const devices = new Map();
const registeredDevices = new Map();
const registrationAttempts = new Map();
const phones = new Map();
const pairingCodes = new Map();
const pairedPhoneTokens = new Map();

function loadPairedPhoneTokens() {
  try {
    const values = JSON.parse(fs.readFileSync(PHONE_TOKEN_FILE, 'utf8'));
    if (Array.isArray(values)) {
      for (const item of values) {
        if (typeof item?.token === 'string' && typeof item?.deviceId === 'string') {
          pairedPhoneTokens.set(item.token, item.deviceId);
        }
      }
    }
  } catch (error) {
    if (error.code !== 'ENOENT') console.error('Unable to load paired phone tokens:', error.message);
  }
}

function persistPairedPhoneTokens() {
  fs.mkdirSync(path.dirname(PHONE_TOKEN_FILE), { recursive: true, mode: 0o700 });
  const temporary = `${PHONE_TOKEN_FILE}.tmp`;
  fs.writeFileSync(temporary, JSON.stringify(
    Array.from(pairedPhoneTokens, ([token, deviceId]) => ({ token, deviceId })), null, 2
  ), { mode: 0o600 });
  fs.renameSync(temporary, PHONE_TOKEN_FILE);
  fs.chmodSync(PHONE_TOKEN_FILE, 0o600);
}

loadPairedPhoneTokens();

function loadRegisteredDevices() {
  try {
    const values = JSON.parse(fs.readFileSync(DEVICE_REGISTRATION_FILE, 'utf8'));
    if (Array.isArray(values)) {
      for (const item of values) {
        if (typeof item?.deviceId === 'string' &&
            typeof item?.installId === 'string' &&
            typeof item?.secretHash === 'string' &&
            typeof item?.token === 'string') {
          registeredDevices.set(item.deviceId, item);
        }
      }
    }
  } catch (error) {
    if (error.code !== 'ENOENT') console.error('Unable to load registered devices:', error.message);
  }
}

function persistRegisteredDevices() {
  fs.mkdirSync(path.dirname(DEVICE_REGISTRATION_FILE), { recursive: true, mode: 0o700 });
  const temporary = `${DEVICE_REGISTRATION_FILE}.tmp`;
  fs.writeFileSync(temporary, JSON.stringify(Array.from(registeredDevices.values()), null, 2),
    { mode: 0o600 });
  fs.renameSync(temporary, DEVICE_REGISTRATION_FILE);
  fs.chmodSync(DEVICE_REGISTRATION_FILE, 0o600);
}

loadRegisteredDevices();

function safeEqual(a, b) {
  const left = Buffer.from(String(a));
  const right = Buffer.from(String(b));
  return left.length === right.length && crypto.timingSafeEqual(left, right);
}
function send(ws, payload) {
  if (ws?.readyState === WebSocket.OPEN) ws.send(JSON.stringify(payload));
}
function safeId(value) {
  return typeof value === 'string' && /^[A-Za-z0-9_-]{1,80}$/.test(value);
}
function auth(role, token, deviceId = '') {
  if (role === 'device') {
    const registered = registeredDevices.get(String(deviceId));
    if (registered && safeEqual(token, registered.token)) return true;
  }
  const expected = role === 'device' ? DEVICE_TOKEN : PHONE_TOKEN;
  return expected.length >= 24 && safeEqual(token, expected);
}

function issuePairingCode(deviceId) {
  const now = Date.now();
  for (const [code, entry] of pairingCodes) {
    if (entry.expiresAt <= now) pairingCodes.delete(code);
  }
  const code = crypto.randomBytes(18).toString('base64url');
  const expiresAt = now + 3 * 60 * 1000;
  pairingCodes.set(code, { deviceId, expiresAt, uses: 0, maxUses: 20 });
  return JSON.stringify({
    app: 'xjcam',
    version: 1,
    wsUrl: WS_PUBLIC_URL,
    deviceId,
    pairingCode: code,
    expiresAt
  });
}
function sessionKey(deviceId) { return `xjcam/${deviceId}/${crypto.randomUUID()}`; }

const server = http.createServer((req, res) => {
  if (req.url === '/api/device/register' && req.method === 'POST') {
    const chunks = [];
    let bytes = 0;
    let oversized = false;
    req.on('data', chunk => {
      bytes += chunk.length;
      if (bytes > 4096) oversized = true;
      else chunks.push(chunk);
    });
    req.on('end', () => {
      if (oversized) { res.writeHead(413); res.end(); return; }
      let body;
      try { body = JSON.parse(Buffer.concat(chunks).toString('utf8')); }
      catch { res.writeHead(400); res.end(JSON.stringify({ error: 'invalid_json' })); return; }

      const installId = typeof body.installId === 'string' ? body.installId : '';
      const installSecret = typeof body.installSecret === 'string' ? body.installSecret : '';
      if (!/^[A-Fa-f0-9-]{36}$/.test(installId) || !/^[A-Fa-f0-9]{64}$/.test(installSecret)) {
        res.writeHead(400, { 'content-type': 'application/json' });
        res.end(JSON.stringify({ error: 'invalid_install_identity' }));
        return;
      }

      const forwarded = String(req.headers['x-forwarded-for'] ?? '').split(',')[0].trim();
      const ip = forwarded || req.socket.remoteAddress || 'unknown';
      const now = Date.now();
      const recent = (registrationAttempts.get(ip) ?? []).filter(time => now - time < 60 * 60 * 1000);
      if (recent.length >= 20) {
        res.writeHead(429, { 'content-type': 'application/json', 'retry-after': '3600' });
        res.end(JSON.stringify({ error: 'registration_rate_limited' }));
        return;
      }
      recent.push(now);
      registrationAttempts.set(ip, recent);

      const secretHash = crypto.createHash('sha256').update(installSecret).digest('hex');
      const existing = Array.from(registeredDevices.values()).find(item => item.installId === installId);
      if (existing) {
        if (!safeEqual(existing.secretHash, secretHash)) {
          res.writeHead(403, { 'content-type': 'application/json' });
          res.end(JSON.stringify({ error: 'install_identity_conflict' }));
          return;
        }
        res.writeHead(200, { 'content-type': 'application/json' });
        res.end(JSON.stringify({
          deviceId: existing.deviceId,
          deviceToken: existing.token,
          wsUrl: WS_PUBLIC_URL
        }));
        return;
      }

      const deviceId = `car-${crypto.randomBytes(12).toString('base64url')}`;
      const token = crypto.randomBytes(32).toString('hex');
      registeredDevices.set(deviceId, { installId, deviceId, secretHash, token });
      persistRegisteredDevices();
      res.writeHead(201, { 'content-type': 'application/json' });
      res.end(JSON.stringify({ deviceId, deviceToken: token, wsUrl: WS_PUBLIC_URL }));
    });
    return;
  }

  if (req.url === '/health' && req.method === 'GET') {
    res.writeHead(200, { 'content-type': 'application/json' });
    res.end(JSON.stringify({ ok: true, devicesOnline: devices.size, activeSessions: sessions.size }));
    return;
  }

  // MediaMTX calls this private endpoint before accepting a publisher or reader.
  if (req.url === '/mediamtx-auth' && req.method === 'POST') {
    const chunks = [];
    let bytes = 0;
    let oversized = false;
    req.on('data', chunk => {
      bytes += chunk.length;
      if (bytes > 16 * 1024) oversized = true;
      else chunks.push(chunk);
    });
    req.on('end', () => {
      if (oversized) {
        res.writeHead(413);
        res.end();
        return;
      }

      let body;
      try {
        body = JSON.parse(Buffer.concat(chunks).toString('utf8'));
      } catch {
        res.writeHead(400);
        res.end();
        return;
      }

      const requestedPath = typeof body.path === 'string' ? body.path : '';
      const activeSession = Array.from(sessions.values())
        .some(session => session.path === requestedPath);
      const validPath = requestedPath.startsWith('xjcam/');
      const validPublisher =
        body.action === 'publish' &&
        body.protocol === 'rtmp' &&
        RTMP_PUBLISH_USER.length > 0 &&
        RTMP_PUBLISH_PASS.length >= 24 &&
        safeEqual(body.user, RTMP_PUBLISH_USER) &&
        safeEqual(body.password, RTMP_PUBLISH_PASS) &&
        validPath &&
        activeSession;
      const validReader =
        body.action === 'read' &&
        body.protocol === 'hls' &&
        validPath &&
        activeSession;

      if (validPublisher || validReader) {
        res.writeHead(200, { 'content-type': 'application/json' });
        res.end('{"ok":true}');
      } else {
        // Diagnostic only: never log RTMP credentials.
        console.warn('[mediamtx-auth] rejected', JSON.stringify({
          action: body.action ?? '',
          protocol: body.protocol ?? '',
          path: requestedPath,
          activeSession,
          validPath,
          userMatch: typeof body.user === 'string' && safeEqual(body.user, RTMP_PUBLISH_USER),
          passwordMatch: typeof body.password === 'string' && safeEqual(body.password, RTMP_PUBLISH_PASS),
          configuredUser: RTMP_PUBLISH_USER.length > 0,
          configuredPasswordLength: RTMP_PUBLISH_PASS.length
        }));
        res.writeHead(401, { 'content-type': 'application/json' });
        res.end('{"error":"unauthorized"}');
      }
    });
    return;
  }

  res.writeHead(404, { 'content-type': 'application/json' });
  res.end(JSON.stringify({ error: 'not_found' }));
});
const wss = new WebSocketServer({ noServer: true, maxPayload: 64 * 1024 });
server.on('upgrade', (req, socket, head) => {
  if (req.url !== '/ws') { socket.destroy(); return; }
  wss.handleUpgrade(req, socket, head, ws => wss.emit('connection', ws, req));
});

wss.on('connection', ws => {
  ws.isAlive = true;
  ws.on('pong', () => { ws.isAlive = true; });
  ws.on('message', raw => {
    let msg;
    try { msg = JSON.parse(raw.toString()); } catch { send(ws, { type: 'error', code: 'invalid_json' }); return; }

    if (msg.type === 'hello') {
      if (!['device', 'phone'].includes(msg.role)) {
        send(ws, { type: 'error', code: 'unauthorized' });
        ws.close(1008, 'unauthorized');
        return;
      }

      let pairedDeviceId = null;
      let newlyIssuedPhoneToken = null;
      if (msg.role === 'device') {
        if (!auth('device', msg.token, msg.deviceId)) {
          send(ws, { type: 'error', code: 'unauthorized' });
          ws.close(1008, 'unauthorized');
          return;
        }
      } else {
        pairedDeviceId = pairedPhoneTokens.get(String(msg.token ?? '')) ?? null;
        const legacyPhoneAuth = auth('phone', msg.token);
        if (!pairedDeviceId && !legacyPhoneAuth) {
          const code = typeof msg.pairingCode === 'string' ? msg.pairingCode : '';
          const pending = pairingCodes.get(code);
          if (!pending || pending.expiresAt <= Date.now()) {
            if (pending) pairingCodes.delete(code);
            send(ws, { type: 'error', code: 'pairing_code_invalid_or_expired' });
            ws.close(1008, 'pairing_code_invalid_or_expired');
            return;
          }
          if (pending.uses >= pending.maxUses) {
            send(ws, { type: 'error', code: 'pairing_code_use_limit' });
            ws.close(1008, 'pairing_code_use_limit');
            return;
          }
          pending.uses += 1;
          pairedDeviceId = pending.deviceId;
          newlyIssuedPhoneToken = crypto.randomBytes(32).toString('hex');
          pairedPhoneTokens.set(newlyIssuedPhoneToken, pairedDeviceId);
          persistPairedPhoneTokens();
        }
      }

      if (msg.role === 'device') {
        if (!safeId(msg.deviceId)) { ws.close(1008, 'invalid_device_id'); return; }
        const previous = devices.get(msg.deviceId);
        if (previous && previous !== ws) {
          const previousSession = sessions.get(previous.sessionId);
          if (previousSession) {
            send(previousSession.phone, { type: 'watch_error', code: 'device_reconnected' });
            sessions.delete(previousSession.sessionId);
          }
          previous.close(4001, 'replaced_by_new_connection');
        }
        ws.role = 'device';
        ws.deviceId = msg.deviceId;
        devices.set(msg.deviceId, ws);
        send(ws, { type: 'welcome', heartbeatSeconds: 25, protocolVersion: 1 });
      } else {
        ws.role = 'phone';
        ws.phoneId = crypto.randomUUID();
        ws.deviceId = pairedDeviceId;
        ws.phoneToken = pairedDeviceId ? (newlyIssuedPhoneToken ?? String(msg.token ?? '')) : null;
        phones.set(ws.phoneId, ws);
        const welcome = { type: 'welcome', heartbeatSeconds: 25, protocolVersion: 1 };
        if (newlyIssuedPhoneToken) {
          welcome.phoneToken = newlyIssuedPhoneToken;
          welcome.deviceId = pairedDeviceId;
          welcome.paired = true;
          send(devices.get(pairedDeviceId), { type: 'phone_paired', deviceId: pairedDeviceId });
        } else if (pairedDeviceId) {
          welcome.deviceId = pairedDeviceId;
          welcome.paired = true;
        }
        send(ws, welcome);
      }
      return;
    }

    if (!ws.role) { send(ws, { type: 'error', code: 'hello_required' }); return; }

    if (ws.role === 'device' && msg.type === 'pairing_create') {
      const payload = issuePairingCode(ws.deviceId);
      send(ws, { type: 'pairing_qr', payload, expiresInSeconds: 180 });
      return;
    }

    if (ws.role === 'phone' && msg.type === 'phone_unbind') {
      if (ws.phoneToken && pairedPhoneTokens.delete(ws.phoneToken)) persistPairedPhoneTokens();
      send(ws, { type: 'phone_unbound' });
      ws.close(1000, 'phone_unbound');
      return;
    }

    if (ws.role === 'phone' && msg.type === 'watch_start') {
      if (!safeId(msg.deviceId)) { send(ws, { type: 'error', code: 'invalid_device_id' }); return; }
      // Make watch_start idempotent: repeated taps/retries from the same phone
      // must not allocate another RTMP session or send a second start_push.
      const activeSession = sessions.get(ws.sessionId);
      if (activeSession && activeSession.deviceId === msg.deviceId) {
        send(ws, {
          type: 'watch_pending',
          sessionId: activeSession.sessionId,
          deviceId: activeSession.deviceId,
          hlsUrl: activeSession.hlsUrl
        });
        return;
      }
      if (activeSession) {
        const previousDevice = devices.get(activeSession.deviceId);
        send(previousDevice, { type: 'stop_push', sessionId: activeSession.sessionId, reason: 'switch_device' });
        sessions.delete(activeSession.sessionId);
        if (previousDevice?.sessionId === activeSession.sessionId) previousDevice.sessionId = undefined;
      }
      if (ws.deviceId && ws.deviceId !== msg.deviceId) {
        send(ws, { type: 'error', code: 'device_not_bound' });
        return;
      }
      const device = devices.get(msg.deviceId);
      if (!device || device.readyState !== WebSocket.OPEN) {
        send(ws, { type: 'watch_error', code: 'device_offline', deviceId: msg.deviceId });
        return;
      }
      const currentDeviceSession = sessions.get(device.sessionId);
      if (currentDeviceSession && currentDeviceSession.phone !== ws) {
        send(ws, { type: 'watch_error', code: 'device_busy', deviceId: msg.deviceId });
        return;
      }
      const path = sessionKey(msg.deviceId);
      const sessionId = crypto.randomUUID();
      // MediaMTX requires RTMP credentials in query parameters (user/pass), not URL user-info.
      const pushUrl = `${RTMP_PUBLIC_BASE}/${path}?user=${encodeURIComponent(RTMP_PUBLISH_USER)}&pass=${encodeURIComponent(RTMP_PUBLISH_PASS)}`;
      const hlsUrl = `${HLS_PUBLIC_BASE}/${path}/index.m3u8`;
      const session = { sessionId, deviceId: msg.deviceId, phone: ws, path, hlsUrl, startedAt: Date.now() };
      sessions.set(sessionId, session);
      ws.sessionId = sessionId;
      device.sessionId = sessionId;
      send(device, { type: 'start_push', sessionId, pushUrl, width: 1280, height: 720, bitrateKbps: 1200, fps: 25 });
      send(ws, { type: 'watch_pending', sessionId, deviceId: msg.deviceId, hlsUrl });
      return;
    }

    if (ws.role === 'phone' && msg.type === 'watch_stop') {
      const session = sessions.get(ws.sessionId);
      if (session) {
        const device = devices.get(session.deviceId);
        send(device, { type: 'stop_push', sessionId: session.sessionId, reason: 'phone_requested' });
        sessions.delete(session.sessionId);
        if (device?.sessionId === session.sessionId) device.sessionId = undefined;
      }
      ws.sessionId = undefined;
      send(ws, { type: 'watch_stopped' });
      return;
    }

    if (ws.role === 'device' && msg.type === 'push_started') {
      const session = sessions.get(msg.sessionId);
      if (session && session.deviceId === ws.deviceId) send(session.phone, { type: 'watch_ready', sessionId: msg.sessionId, hlsUrl: session.hlsUrl });
      return;
    }

    if (ws.role === 'device' && msg.type === 'push_stopped') {
      const session = sessions.get(msg.sessionId);
      if (session && session.deviceId === ws.deviceId) {
        send(session.phone, { type: 'watch_stopped', sessionId: msg.sessionId, reason: msg.reason ?? 'device_stopped' });
        sessions.delete(msg.sessionId);
        if (ws.sessionId === msg.sessionId) ws.sessionId = undefined;
      }
      return;
    }

    if (ws.role === 'device' && msg.type === 'pong') { send(ws, { type: 'pong_ack' }); return; }
    send(ws, { type: 'error', code: 'unsupported_message' });
  });

  ws.on('close', () => {
    if (ws.role === 'device' && devices.get(ws.deviceId) === ws) {
      devices.delete(ws.deviceId);
      if (ws.sessionId) {
        const session = sessions.get(ws.sessionId);
        if (session) send(session.phone, { type: 'watch_error', code: 'device_disconnected' });
        sessions.delete(ws.sessionId);
      }
    }
    if (ws.role === 'phone') {
      phones.delete(ws.phoneId);
      const session = sessions.get(ws.sessionId);
      if (session) {
        const device = devices.get(session.deviceId);
        send(device, { type: 'stop_push', sessionId: session.sessionId, reason: 'phone_disconnected' });
        sessions.delete(session.sessionId);
        if (device?.sessionId === session.sessionId) device.sessionId = undefined;
      }
    }
  });
});

const heartbeat = setInterval(() => {
  for (const ws of wss.clients) {
    if (!ws.isAlive) { ws.terminate(); continue; }
    ws.isAlive = false;
    ws.ping();
  }
}, 25_000);
server.listen(PORT, '0.0.0.0', () => console.log(`XJCam signaling listening on :${PORT}`));
process.on('SIGTERM', () => { clearInterval(heartbeat); server.close(); wss.close(); });
