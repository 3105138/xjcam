# XingJianCam (XJCam)

Independent Android car-camera recorder and remote live-view project for the 2025 Geely Galaxy Xingjian 7 Exploration+.

**Current milestone: 0.1.0 — diagnostic and infrastructure prototype.** This is not yet a feature-complete replacement for LingShi V3.0.38.

## Scope

- Local recording: target is LingShi's single synthesized MP4 output model.
- Remote live viewing: own WebSocket signaling and own RTMP/HLS media server.
- No 360-view UI, bird's-eye view, membership, payments, or usage quotas.
- Camera acquisition is being independently implemented against the actual vehicle's Camera2/vendor interfaces; EVCam acquisition code is not used.

## Modules

- `app-car/`: car-side Android app. Current screen enumerates the Camera2 devices exposed to this package and exports a diagnostic JSON report.
- `app-phone/`: phone-side Android app. Current screen plays an explicitly supplied HLS URL.
- `server/`: Node.js WebSocket signaling prototype.
- `deploy/mediamtx.yml`: RTMP ingest and HLS playback server configuration.
- `docs/`: architecture and implementation status.

## Build Android apps

Requirements: JDK 17, Android SDK Platform 35, Android Gradle Plugin 8.7.3 / Gradle 8.9-compatible toolchain.

```bash
gradle :app-car:assembleDebug
gradle :app-phone:assembleDebug
```

The repository does not include a Gradle wrapper yet. Use a locally installed Gradle compatible with AGP 8.7.3, or add the wrapper from a trusted Gradle installation.

## Run the server locally

```bash
cp .env.example .env
# Replace both tokens with random values of at least 24 characters.
docker compose up -d
curl http://127.0.0.1:8080/health
```

For remote access, configure DNS, firewall, TLS, and a reverse proxy. `RTMP_PUBLIC_BASE` and `HLS_PUBLIC_BASE` must be addresses reachable from the car and phone. The example uses plain HTTP/RTMP for LAN development only; do not expose it directly to the public internet.

## Current limitations

The car app does not yet open or record from cameras. It first determines which physical camera devices the new package can see. The original app may rely on vehicle-specific privileges unavailable to a normal package. See [implementation status](docs/IMPLEMENTATION_STATUS.md) before treating this as a functional recorder.
