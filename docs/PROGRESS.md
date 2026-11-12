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

## Phase 1 — Delete Windows & Linux (macOS-only transition)
- **Completed**:
  - Removed all Windows and Linux build scripts, documentation, and metadata files (`cross_win*`, `install_release.sh`, Windows resources, desktop shortcuts, completions).
  - Removed V4L2 virtual webcam, VA-API Linux HW decoding, D3D11VA Windows HW decoding, Windows command execution, and Windows console helpers.
  - Added hard check in root `meson.build` requiring `host_machine.system() == 'darwin'`.
  - Stripped `_WIN32`, `__linux__`, `HAVE_V4L2`, `HAVE_VAAPI`, `HAVE_D3D11VA` preprocessor macros from all client source files.
  - Rebuilt project with Meson + Ninja on macOS and tested streaming over USB and Wi-Fi on Pixel 6a.
  - Verified performance matches baseline (55–60 fps on motion, Metal renderer, VideoToolbox zero-copy decoder).
- **Tag**: `phase-1-mac-only`
- **Next**: Phase 2 — Transport: Replace ADB tunnel with direct, secured loopback TCP and authentication token on server.
