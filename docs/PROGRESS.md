# Project Progress

## Phase 0 — Baseline
- **Completed**:
  - Initialized Git repository on `main`.
  - Configured build environment using `openjdk@17` and Android SDK 36.
  - Built unmodified server APK/JAR (`scrcpy-server`) via `./release/build_server.sh`.
  - Configured Meson build and compiled client (`app/scrcpy`) with VideoToolbox and Metal rendering on Apple Silicon.
  - Connected to Google Pixel 6a (Android 17 / SDK 37) over USB and Wi-Fi (`172.29.154.179:5555`).
  - Cataloged device hardware codecs (hw H.264 & H.265 present; AV1 software-only).
  - Measured baseline streaming performance, startup latency, and network RTT; saved to `docs/BASELINE.md`.
  - Created `NOTICE` acknowledging upstream scrcpy copyright and Apache-2.0 license.
- **Tag**: `phase-0-baseline`
- **Next**: Phase 1 — Delete Windows & Linux platform branches and files.
