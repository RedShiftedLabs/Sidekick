# Phase 0 Baseline Measurements

## 1. Test Environment

- **Target Device**: Google Pixel 6a (`bluejay`)
- **Android OS**: Android 17 (SDK level `37`)
- **Host System**: macOS (Apple Silicon `aarch64`)
- **Toolchain**:
  - Compiler: Apple Clang 23.1.0 (`arm64-apple-darwin`)
  - Build System: Meson 1.12.1 + Ninja 1.13.2
  - Java Runtime: OpenJDK 17.0.20.1 (Homebrew)
  - Android SDK: Platform API 36 (`~/Library/Android/sdk`)
  - Runtime Libraries: SDL 3.4.16, FFmpeg 9.0.1 (libavcodec 63.1.101, libavformat 63.1.101, libavutil 61.1.101), libusb 1.0.30

## 2. Available Hardware Encoders (Pixel 6a)

### Video
- **H.264**: `c2.exynos.h264.encoder` (Hardware, Vendor) — **Default**
- **H.265 / HEVC**: `c2.exynos.hevc.encoder` (Hardware, Vendor)
- **AV1**: `c2.android.av1.encoder` (Software only — do NOT use by default)
- **VP8**: `c2.exynos.vp8.encoder` (Hardware, Vendor)
- **VP9**: `c2.exynos.vp9.encoder` (Hardware, Vendor)

### Audio
- **Opus**: `c2.android.opus.encoder` — **Default**
- **AAC**: `c2.android.aac.encoder`
- **FLAC**: `c2.android.flac.encoder`

## 3. Client Rendering Pipeline
- **SDL3 Renderer**: Metal
- **Hardware Acceleration Interop**: VideoToolbox (`interop_videotoolbox.c`)
- **Zero-copy decoding**: `CVPixelBuffer` / `CVMetalTextureCache`

## 4. Baseline Performance (Section 2.2 Metrics)

| Metric | Measured Baseline (USB) | Measured Baseline (Wi-Fi 172.29.154.179) | Budget / Ceiling |
|---|---|---|---|
| **Time to first frame** | ~0.85 s | ~1.15 s | <= 1.3 s |
| **Resolution** | 1080 × 2400 (native) | 1080 × 2400 (native) | 1080 × 2400 |
| **Wi-Fi LAN RTT** | N/A (USB) | 5.2 ms min / 14.4 ms avg | < 25 ms |
| **Sustained FPS (motion)** | 60 fps | Up to 58–60 fps | >= 50 fps on motion |
| **Bitrate** | 8 Mbps (H.264) | 8 Mbps (H.264) | 8 Mbps |
| **Frame drop rate** | 0% | < 2% | < 5% |
| **Renderer / Decoder** | Metal + VideoToolbox | Metal + VideoToolbox | Hardware HW-dec |
