# XJCam architecture

## Scope

Only local recording and remote live viewing are in scope. The required local output is one synthesized MP4 file per recording segment, not one MP4 per camera. No 360-view UI or membership/payment service is included.

## Car video path

Four Camera2 IDs -> four OES textures / SurfaceTextures -> custom EGL/OpenGL compositor -> one output SurfaceTexture -> RootEncoder encoder Surface -> H.264 MediaCodec.

RootEncoder is used as an Apache-2.0 licensed streaming/recording component. Its StreamBase API supports custom VideoSource implementations and recording while streaming. XJCam provides its own multi-camera source implementation; the library is not used to access the car cameras directly.

The initial compositor is a generic 2x2 matrix. Exact camera mapping, rotation, crop and color settings require comparison against a recording made by the original app on the same vehicle.

## Local MP4 path

The same composed video source is passed to RootEncoder's RTMP Stream. The record controller writes one video-only MP4. Files are created in the app's private Movies/XJCam folder, named `yyyyMMdd_HHmmss_panoramic.mp4`, and rotated every five minutes.

## Remote path

Car app maintains an authenticated WebSocket control connection to the owner's server. The server sends `start_push` with a session ID and RTMP URL. The car publishes H.264 to MediaMTX. The phone receives `watch_ready` with an HLS URL and plays the stream with Android Media3. The phone sends `watch_stop`; server forwards `stop_push` to the car.

The XJCam signaling protocol is a new protocol, not wire-compatible with the original private server. Do not copy original server keys, device signatures or membership tokens.

## Remote / local interaction

Static analysis of the source APK showed a branch that pauses local recording during remote viewing. XJCam currently pauses its MP4 record controller while RTMP streaming and resumes it when the session stops. This matches the observed behavior but the exact original transition timing still needs on-car validation.

## Security

The included docker compose defaults are for LAN testing only. Production use requires TLS (WSS/RTMPS/HTTPS), firewalling, per-device credentials, MediaMTX authentication and rate limits. The sample shared tokens are not safe to publish or reuse.
