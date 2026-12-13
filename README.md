# XingJianCam (XJCam)

Independent car-camera recorder and remote live-view app for the 2025 Geely Galaxy Xingjian 7 Exploration+.

## Product scope

Only two capabilities are in scope:

1. The target head unit exposes a verified Camera2 ID 1 panoramic strip containing four views (right mirror, rear, front, left mirror). XJCam opens this single source and crops it into the requested 2x2 layout (top-left left-front/left mirror, top-right right-front/right mirror, bottom-left front, bottom-right rear), recording **one synthesized MP4 file per segment**. This is not four separate MP4 files.
2. Remote live viewing through an owner-controlled WebSocket signaling server and RTMP media server.

No 360-view UI, bird's-eye view, membership, payments, paid time quotas, cloud archive, or unrelated vehicle features.

## Repository modules

- `app-car/`: car-side Android app, Camera2 inventory, four-input EGL/OpenGL compositor, H.264 recording/RTMP pipeline, foreground recording service.
- `app-phone/`: phone-side Android app, WebSocket control client and HLS playback.
- `server/`: owner-hosted WebSocket device/session signaling service.
- `deploy/mediamtx.yml`: MediaMTX RTMP ingest and HLS playback configuration.
- `docs/`: architecture, reverse-engineering observations, test plan and limitations.

## Build APKs

The GitHub Actions workflow builds both debug APKs on pushes to `main` and manual dispatch:

[Android debug builds](https://github.com/3105138/xjcam/actions/workflows/android-build.yml)

Local requirements: JDK 17, Android SDK Platform 35, Gradle 8.9.

```bash
gradle :app-car:assembleDebug :app-phone:assembleDebug
```

The APK artifacts are attached to a successful workflow run under `xjcam-debug-apks`.

## Start the self-hosted server (LAN test only)

```bash
cp .env.example .env
```

Set independent random values for:

- `XJCAM_DEVICE_TOKEN`
- `XJCAM_PHONE_TOKEN`

Set `RTMP_PUBLIC_BASE` and `HLS_PUBLIC_BASE` to an IP/DNS name that both the car and phone can reach.

```bash
docker compose up -d
curl http://127.0.0.1:8080/health
```

The sample deployment exposes unencrypted RTMP/HLS and WebSocket for controlled LAN testing only. Before exposing it to the internet, add TLS/reverse proxy, firewall restrictions, per-device credentials, and MediaMTX publish/read authentication. Never reuse the example token strings.

## First car test

1. Install the car APK.
2. Grant Camera permission.
3. Tap **扫描并读取 Camera2 ID**.
4. The tested vehicle reports Camera ID 1 as a 5120x800 strip containing four views ordered right mirror, rear, front, left mirror. Camera ID 0 was enumerated but failed to preview in the user test.
5. Use Camera ID 1. Both live preview and recording use the same four-view mapping: top-left left-front, top-right right-front, bottom-left front, bottom-right rear. Each of the four raw tiles is rotated 180 degrees before display/encoding. The app writes one synthesized MP4 segment at a time under the app's Movies/XJCam directory.
6. To enable remote viewing, configure the self-hosted WebSocket URL, device ID, and device token before starting.

The compositor uses the user-confirmed 2x2 tile order. This is a camera-view arrangement, not a calibrated 360-degree bird's-eye surround-view projection.

## First phone test

1. Install the phone APK.
2. Enter the same public WebSocket endpoint, the phone token, and the car's device ID.
3. Connect to the server and tap **远程查看**.
4. The server asks the car to publish RTMP; after the car confirms, the phone opens the corresponding HLS stream.
5. Tap **停止远程查看** to end the session.

## Current limitations

This is an early independent implementation, not yet a verified replacement for LingShi V3.0.38.

- The target head unit exposes two Camera2 IDs to XJCam; ID 1 was observed to provide four camera views in one panoramic stream. ID 0 was enumerated but its preview failed. The reason for ID 0 failure remains unknown.
- The single-source four-view crop compositor is shared by the on-screen 2x2 preview and the MP4/RTMP video source. The car UI uses a left vertical control rail and a full-height right preview panel; preview rendering is stretched to the panel viewport without letterbox bars. The live preview and recording output still require on-device visual validation.
- The resolution (1280x720), frame rate (25 FPS), bit rate (2.5 Mbps) and five-minute segment interval are provisional defaults.
- Remote viewing pauses the local recording controller to match the observed original behavior; this needs real-device validation.
- The phone uses HLS playback from MediaMTX. Latency depends on network and server configuration.
- No debug build or successful runtime test should be interpreted as proof that the head unit grants four-camera access.

The original APK's decompiled code is not copied into this repository. The app is independently implemented using public Android APIs and third-party libraries with their respective licenses.
