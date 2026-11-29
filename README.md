<p align="center">
  <img src="app/data/sidekick-hero.png" alt="Sidekick macOS Client and Relay Android Companion" width="100%">
</p>

# Sidekick

**Sidekick** is a macOS-native Android screen mirroring, audio streaming, and device control suite — forked from [Genymobile/scrcpy](https://github.com/Genymobile/scrcpy).

It pairs a native C/Objective-C macOS client (`Sidekick.app`), a hardened Android server (`server/`), and an Android companion app (**Relay**, `companion/`) over pinned mutual TLS 1.3 so you can mirror, control, and transfer files wirelessly or over USB with native macOS ergonomics.

> **Upstream Attribution:** Sidekick is a fork of [Genymobile/scrcpy](https://github.com/Genymobile/scrcpy), originally developed by Romain Vimont and Genymobile, licensed under the Apache License, Version 2.0. See [LICENSE](LICENSE) and [NOTICE](NOTICE).

---

## Screenshots

### Sidekick (macOS Client)

Native AppKit mirroring window with the auto-hiding HUD glass toolbar (`ui_toolbar.m`), live stream telemetry pill (`ui_hud.m`), fuzzy-search App Launcher (`⌘K`), and drag-and-drop Phone Files browser (`ui_phone_files.m`):

<p align="center">
  <img src="app/data/sidekick-macos.png" alt="Sidekick macOS app mirroring window, floating HUD toolbar, App Launcher, and Phone Files browser" width="100%">
</p>

### Relay (Android Companion)

Material 3 Jetpack Compose companion (`companion/`) for daemon arming & readiness checks, SPKI-pinned paired client management, wireless ADB revival, and security audit logging:

<p align="center">
  <img src="app/data/relay-android.png" alt="Relay Android companion app showing Status, Paired Clients, and Audit Log screens" width="100%">
</p>

---

## Features

- **Pinned mTLS 1.3 Transport:** Zero-ADB runtime mode using ECDSA P-256 mutual TLS (`TlsGate`) and automated pairing via [`scripts/scrcpy-tls-pair.sh`](scripts/scrcpy-tls-pair.sh).
- **Native macOS UI & Rendering:** AppKit floating toolbar, HUD, menu bar status item, app launcher, native Phone Files browser with drag-out, trackpad gestures, haptics, and `AVSampleBufferDisplayLayer` video rendering (`app/src/macos/ui/`).
- **Bidirectional File Transfer & Share Sheet:** Drag files to/from your Android device or use the Android system Share Sheet (`ShareToMacActivity`) to send files directly to your Mac.
- **Relay Android Companion (`companion/`):** Material 3 Jetpack Compose app for daemon status monitoring, Quick Settings tile, wireless ADB discovery/pairing, Wi-Fi P2P / BLE handover, and Shizuku support.
- **Wireless A/V & Handover Tuning:** Expanded audio/video jitter cushions, drift deadband tuning, and seamless network handover (`handover_proxy`). See [NETWORKING_OPTIMIZATION.md](NETWORKING_OPTIMIZATION.md) for benchmarks and tuning notes.

---

## Repository Layout

```text
.
├── app/            # Native macOS client (C / Objective-C / AppKit)
├── server/         # Modified Android scrcpy-server (Java)
├── companion/      # Relay Android companion app (Kotlin / Jetpack Compose)
├── scripts/        # macOS .app bundler, TLS pairing, and benchmark scripts
├── config/         # Checkstyle and Gradle configuration
├── deps/           # Vendored static dependencies
├── doc/            # scrcpy protocol and feature documentation
└── release/        # Release build helper scripts
```

---

## Prerequisites

- **macOS 14.0+** (Apple Silicon or Intel) with Xcode Command Line Tools
- **Homebrew dependencies:** `meson`, `ninja`, `pkg-config`, `ffmpeg`, `sdl3`, `openssl`
- **Android SDK & JDK 17+** (for building `server/` and `companion/`)
- **Android device** with USB Debugging enabled for initial setup/pairing

---

## Building

### 1. Build the macOS Client & Server (`meson` + `ninja`)

```bash
meson setup build --buildtype=release
ninja -C build
```

To package `Sidekick.app`:

```bash
./scripts/build-mac-app.sh
```

### 2. Build & Test Android Components (`Gradle`)

```bash
./gradlew :server:assembleRelease :companion:assembleDebug
```

Run unit tests:

```bash
# Native macOS / C tests
meson test -C build -v

# Android server & companion unit tests
./gradlew :server:testDebugUnitTest :companion:testDebugUnitTest
```

---

## Quick Start (TLS Pairing)

Connect your Android device over USB once to provision certificates and install the companion app:

```bash
./scripts/scrcpy-tls-pair.sh
```

Then launch `Sidekick.app` or run the CLI client directly:

```bash
./build/app/scrcpy --tls --audio-buffer=80 --video-buffer=25
```

---

## License

Licensed under the [Apache License, Version 2.0](LICENSE).
See [NOTICE](NOTICE) for upstream [Genymobile/scrcpy](https://github.com/Genymobile/scrcpy) attribution.
