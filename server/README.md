# XJCam signaling prototype

WebSocket path: `/ws`
Health endpoint: `GET /health`

## Client handshake

```json
{"type":"hello","role":"device","deviceId":"car-001","token":"<device-token>"}
```

or

```json
{"type":"hello","role":"phone","token":"<phone-token>"}
```

## Phone messages

```json
{"type":"watch_start","deviceId":"car-001"}
{"type":"watch_stop"}
```

## Device messages

```json
{"type":"push_started","sessionId":"<session-id>"}
{"type":"push_stopped","sessionId":"<session-id>","reason":"stopped"}
```

The server emits `start_push` and `stop_push` to the device and `watch_pending` / `watch_ready` to the phone. This is a development protocol, not the original app's protocol. The shared-token model is for a controlled test network only; production requires per-device credentials, TLS, access control, and rate limits.
