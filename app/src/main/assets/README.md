# RoomSense On-Device Assets

## Bundled 3D Humanoid Models (`models/`)
- `models/generic_humanoid.glb` — Stylized, non-identifiable generic humanoid mannequin (glTF 2.0 binary, `1.70 m` tall, feet at `Y = 0`, facing `-Z`, matte frosted-pearl PBR material, zero external textures).
- `models/generic_humanoid_nlos.glb` — Translucent frosted-amber (`alphaMode: BLEND`) silhouette variant used for inferred non-line-of-sight (NLOS) human presence detections.

## MediaPipe Pose Landmarker Bundle (Phase 5 — Offline Setup)
To keep this repository compact and free of third-party model weights, the MediaPipe `PoseLandmarker` `.task` file is not committed. RoomSense remains **100% offline** at runtime and never downloads models automatically; if the `.task` bundle is absent, the app gracefully degrades (NLOS BLE/Wi-Fi/acoustic presence estimation and the 3D Demo Room continue working normally).

Download Google's official float16 **Lite** bundle (`5,777,746 bytes`, recommended) once on your workstation and place it here:

```bash
curl -L -o app/src/main/assets/pose_landmarker_lite.task \
  https://storage.googleapis.com/mediapipe-models/pose_landmarker/pose_landmarker_lite/float16/latest/pose_landmarker_lite.task
```

*(Reference SHA-256 verified for `/float16/latest/pose_landmarker_lite.task`: `59929e1d1ee95287735ddd833b19cf4ac46d29bc7afddbbf6753c459690d574a`.)*

Optional **Full** bundle (higher accuracy, slightly higher latency):
```bash
curl -L -o app/src/main/assets/pose_landmarker_full.task \
  https://storage.googleapis.com/mediapipe-models/pose_landmarker/pose_landmarker_full/float16/latest/pose_landmarker_full.task
```

> **Side-loading without rebuilding:** You can also push either `.task` file directly to `/sdcard/Android/data/com.roomsense/files/models/` via `adb push` and tap **Rescan** inside the **Humans** inspector dialog.
