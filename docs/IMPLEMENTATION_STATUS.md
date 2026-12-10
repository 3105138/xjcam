# Implementation status

This repository is the clean-room starting point for a replacement app. It is not yet a feature-complete clone of LingShi V3.0.38.

## Included now

- `app-car`: Android Camera2 inventory diagnostic. It reports camera IDs, hardware level, lens facing, sensor orientation, supported `SurfaceTexture` sizes, AE FPS ranges, and request capabilities exposed to this package.
- `app-phone`: Android HLS playback shell using Media3. It can play a supplied HLS URL.
- `server`: WebSocket signaling prototype with device/phone shared-token authentication, watch-start/stop control messages, session IDs, and RTMP/HLS URL generation.
- `mediamtx`: RTMP ingest and HLS playback configuration.

## Not implemented yet

- Camera2 multi-camera opening and the vehicle-specific camera-to-view mapping.
- LingShi-compatible GL/Atlas rendering and its exact output dimensions/layout.
- The single-file MP4 recorder, segment rotation, SQLite index, quota/lock/mark handling, and crash recovery.
- The car-side RTMP publisher and its connection to the recorder's encoded output.
- The phone-side WebSocket client and automatic session-to-HLS playback flow.
- Production authentication, TLS/reverse-proxy configuration, per-device credentials, and server hardening.

## Important constraints

The LingShi APK's decompiled implementation is not copied into this repository. This is an independent implementation based on observed behavior and public Android APIs. The actual four-camera access path may depend on Geely vehicle HAL permissions, signature permissions, or a vendor service. A normal app package may not receive the same access as LingShi.

The initial car diagnostic app is intentionally read-only: it enumerates cameras visible to `com.xjcam.car`; it does not open/record from them. This is the first compatibility gate. A successful inventory does not by itself prove simultaneous access or recording support.

The signaling protocol in `server/src/index.mjs` is XJCam's own protocol. It is not claimed to be wire-compatible with the original private server.
