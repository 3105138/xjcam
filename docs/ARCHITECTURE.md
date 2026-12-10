# XJCam architecture

## Required product scope

Only the two user-requested capabilities are in scope:

1. Local recording with the same overall output model as LingShi: one synthesized MP4 output, not four separate MP4s.
2. Remote live viewing through infrastructure controlled by the owner.

360-view UI, bird's-eye visualization, membership, payments, paid time quotas, cloud archive, and unrelated vehicle features are out of scope.

## Target media path

Vehicle camera devices -> Camera2 input surfaces -> SurfaceTexture/OES textures -> EGL/OpenGL composition -> encoder input surface -> H.264 MediaCodec -> (a) MP4 muxer and (b) RTMP publisher.

The exact composition layout must be established from the original app's runtime output and the vehicle. Do not assume a generic 2x2 grid is equivalent to the original Atlas output.

## Remote path

Car app maintains an authenticated WebSocket control connection. The server creates a session and sends `start_push` with an RTMP URL and encoding constraints. The car app publishes H.264 to MediaMTX. The phone receives a playback URL and plays the HLS stream. The phone sends `watch_stop`; the server forwards `stop_push` to the car app.

The first server implementation uses separate shared device and phone tokens for development. Replace these with per-device enrollment and TLS before real deployment.

## Recording / remote interaction

The reverse-engineered APK contains a branch that pauses recording during remote viewing. For behavior parity this is the current default to investigate, not an irrevocable product requirement. Confirm the exact pause/resume timing on the car before implementing it.
