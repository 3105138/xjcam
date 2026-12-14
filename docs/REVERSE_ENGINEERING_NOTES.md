# LingShi V3.0.38 observations used for clean-room planning

Source APK: `灵视-V3.0.38（360视角）.apk`

SHA-256: `afaff6b2222ba8d2ba678cac3ac729c5e7e86507906b28141ac5968edc5f08a4`

These notes summarize observations from static APK analysis in the conversation. They are not a substitute for runtime traces or source code.

## Recording path (observed / inferred from DEX symbols and method references)

- Camera2 APIs are referenced: camera ID enumeration, characteristics, `openCamera`, capture request/session creation, and repeating requests.
- Per-camera worker threads and `SurfaceTexture`/`Surface`/OpenGL objects are present.
- Recorder-related symbols observed include `RecorderGl`, `LoopRecorder`, and an `atlas-encoder` output target.
- A MediaCodec H.264 encoder uses a Surface input; MP4 output is written with MediaMuxer.
- The primary LoopRecorder path was observed creating a `_panoramic.mp4` file and adding one video track.
- Temporary `.part` files and recording-segment/database/storage-management symbols are present.

## Remote path (observed / inferred from DEX symbols and strings)

- A WebSocket endpoint path `/evcam/ws` is present in the APK.
- Control message names include `start_push` and `stop_push`.
- A `LivePushRequest`-like data object contains session, push URL, dimensions, bitrate, FPS, and recording identifier fields.
- RTMP/RTMPS URL validation and RTMP sender symbols are present.
- H.264 SPS/PPS handling is present in the sender path.
- Static code includes a branch/log indicating recording is paused during remote viewing; exact timing and restoration behavior require runtime confirmation.

## Unknowns that must be tested on the vehicle

- Which physical camera IDs are visible to a newly signed package.
- Whether simultaneous camera opens are allowed for that package.
- Exact Atlas geometry, ordering, crop/rotation/mirror transforms, dimensions, and frame-rate policy.
- Whether the remote stream uses the same encoded frames as local recording or a separately configured encoder.
- Exact pause/resume state transitions and recovery behavior.
- Vendor/system permissions and signature requirements.

Do not treat inferred method/class names as a complete API contract. Do not reuse the original app's server credentials, signing secrets, or private authentication scheme.


## Target head-unit runtime finding (reported by user)

- XJCam's Camera2 inventory returned IDs 0 and 1.
- Camera ID 1 preview successfully displayed four views in one horizontal 5120x800 strip, ordered left-to-right: right mirror, rear, front, left mirror.
- Camera ID 0 preview displayed no usable image and reported preview failure. The exact Camera2 failure code/reason is not yet known.
- The current capture architecture is therefore being changed to open Camera ID 1 once and split its four horizontal regions, rather than trying to open four separate Camera2 IDs.


## Additional LingShi V3.0.38 findings

- The supplied APK contains ECARX classes ecarx.car.ECarXCar, ECarXCarPropertyManagerBase, IECarXCarProperty.Stub, an AidlVehicleSource and the Binder service name car_signal.
- DEX strings include getGearLvrIndcn (gear lever) and getDoorDrvrSts (driver door). It also refers to APVP/AOSP/VHAL property catalog sources.
- The APK declares MANAGE_EXTERNAL_STORAGE and uses StorageManager/StorageVolume methods to enumerate mounted removable volumes and read UUID, total and usable bytes. Its settings strings indicate an external quota GB and deletion of oldest ordinary recordings while preserving locked recordings.
- XJCam tries ECARX first and Android CarProperty second. Unknown numeric ECARX gear enums are not guessed; the on-device status exposes raw values/errors for confirmation. Head-unit runtime permission and signature access remain to be verified.
