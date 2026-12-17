# RoomSense Architecture & Sensor Fusion Data Flow

## 1. Unified Coordinate Frame

All persistent spatial state lives in **`FrameId.ROOM_WORLD`**:
- **Handedness:** Right-handed
- **Units:** Metric (`1.0f` = `1.0 meter`)
- **Axes:** `+X` Right, `+Y` Up (anti-gravity), `-Z` Forward (camera viewing direction)
- Matches **ARCore**, **Google Filament**, **SceneView**, and **glTF 2.0** natively with zero axis swizzle.
- **`WorldOriginAlignment`** holds a rigid `SE(3)` transform `roomFromArCore` (default identity; updated via 4-DoF gravity-preserving `XYZ + yaw` floor snap when the user taps **Origin**, or via loop-closure relocalization in Phase 3/6).
- **Timestamp Epoch:** All `SensorFrame` timestamps use `CLOCK_BOOTTIME` (`SystemClock.elapsedRealtimeNanos()`), matching ARCore `Frame.timestamp` and Android `SensorEvent.timestamp`.

## 2. Module Dependency Graph (Acyclic DAG)

```
:app
 ├── :feature:scanner
 │    ├── :sensor:visual ──────── :core:sensors, :core:common, :core:spatial
 │    ├── :sensor:rf ──────────── :core:sensors, :core:common, :core:spatial
 │    ├── :sensor:acoustic ────── :core:sensors, :core:common, :core:spatial
 │    ├── :sensor:vision-human ── :core:sensors, :core:common, :core:spatial
 │    ├── :core:export ────────── :core:sensors, :core:common, :core:spatial
 │    ├── :core:permissions ───── :core:common ── :core:spatial (pure JVM)
 │    ├── :core:sensors ───────── :core:common ── :core:spatial
 │    ├── :core:common
 │    └── :core:spatial
 └── :core:export ─────────────── :core:sensors, :core:common, :core:spatial
```

## 3. Threading Isolation Contract

| Qualifier / Thread | Backing Executor | Priority | Exclusive Responsibility |
|---|---|---|---|
| `@MainDispatcher` (UI / Render Submission) | `Dispatchers.Main.immediate` (Filament runs its own native GL/Vulkan driver thread) | UI / Main | Compose UI, Filament/SceneView JNI calls, and `<1 ms` ARCore `onSessionUpdated` buffer extraction |
| `@SpatialFusionDispatcher` | Single-threaded daemon (`rs-spatial-1`) | `DEFAULT` | Exclusive writer to `SparseVoxelGrid` & `RoomMapEngine`; publishes immutable `RoomMapSnapshot` via `StateFlow` |
| `@VisionInferenceExecutor` | Single-threaded `ThreadPoolExecutor` (`ArrayBlockingQueue(2)`, `DiscardOldestPolicy`) | `MORE_FAVORABLE` | Phase 5 MediaPipe `PoseLandmarker` & person segmentation mask |
| `@AudioDspExecutor` | Single-threaded daemon (`rs-audio-dsp-1`, plus `rs-audio-tx` writer thread or Oboe RT callbacks) | `URGENT_AUDIO` | Phase 4 opt-in full-duplex 48 kHz FMCW chirp synthesis, capture, overlap-save complex FFT pulse compression, CA-CFAR, and micro-Doppler tracking |
| `@RfFusionDispatcher` | `Dispatchers.Default.limitedParallelism(2)` (plus 1-lane serialization in `RfFusionCoordinator` and `HandlerThread("rs-imu-sensors")` for `SensorManager`) | Default / More Favorable | Phase 3 BLE Kalman filtering, WNLS trilateration, Wi-Fi RSSI/RTT, magnetometer, IMU+barometer PDR, optional UWB probe |
| `@IoReplayDispatcher` | `Dispatchers.IO` | I/O | Phase 6 binary sensor log recording/replay and JSON/glTF 2.0 room export |

> **Backpressure rule:** `ScannerViewModel` gates submission to `@SpatialFusionDispatcher` with two drop-if-busy `AtomicBoolean`s (`frameIngestBusy` for pose/planes and `depthIngestBusy` for depth integration). `ArRoomViewport` throttles extraction to 20 Hz pose / ~6 Hz depth / 5 Hz planes / ~8 Hz subsampled YUV camera and skips copying ARCore depth or camera planes when `canAcceptDepthFrame()` / `canAcceptCameraFrame()` is `false` (including when MediaPipe's `.task` model is missing). Inside `HumanVisionCoordinator`, all inputs use atomic mailboxes + a single coalesced drain runnable on `@VisionInferenceExecutor` so `DiscardOldestPolicy` never loses a `stop()`/`reset()`/`reload` or leaves a busy flag stuck.

## 4. Structured Sensor Fusion Data Flow

1. **Stage 1 — Hardware Acquisition & Masking (Isolated Producer Threads)**
   - **1A. Visual SLAM & Planes (`ARSceneView` -> `:sensor:visual`):** Emits `SensorFrame.VisualPose` (6-DoF `Pose3D`), `SensorFrame.PlaneBatch`, and `SensorFrame.RawDepth` (16-bit mm + 8-bit confidence + pinhole intrinsics).
   - **1B. Inertial & Environmental (`:sensor:rf`):** Reads accelerometer, gyroscope, magnetometer (50–100 Hz), barometer (~5–10 Hz), and ambient light (~2 Hz) -> `SensorFrame.Imu`, `SensorFrame.Environment`.
   - **1C. RF Radios (`:sensor:rf`):** `BluetoothLeScanner` (`SCAN_MODE_LOW_LATENCY`) -> `SensorFrame.BleAdvertisement`; `WifiManager` -> `SensorFrame.WifiRssiBatch`; `WifiRttManager` (802.11mc) -> `SensorFrame.WifiRttRange`; optional `UwbManager` fallback.
   - **1D. Active Acoustic Sonar (`:sensor:acoustic`):** Full-duplex 17–22 kHz FMCW linear chirp (20–30 ms, 48 kHz) -> synchronizes on direct speaker-to-mic peak -> pulse compression (NCC / FFT de-chirp) -> `SensorFrame.AcousticEchoProfile` + micro-Doppler variance.
   - **1E. Human Vision Gate & NLOS Fusion (`:sensor:vision-human` on `@VisionInferenceExecutor`):** Runs MediaPipe `PoseLandmarker` (`RunningMode.VIDEO`, default `Delegate.CPU` with opt-in `GPU` fallback, pre-rotated upright `ARGB_8888` bitmap) -> outputs compact upright dilated `PersonMaskGrid` (used by `DepthVoxelIntegrator` via sensor→upright UV rotation to exclude human pixels before voxel integration and ray-carving), hybrid depth+monocular lifted 33-joint 3D tracks (`P1`…), `SensorFrame.HumanDetections`, and `NlosHumanPresenceEstimator` silhouettes (`N1`…) fusing personal BLE motion/variance + Wi-Fi shadowing + acoustic micro-Doppler (`1 − Π(1 − p_i)`, suppressed near active LOS tracks).
   - **1F. Recording / Replay Tap (`:core:export` on `@IoReplayDispatcher`):** `BinarySensorRecorder` receives non-blocking drop-oldest tees from ARCore pose/planes/depth, `RfFusionCoordinator.setFrameTap`, `AcousticSonarCoordinator.frames`, and `HumanVisionCoordinator` tracks into crash-safe `.rslg` v1 files (CRC-32 + per-frame zlib on payloads `≥ 256 B`, clean `0xFF` `"GLSR"` footer, zero raw RGB/PCM). `BinarySensorReplayer` substitutes for Stages 1A–1E during offline playback with `CLOCK_BOOTTIME` rebasing, `0.5×–4×` speed, pause/loop, and deterministic fast-forward seek, routing frames directly through `RoomMapEngine`, `DepthVoxelIntegrator`, `RfFusionCoordinator.injectReplayFrame`, and `AcousticSonarCoordinator.injectReplayProfile`.

2. **Stage 2 — Pre-Fusion Filtering & Pose Tracking (`@RfFusionDispatcher`)**
   - **2A. Pose Arbitrator & PDR Fallback:** Consumes `VisualPose`; when ARCore reports `LOST` / `PAUSED`, integrates IMU step/attitude PDR + barometer altitude stabilization to emit `TrackingQuality.PDR_FALLBACK` poses until ARCore relocalizes.
   - **2B. Drift & Loop-Closure Clamp:** Fuses meter-level `WifiRttRange` and saved geomagnetic fingerprints on revisit to refine `WorldOriginAlignment.roomFromArCore`.
   - **2C. BLE Signal Conditioner:** Applies single-direction outlier rejection (drops RSSI `< mean - 2σ` to suppress indoor multipath fades) -> per-device 1D Kalman filter -> buffers `(roomPose, filteredRssi)` samples -> weighted nonlinear least-squares (WNLS) synthetic-aperture 3D trilateration -> `RfNodeModel` with uncertainty radius.
   - **2D. NLOS Human Presence Estimator:** Correlates moving personal BLE devices (phone/watch/earbuds) + Wi-Fi RSSI shadowing drops + acoustic echo variance spikes -> `HumanPresenceModel(INFERRED_NLOS_SILHOUETTE)`.

3. **Stage 3 — Unified Spatial Integration (`@SpatialFusionDispatcher`)**
   - **3A. Coordinate Transform:** Live depth points and tracked planes integrate directly into the canonical grid-root frame (`ARCORE_WORLD`) using physical sensor `camera.pose` + scaled `camera.imageIntrinsics` so re-centering the floor origin never rotates or re-meshes voxels; HUD telemetry, change-log centroids, and `OrbitRoomViewport`'s root `Node` apply `WorldOriginAlignment` into `FrameId.ROOM_WORLD`.
   - **3B. `SparseVoxelGrid` (`16×16×16` SoA Chunks):**
     - Visual depth hits (confidence-weighted) + free-space ray misses update `logOdds` (`humanMasked = true` pixels are skipped so humans are never baked into geometry).
     - Acoustic echo ranges fill `VoxelSourceBits.ACOUSTIC_ECHO` hits where depth fails (darkness, glass, blank walls) and write `acousticVariance` side-channel.
     - Wi-Fi RSSI and 3-axis magnetometer write lazily allocated volumetric side-channels only for visited chunks.
   - **3C. Static Baseline & Dynamic Delta Engine:**
     - `captureBaseline()` promotes voxels with `logOdds >= occupiedThreshold` and `observationCount >= minBaselineObservations` (excluding recently human-masked voxels) into `BaselineSnapshot`.
     - `computeDiff()` emits `ADDED` (green), `REMOVED` (red ghost), and `DISTURBED` (amber pulsing zone) `VoxelDiffEntry` items + timestamped `ChangeLogEvent`s.

4. **Stage 4 — Snapshot Publication & Rendering (`@MainDispatcher` + Filament GPU Thread)**
   - **Canonical grid-root frame:** `SparseVoxelGrid`, `chunkMeshes`, `baselineMeshes`, `diffMeshes`, `changeClusters`, `planes`, `trajectoryGrid`, and `devicePoseGrid` stay in the discrete grid root frame (`ARCORE_WORLD` live). Re-centering origin mid-scan only updates `WorldOriginAlignment.roomFromArCore` (never rotating or re-meshing voxels).
   - **Incremental greedy meshing:** `RoomMapEngine` caches `ChunkMeshData` per `ChunkKey` and re-meshes only chunks whose `dirtyVersion` changed (or whose `COMPARE_DIFF` excluded-voxel membership changed), publishing immutable `RoomMapSnapshot` on `StateFlow` in O(1) on pose-only ticks.
   - `ChangeDetectionEngine` clusters `VoxelDiffEntry` via 6-connected BFS, filters `< 3` voxel speckle, computes volumes in liters, pairs plausible moved objects (`movedHint`), and emits deduplicated timestamped `ChangeLogEvent`s.
   - `ScannerViewModel` combines `RoomMapSnapshot` + `DeviceCapabilities` + `PermissionSnapshot` + local UI state (4-flow inner combine) with `RfFusionState` + `AcousticSonarState` + `HumanVisionState` + `RecordingStatus` + `ReplayPlaybackState` (5-flow inner combine, staying within Kotlin's 5-arg typed `combine` overload) into `ScannerUiState`.
   - `ArRoomViewport` renders voxel/diff `MeshNode`s at identity in `ARCORE_WORLD`; `OrbitRoomViewport` wraps grid-root geometry in one parent `Node(position, rotation)` from `originAlignment`. `rememberVoxelGeometry` disposes native Filament buffers via `engine.safeDestroyGeometry(geometry)`, and pulsing disturbance animations mount `rememberInfiniteTransition` only when active disturbed clusters exist so `FrameRatePolicy.OnDemand()` stays idle otherwise.

## 5. Voxel Grid Memory Budget (8 cm Default / 5 cm Fine)

- Each active `16×16×16` chunk (`4,096` voxels) uses `~78 KB` of primitive arrays (`logOdds`, `observationCount`, `lastUpdatedNanos`, `layerFlags`, `argbColor`).
- A typical `5 m × 4 m × 2.8 m` room only allocates surface-intersecting chunks:
  - At **8 cm** (`1.28 m` chunk edge): ~25–40 chunks ≈ **2–3 MB**.
  - At **5 cm** (`0.80 m` chunk edge): ~70–95 chunks ≈ **5.5–7.5 MB**.
- Magnetic (`+57 KB/chunk`), RF (`+24 KB/chunk`), and acoustic variance (`+16 KB/chunk`) arrays are allocated lazily only when written.

## 6. Export & Offline Recording Formats (`:core:export`)

All exports are saved to zero-permission app-private storage (`getExternalFilesDir("exports"|"recordings")`, internal `filesDir` fallback) and optionally copied via Android SAF (`CreateDocument`/`OpenDocument`) or shared locally via `FileProvider` (`${applicationId}.fileprovider`). `INTERNET` remains stripped from the merged manifest.

- **`.rslg` v1 (Binary Sensor Log, big-endian):**
  - Header: `magic("RSLG", 4 B)` | `version(u16=1)` | `flags(u16)` | `createdEpochMs(i64)` | `appVersion(u16+utf8)` | `sessionName(u16+utf8)` | `deviceLabel(u16+utf8)`.
  - Record (0..N): `frameType(u8, 1..11)` | `recordFlags(u8, bit0=zlib)` | `timestampNanos(i64)` | `storedLen(i32, ≤16 MiB)` | `crc32(i32)` | `storedPayload`.
  - Footer (clean close): `0xFF(u8)` | `frameCount(i64)` | `firstTs(i64)` | `lastTs(i64)` | `footerMagic("GLSR", 4 B)`.
  - Per-frame zlib + CRC-32 ensures truncated/corrupted tails stop safely without losing preceding frames.
- **`.roomsense.json` (Schema v1 Archive):**
  - Compact Structure-of-Arrays flat lists for `voxelKeysPacked`/`logOdds`/`observations`/`layerFlags`/`colorsArgb`, carved baseline cells (preserving `REMOVED` diffs), active disturbance variances, static baseline, `WorldOriginAlignment`, planes, grid/room trajectories, RF/Wi-Fi/Mag, acoustic markers, generic human avatars, change log, and `ROOM_WORLD` `RoomExportMetrics`. Losslessly reloadable via `RoomMapEngine.restoreRoom()`.
- **`.glb` / `.gltf` (glTF 2.0):**
  - Transforms all vertices & normals into `FrameId.ROOM_WORLD` (right-handed, Y-up, metric, `-Z` forward — zero axis swizzle).
  - 4-byte-aligned `bufferView` offsets, `UNSIGNED_SHORT` (5123) for `vertexCount < 65,535` (reserving `0xFFFF` primitive restart) and `UNSIGNED_INT` (5125) above it, exact `POSITION` `min`/`max`, unit normals, ASCII `0x20` JSON chunk padding, `0x00` BIN chunk padding, and structured node/scene `extras`.
