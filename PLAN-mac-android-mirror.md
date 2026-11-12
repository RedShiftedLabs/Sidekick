# Agent Plan — Turn scrcpy into a Mac app + Android app (no terminal, no adb)

> **Audience:** the coding agent that will do the work.
> **Base:** `scrcpy-master` (scrcpy **v5.0.1**; client in `app/`, Android server in `server/`).
> **Target phone:** Google **Pixel 6a** (primary test device).
> **Target Mac:** macOS, Apple Silicon first (see "Assumptions").
> **Read this whole file before touching code. Section 2 is the most important one.**

---

## 1. Goal

Make scrcpy feel like **iPhone Mirroring**, but for Android:

| Today (scrcpy) | After this project |
|---|---|
| Run `scrcpy` in a terminal | Double-click a **native Mac app** |
| Phone connected by USB cable + `adb` installed on the Mac | Phone runs a **native Android app**; the two apps pair once and then just connect over Wi-Fi |
| SDL window with a title bar, CLI flags for everything | Phone-shaped, native-looking window; settings in a Settings screen |
| Windows + Linux + macOS builds | **macOS (client) + Android (server/app) only** |

**What changes:** UI/UX on both ends, and *how the data gets from phone to Mac* (the transport).
**What does NOT change:** the capture → encode → stream → decode → render pipeline, the wire protocol, the input-injection logic. That is the product; it already works and is fast.

> Note on scope: the original request was cut off mid-sentence at "…tell that agent to dont hinder the". It is interpreted here as **"don't hinder the existing streaming core (performance, protocol, features)"**. That is enforced in Section 2.

---

## 2. Golden rules (the agent must not break these)

### 2.1 Protected core — do not modify logic, only call it

If a change seems to require editing one of these, **stop and write down why in `docs/CORE_CHANGE_REQUESTS.md`** instead of editing. Only mechanical edits are allowed (e.g. an `#ifdef` removal, an include path, a renamed symbol).

**Mac client (`app/src/`)**

| Area | Files |
|---|---|
| Decode / demux / buffering | `decoder.c`, `demuxer.c`, `packet_merger.c`, `frame_buffer.c`, `video_regulator.c`, `clock.c`, `fps_counter.c` |
| Audio | `audio_player.c`, `audio_regulator.c`, `util/audiobuf.c` |
| Hardware decode path | `hwdec.c`, `interop/interop.c`, `interop/interop_videotoolbox.c`, `interop/interop_software.c`, `egl.c`, `opengl.c`, `texture.c` |
| Protocol | `control_msg.c`, `device_msg.c`, `receiver.c`, `controller.c` |
| Input translation | `input_manager.c`, `keyboard_sdk.c`, `mouse_sdk.c`, `mouse_capture.c`, `hid/*`, `uhid/*`, `android/*.h`, `coords.h` |
| Misc | `recorder.c`, `trait/*`, `util/*` (except where Section 6 says otherwise) |

**Android server (`server/src/main/java/com/genymobile/scrcpy/`)**

`video/`, `audio/`, `control/`, `display/`, `wrappers/`, `model/`, `util/`, `Workarounds.java`, `FakeContext.java`, `CleanUp.java`, `AsyncProcessor.java`, `device/Device.java`, `device/Streamer.java`.

The server is still launched with `app_process` as the **shell** user — that is what gives it permission to capture the screen and inject input. Do not try to "port" it to MediaProjection / AccessibilityService; that would be a rewrite and would lose features.

**The only places allowed to change on the server:**
`device/DesktopConnection.java` (transport — Section 6.2), `Options.java` (add 1–2 new options), `Server.java` (only to read those options).

### 2.2 Performance budget

Capture a baseline in Phase 0 and **re-measure after every phase**. Fail the phase if any of these regress by more than **10 %** vs baseline (same phone, same Wi-Fi, same settings):

- End-to-end latency (tap → visible change; use 240 fps phone-camera slow-mo or an on-screen timer)
- Sustained FPS at 2400×1080 / 8 Mbps / H.264
- Mac CPU % and phone CPU % while streaming for 5 minutes
- Time from pressing "Connect" to first frame

Transport rules to protect this budget:
- `TCP_NODELAY` on every socket; no Nagle.
- The relay/proxy layers (Section 6) must be **dumb byte pumps** — no parsing, no re-framing, no extra queues, no copies beyond the socket buffers. Use large (≥ 64 KB) pump buffers.
- Keep **three separate connections** (video, audio, control) exactly like today; do not multiplex them.
- Encryption must be hardware-accelerated AEAD (AES-GCM on both sides). No custom crypto.

### 2.3 Wire protocol is frozen

Byte layout of video/audio/control streams (`control_msg.c`, `ControlMessageReader.java`, `device_msg.c`, `DeviceMessageWriter.java`, packet headers) stays **bit-for-bit identical**. The **only** addition allowed is an authentication/handshake step **before** the existing "dummy byte" (Section 6.2).

### 2.4 Working rules

1. `git init` first (the zip is not a repo). One commit per task, one tag per phase (`phase-0-baseline` …).
2. Never delete something not listed in Section 4 without asking the user.
3. Keep the upstream **LICENSE** (Apache-2.0) and add a `NOTICE` file saying this is a modified derivative of Genymobile/scrcpy. **Do not ship under the name "scrcpy"** (trademark) — use the product name chosen in Section 10 for all user-visible strings, bundle IDs and icons.
4. Do not copy Apple's assets, wording, icons or the iPhone Mirroring artwork. Take *layout and behaviour inspiration* only; use original illustrations and copy.
5. Prefer small, reviewable commits. After every phase, write 5–10 lines in `docs/PROGRESS.md`: what was done, what was measured, what is next.

---

## 3. Target architecture

```
┌───────────────────────── MAC APP (SwiftUI/AppKit shell) ─────────────────────────┐
│  Onboarding · Device list · Pair · Settings · Menu bar · Phone-shaped window      │
│        │                                                                          │
│  Network layer (Swift, Network.framework): Bonjour discovery + pinned-TLS         │
│        │  3 TLS connections (video, audio, control)                               │
│  127.0.0.1 loopback relay  ← dumb byte pump, 3 ports                              │
│        │                                                                          │
│  libscrcpycore (the existing C client, CLI removed, adb removed)                  │
│    demuxer → VideoToolbox decoder → frame_buffer → render into NSView             │
│    audio demux → decoder → audio_player                                           │
│    input_manager → controller → control socket                                    │
└───────────────────────────────────────┬──────────────────────────────────────────┘
                                        │  Wi-Fi (same LAN), TLS 1.3, pinned certs
┌───────────────────────────────────────▼──────────────────────────────────────────┐
│ ANDROID APP (Kotlin + Jetpack Compose, Material 3) — Pixel 6a                     │
│  Setup wizard · Pair with Mac · Status · Foreground service · QS tile             │
│                                                                                   │
│  TLS relay service: accepts 3 connections from Mac, pumps bytes ↔ 127.0.0.1       │
│        │                                                                          │
│  On-device ADB client (libadb-android): pairs + connects to the phone's own       │
│  "Wireless debugging" adbd, starts the server — this replaces the Mac-side adb    │
│        │  CLASSPATH=…/scrcpy-server.jar app_process / com.genymobile.scrcpy.Server│
│  scrcpy-server (UNCHANGED except transport): listens on 127.0.0.1:<port>          │
│    MediaCodec H.264/H.265 · AudioRecord/playback capture · InputManager inject    │
└───────────────────────────────────────────────────────────────────────────────────┘
```

Why this shape (so the agent doesn't "improve" it away):

- **The server must keep running as `shell`** → something has to start it without a PC. Android 11+ "Wireless debugging" lets an app pair with and talk to the phone's own adbd over localhost. This is the same trick used by LADB and Shizuku-style apps. Library candidate: [`libadb-android`](https://github.com/MuntashirAkon/libadb-android/) (supports pairing + TLS). *Verify license, maintenance and Android 16 behaviour before committing to it; fallback candidates are `dadb` / `Kadb`.*
- **Android app ≠ the streamer.** The app (a normal app UID) only starts the server, secures the network side, and shows UI. Video never flows through Java/Kotlin code except as raw bytes in the relay.
- **The existing client already supports "forward" mode** (`tunnel_host` / `tunnel_port` in `options.h` and `server.h`; connection order video → audio → control in `sc_server_connect_to()` in `server.c`). The C core can therefore connect to a plain TCP endpoint with almost no change; the Mac-side Swift relay provides that endpoint and does the TLS.

---

## 4. Phase 1 — Delete Windows & Linux (pure removal)

Do this **first**, right after the Phase-0 baseline, so everything after is built on the smaller tree. Build + run on macOS after the deletion and confirm the baseline numbers are unchanged.

### 4.1 Files/dirs to delete

```
cross_win32.txt
cross_win64.txt
install_release.sh                    # Linux/Unix installer
release/build_windows.sh
release/build_linux.sh
release/package_client.sh             # re-create later for the .app/.dmg (Phase 6)
release/package_server.sh
release/generate_checksums.sh
release/verify-release*  (if present)
doc/windows.md
doc/linux.md
doc/v4l2.md
app/scrcpy-windows.rc
app/deps/adb_linux.sh
app/deps/adb_windows.sh
app/src/sys/win/                      # file.c, process.c
app/src/util/command.c                # Windows-only (meson only compiles it on win32)
app/src/v4l2_sink.c / .h              # Linux-only virtual webcam
app/src/vaapi_shim.c                  # Linux VA-API
app/src/interop/interop_vaapi.c / .h
app/src/interop/interop_d3d11va.c / .h
app/tests/test_command_windows.c
app/data/icon.ico
app/data/open_a_terminal_here.bat
app/data/scrcpy-console.desktop
app/data/scrcpy-noconsole.vbs
app/data/scrcpy.desktop
app/data/bash-completion/
app/data/zsh-completion/              # terminal-only
```

### 4.2 Files to edit (remove platform branches)

- `meson.build`, `app/meson.build`: drop the `windows` branch, `v4l2`, `vaapi`, `d3d11va` blocks and their `conf.set(...)`; drop `ws2_32`/`mingw32`; drop `libavdevice` (only V4L2 used it); keep `videotoolbox`. Make `host_machine.system() != 'darwin'` a hard `error()`.
- `meson_options.txt`: remove `v4l2`, `vaapi`, `d3d11va` options.
- Remove `_WIN32`, `__linux__`, `HAVE_V4L2`, `HAVE_VAAPI`, `HAVE_D3D11VA` blocks (keep the macOS/`else` branch) in:
  `main.c`, `cli.c` (will be deleted later anyway), `options.c`, `options.h`, `scrcpy.c`, `screen.c`, `compat.h`, `version.c`, `adb/adb.c`, `usb/scrcpy_otg.c`,
  `util/{log.c,log.h,env.c,net.c,net.h,term.c,str.c,str.h,file.h,process.h,tick.c}`, `sys/unix/file.c`.
- `release/build_macos.sh`, `release/build_common`: keep, they are the starting point for the Mac build. Remove `app/deps/adb_macos.sh` usage later (Phase 4).
- Delete Windows/Linux-only paragraphs from `README.md`, `FAQ.md`, `doc/build.md`; delete or rewrite `doc/*.md` pages that describe CLI usage (they stay as developer reference until Phase 6).

### 4.3 Leave in place for now (decision — do not delete)

- `app/src/usb/` (AOA/OTG over USB) + `libusb`: cross-platform, not Windows/Linux-specific. Build with `-Dusb=false` to cut the dependency; delete only if the user says so.
- `app/src/adb/`: **keep as a dev-only tool** until Phase 6 so you can still test server changes with a cable. It is removed from the shipped product in Phase 6.

### 4.4 Done when

- `grep -rE "_WIN32|__linux__|HAVE_V4L2|HAVE_VAAPI|HAVE_D3D11VA|windows|mingw" app meson.build release` returns nothing relevant.
- `meson setup` + `ninja` succeed on macOS; `scrcpy` (still CLI at this point) mirrors the Pixel 6a over USB with baseline performance.
- Tag `phase-1-mac-only`.

---

## 5. Phase 0 — Baseline (do before Phase 1)

1. Install toolchain: Xcode + CLT, `brew install meson ninja pkg-config ffmpeg sdl3`, JDK 17+, Android SDK (Gradle wrapper is in the repo: `./gradlew`), `adb`.
2. Build upstream unmodified: `release/build_server.sh` then `meson setup build && ninja -C build` (or `release/build_macos.sh aarch64`).
3. Pixel 6a: enable Developer options → USB debugging. Run once over USB and once over `adb tcpip`.
4. Record baseline (Section 2.2 metrics) into `docs/BASELINE.md`. Record the phone's Android version (`adb shell getprop ro.build.version.release`, `ro.build.version.sdk`) and the encoders the phone offers (`scrcpy --list-encoders`). **Do not assume AV1 is available on the 6a** — default to H.264, expose H.265 only if listed.
5. `git init`, commit, tag `phase-0-baseline`.

---

## 6. Phase 2 — Transport: replace the adb tunnel with direct, secured TCP

This is the "transfer of data" change. It touches very little code.

### 6.1 Today

`server.c` does: `adb push` the jar → `adb forward/reverse` tunnel → `adb shell CLASSPATH=… app_process …` → connect 3 sockets (video, audio, control). The server side uses **abstract UNIX sockets** (`LocalServerSocket` in `DesktopConnection.java`).

### 6.2 Server change (`DesktopConnection.java`, `Options.java`, `Server.java` only)

- Add server options: `tcp_port=<int>` and `session_token=<32 hex chars>`.
- When `tcp_port` is set, **replace `LocalServerSocket` with `java.net.ServerSocket` bound to `127.0.0.1` only** (never `0.0.0.0`), `setTcpNoDelay(true)` on accepted sockets. Keep the exact same accept order (video → audio → control) and the same dummy-byte behaviour.
- **Authentication step:** after `accept()`, read exactly 16 bytes; compare (constant-time) with `session_token`; on mismatch close the socket and keep listening (max 3 bad attempts, then exit). Only **then** send the dummy byte / continue the normal protocol.
- Why loopback TCP and not the abstract socket: the Android app (a normal app UID) must be able to reach it, and SELinux generally blocks apps from connecting to sockets owned by the `shell` domain. *Verify on the 6a; if loopback is also blocked, fall back to a filesystem socket in `/data/local/tmp` with `chmod 666`.*
- Why a token even on loopback: any app on the phone can connect to a loopback port.
- Random port per session, token random per session, both generated by the Android app and passed on the `app_process` command line.
- Keep the old abstract-socket path working (it is the dev/adb path used until Phase 6).

### 6.3 Android app relay (details in Section 7)

Listen on the Wi-Fi interface for **3 TLS connections** from the Mac, each pre-authenticated by the pinned certificate. For each accepted connection open a loopback connection to `127.0.0.1:tcp_port`, write the 16-byte token, then pump bytes both ways. Preserve order: 1st → video, 2nd → audio, 3rd → control (skip those disabled by options, matching the client's logic).

### 6.4 Mac relay (details in Section 8)

Swift opens a local listener on `127.0.0.1:<random>`; the C core's existing forward-mode logic connects to it three times; for each local connection Swift opens one TLS connection to the phone and pumps bytes both ways.

### 6.5 Client change in `server.c` (minimal)

Add a new "remote" mode to `sc_server`: when `params.remote == true`, **skip** `sc_adb_*` entirely (no start-server, no device selection, no push, no tunnel, no `app_process`, no process observer), and go straight to the existing forward-mode connection code (`sc_server_connect_to`'s `tunnel->forward` branch) using `tunnel_host/tunnel_port`. Everything after the sockets are connected is untouched (device-meta read, demuxer, controller…).

Things that depended on adb and are **disabled in the UI for v1** (not removed from the core): drag-and-drop APK install, file push (`file_pusher.c`), `--tcpip`, `--select-*`. They can come back later through the Android app.

### 6.6 Done when

- With `adb forward` as a *temporary dev shim*, the core connects through the new TCP path and passes the performance budget.
- A wrong token is rejected; a correct token streams.
- Tag `phase-2-transport`.

---

## 7. Phase 3 — Android app (new module `android-app/`)

**Stack:** Kotlin, Jetpack Compose, Material 3 with dynamic color (Pixel / Material You), min SDK 30 (Android 11 — Wireless debugging exists from here), target = latest SDK the project already uses (`compileSdk 36`).
Keep the existing `server/` module untouched; build it first and embed the resulting `scrcpy-server` jar (`release/build_server.sh` output) as an asset of the app via a Gradle task. The app's `applicationId` must **not** be `com.genymobile.scrcpy`; the server's Java package/class names **must stay** `com.genymobile.scrcpy.*` (it is launched by class name).

### 7.1 Screens (UX)

1. **Welcome** — one illustration, one sentence, "Get started".
2. **Permissions** — Notifications, Nearby devices / local network, Camera (QR scan), "Allow background activity" (battery). One permission per card, each with a plain-language reason.
3. **Developer setup wizard** (the hard part — make it feel effortless):
   - Step 1: deep-link to Settings → About phone → tap Build number (explain, detect via `Settings.Global.DEVELOPMENT_SETTINGS_ENABLED`).
   - Step 2: deep-link to Developer options (`Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS`) → turn on **Wireless debugging**.
   - Step 3: **Pair device with pairing code.** The pairing dialog disappears if the user leaves it, so use the notification-with-`RemoteInput` trick: the app posts a notification "Enter pairing code" while the user is in Settings, user types the 6-digit code there, app completes the pairing. Discover the pairing/connect ports via mDNS (`_adb-tls-pairing._tcp`, `_adb-tls-connect._tcp`) using `NsdManager`.
   - Step 4: app connects to localhost adbd, runs a self-test (`id` → must report `uid=2000(shell)`), shows a green "Ready" check.
   - Store the ADB key pair in Android Keystore-backed storage.
4. **Pair with Mac** — scan the QR code the Mac shows (CameraX + ML Kit barcode, or ZXing). QR carries: Mac name, Mac certificate fingerprint, one-time secret. Phone then shows its own fingerprint on both screens for optional manual verification. Fallback: 6-digit code.
5. **Home** — big state card: *Ready / Waiting for Mac / Streaming*, Mac name, **Stop sharing** button, toggles: *Allow control from Mac*, *Share audio*, *Keep screen awake while streaming*, *Ask me before each connection*. Paired Macs list with "Forget".
6. **Connection request** (when "Ask me" is on): full-screen-intent/heads-up "Allow &lt;Mac name&gt; to view and control this phone?" Allow once / Always / Deny.
7. **Settings / About / Licenses** (must list Apache-2.0 + libraries).

Also: a **Quick Settings tile** (start/stop sharing) and a **persistent foreground-service notification** while sharing (Android requires it and it is a good privacy indicator). Foreground service type: `connectedDevice`.

### 7.2 Components

| Component | Responsibility |
|---|---|
| `AdbSelfClient` | Wraps libadb-android: pair, connect to `127.0.0.1:<adb-tls-port>`, push jar to `/data/local/tmp/`, run `app_process` command, keep the shell stream alive, kill the server on stop |
| `ServerLauncher` | Builds the same argument list the C client used to build in `server.c` (`video_bit_rate`, `max_size`, `video_codec`, `audio`, `control`, `tunnel_forward`-equivalent `tcp_port` + `session_token`, …) from the settings the Mac sends |
| `RelayService` (foreground) | TLS server on Wi-Fi, 3-connection accept loop, pumps to loopback, enforces "only one Mac at a time" |
| `PairingStore` | Paired Mac fingerprints, ADB keys (Keystore), preferences (DataStore) |
| `Discovery` | Registers `_<productname>._tcp` via `NsdManager` so the Mac finds the phone |
| `ControlPlane` (tiny, **separate** from the 3 media sockets) | A 4th TLS connection carrying small JSON messages: Mac → phone "start session with these settings", phone → Mac "ready on port X / error Y / consent denied". This is how the Mac starts a session without the user touching the phone. The 3 media sockets never carry these messages. |

### 7.3 Known platform limits (surface them honestly in the UI, don't hide them)

- Wireless debugging only works while the phone is connected to **Wi-Fi**; Android turns it off on network changes/reboot in some versions. The app must detect this and show a one-tap "Fix it" card that deep-links to the setting. Pairing itself normally survives; the toggle may not.
- Needs Android 11+. Check the Pixel 6a's installed version in Phase 0 and record it.
- After a reboot the shell server is gone; the app restarts it on the next connection request.
- The app is for **sideloading / own distribution** initially; do not plan around Play Store acceptance.

### 7.4 Done when

- On the Pixel 6a: fresh install → wizard → paired → status "Ready", with **no computer and no cable involved at any step**.
- A manual test client (even `nc`/a tiny script on the Mac) can open the 3 TLS connections and receive the codec header from the server.
- Tag `phase-3-android-app`.

---

## 8. Phase 4 — Mac core as a library (remove CLI + adb from the shipped path)

1. **Create `libscrcpycore`** from `app/src` (meson `static_library`/`shared_library`, then an **XCFramework** for Xcode). Public header `scrcpycore.h` with a *narrow* C API only:

   ```c
   typedef struct sc_core sc_core;
   typedef struct {
       const char *host; uint16_t video_port, audio_port, control_port; // loopback relay
       int  max_size;      // 0 = native
       int  video_bit_rate;
       int  max_fps;
       bool audio, control, stay_awake;
       const char *video_codec;          // "h264" | "h265"
       void *native_view;                // NSView* to render into (see 8.3)
       void (*on_state)(void *ud, int state, const char *msg);
       void (*on_size)(void *ud, int w, int h, int rotation);
       void *userdata;
   } sc_core_config;

   sc_core *sc_core_start(const sc_core_config *);
   void     sc_core_stop(sc_core *);
   void     sc_core_send_key(sc_core *, int android_keycode);   // Home/Back/Recents
   ```

   Implementation = a thin wrapper that fills the existing `struct scrcpy_options` (defaults from `options.c`, **not** from `cli.c`) and calls the existing `scrcpy()` entry point in `scrcpy.c`.
2. **Delete the CLI**: `cli.c/.h` (3.6k lines), `main.c`, `scrcpy.1`, `test_cli.c`. Keep `options.[ch]`. Move any default values that only lived in `cli.c` into `options.c`.
3. **Remove adb from the shipped build**: gate `src/adb/` and the adb branch of `server.c` behind a meson option `-Ddev_adb=true` (default off). Remove `app/deps/adb_macos.sh` from `release/build_macos.sh`. No `adb` binary may be inside the `.app`.
4. **Threading/event-loop spike (do this first, time-box 1 day).** The core currently owns an SDL event loop (`event_loop()` in `scrcpy.c`) on the main thread, and SDL on macOS wants the main thread — but a SwiftUI/AppKit app already owns it. Evaluate, in this order, and pick the **first that works**:
   - **A. SDL embedded in the host window**: create the SDL window with `SDL_CreateWindowWithProperties` using the Cocoa-view creation property (`SDL_PROP_WINDOW_CREATE_COCOA_VIEW_POINTER`; confirm the exact name in the SDL3 headers) so SDL renders into an `NSView` we place in our own window; pump SDL events from the AppKit run loop (`SDL_PumpEvents` on a main-thread timer / run-loop observer). Rendering, VideoToolbox interop and input handling stay exactly as they are → lowest risk.
   - **B. Metal-native renderer**: replace only the *display sink* (`screen.c` → a `CAMetalLayer` view fed with `CVPixelBuffer`/`IOSurface` from VideoToolbox, zero-copy). Input events then come from AppKit instead of SDL and are translated into the existing `sc_*_event` structs consumed by `input_manager.c`. More work, best long-term "native" feel.
   - **C. Helper process**: ship the core as an XPC/child process that owns its own window, and the SwiftUI app controls it over IPC. Last resort — loses the native window feel.
   Write the result of the spike to `docs/RENDER_DECISION.md` with measurements before building the full UI on it.
5. `screen.c` is the one core-adjacent file that **may** be changed for A/B (window creation, borderless/rounded flags, aspect-ratio lock, window icon). Do not touch the texture/render-loop internals unless option B is chosen.

### Done when
- A throwaway Swift test harness calls `sc_core_start()` with the loopback ports, shows video + plays audio + sends input, with no terminal and no `adb` anywhere on the machine (`which adb` empty). Performance budget holds. Tag `phase-4-core-lib`.

---

## 9. Phase 5 — Mac app UI/UX ("native iPhone-Mirroring-like")

**Stack:** Swift 5.9+/SwiftUI for the shell (App, Settings scene, MenuBarExtra, onboarding), AppKit (`NSWindow`/`NSViewRepresentable`) for the mirror window. Network.framework for TLS + Bonjour. Min macOS 14 (see assumptions). Sandboxed app **with** `com.apple.security.network.client/server` entitlements and a Bonjour service declaration + `NSLocalNetworkUsageDescription` (macOS will prompt for local-network access — explain why in onboarding).

### 9.1 Windows & states

The screenshot you provided (Apple's own "Unable to Connect to iPhone" setup window) is the **layout reference for status/onboarding windows**: dark rounded window, illustration on top (Mac + phone), bold title, 2–3 lines of secondary text, buttons along the bottom — *Learn More…* (left), *Not Now* and a prominent *Try Again* (right). Build our own equivalent with original artwork and copy for these states:

| State | Title (example) | Actions |
|---|---|---|
| First launch | "Mirror your Android phone to your Mac" | Continue |
| Need Android app | "Install the app on your phone" + QR/link to the APK | Continue, Learn More… |
| Pairing | "Scan this code with your phone" (live QR) | Cancel |
| Searching | "Looking for your phone…" (spinner) | Not Now |
| **Unable to connect** (copy this pattern) | "Unable to connect to your phone" + checklist: *phone nearby, unlocked, on the same Wi-Fi, app open, Wireless debugging on* | Learn More… · Not Now · **Try Again** |
| Phone wants approval | "Approve on your phone" | Cancel |
| Streaming | the mirror window | — |

### 9.2 The mirror window

- **Shape:** window content area is exactly the phone's aspect ratio (Pixel 6a is 1080×2400 → 9:20), aspect-locked, resizable by scale only; rounded corners matching a phone screen (≈ 12 % of width, tweakable); optional thin bezel/shadow. Rotation changes aspect with an animated resize (the core already reports orientation).
- **Chrome:** transparent/full-size content view; title bar and traffic lights **fade in on hover/mouse-move and fade out after ~2 s idle** (like iPhone Mirroring). No title text while streaming. `NSWindow.titlebarAppearsTransparent`, `.fullSizeContentView`, custom hover tracking.
- **Phone navigation, not a toolbar:** keyboard shortcuts + an invisible-until-hover bottom strip with Back / Home / Recents. Defaults: **⌘1 Home · ⌘2 Recents · ⌘[ or Esc-hold Back · ⌘3 Notification shade · ⌘P Power/screen off**. Re-map these *at the shortcut-binding layer only* (the `MOD`-key handling in `shortcut_mod.h` / `input_manager.c` call sites), never the injection code.
- **Input feel:** click = tap, drag = swipe, trackpad two-finger scroll = scroll, pinch = pinch-zoom (the core already has pinch via ctrl+drag — expose it as trackpad pinch), right-click = Back (scrcpy default). Hide the Mac cursor over the phone only if it improves feel; keep a visible hover ring option.
- **Native macOS behaviours:** native full screen, Stage Manager/Mission Control friendly, dark/light, Retina (`SDL_WINDOW_HIGH_PIXEL_DENSITY` is already set), drag-and-drop disabled in v1, ⌘Q / ⌘W correct, remembers window position and scale per phone.
- **Menu bar** (real `NSMenu` items): *Phone* (Home, Back, Recents, Notifications, Rotate, Screen off/on, Disconnect), *View* (scale presets, always-on-top, full screen), *Window*, *Help*.
- **Menu-bar extra** (`MenuBarExtra`): connection status dot, quick Connect/Disconnect, recent phones.

### 9.3 Settings (SwiftUI `Settings` scene) — replaces every CLI flag

General: launch at login, start mirroring automatically when phone is nearby.
Video: quality preset (*Balanced / High / Max / Custom*), resolution cap, max FPS (60 default), codec (H.264 default; H.265 only if the phone reports it).
Audio: on/off, volume.
Control: allow input, keep phone awake, turn phone screen off while mirroring, clipboard sync.
Privacy: forget this phone, require approval on phone each time.
Presets map to the same values the CLI had (`--max-size`, `--video-bit-rate`, `--max-fps`, `--video-codec`, …) — put the mapping in one Swift file `SessionConfig.swift` so it is easy to audit.

### 9.4 Networking in the Mac app

- Bonjour browse (`NWBrowser`) for the phone's service; manual "IP address" entry as fallback.
- Pairing: show a QR (CoreImage) containing Mac name + the Mac's self-signed cert SHA-256 + a one-time secret; phone returns its cert fingerprint; both pin each other. Store in Keychain.
- TLS 1.3 with mutual authentication and pinned certs (`sec_protocol_options_set_verify_block`). No trust-on-first-use without user confirmation.
- Local relay: `NWListener` on `127.0.0.1` (random port, 3 sequential accepts), one `NWConnection`(TLS) per accepted local socket, pump with large buffers and `TCP_NODELAY`.
- Session start: the Mac sends `start-session {settings}` on the **control-plane connection** (Section 7.2), waits for `ready {port}`, then opens the three media connections and calls `sc_core_start()`.
- Reconnect logic: if Wi-Fi drops, show the "Unable to connect" state with *Try Again*; do not crash the core — call `sc_core_stop()` and restart.

### 9.5 Done when

- Fresh Mac + Pixel 6a with only the two apps installed: pair once, then "open Mac app → phone appears → click → live mirror with audio and control", no terminal, no adb.
- All Section 2.2 metrics within budget. Tag `phase-5-mac-ui`.

---

## 10. Phase 6 — Productization

1. Remove the dev-only adb path from release builds; confirm the `.app` bundle contains **no** `adb`, no CLI binary, no `.bat/.desktop/.vbs` files (`find`).
2. App icons, product name, bundle IDs (`com.<you>.<product>.mac` / `.android`), About screens, third-party licenses (FFmpeg LGPL/GPL build flags — check that the static FFmpeg configure flags used by `app/deps/ffmpeg.sh` keep it LGPL; SDL3 zlib; dav1d BSD; libadb-android; scrcpy Apache-2.0).
3. Mac: hardened runtime, code signing, notarization, `.dmg`. Android: release-signed APK (+ AAB if desired).
4. Replace README/FAQ/doc with end-user docs (Install, Pair, Troubleshooting) and a short developer doc for the architecture in Section 3.
5. Final regression pass (Section 2.2) + 30-minute soak test (memory growth, thermal state on the 6a, reconnect after Wi-Fi toggle, screen rotation, phone lock/unlock, incoming call, audio route changes).
6. Tag `v1.0.0-rc1`.

---

## 11. Test plan (run at the end of every phase)

| Area | Test |
|---|---|
| Video | 60 s video playback on phone, no tearing, no green frames, correct colors |
| Latency | tap → pixel change, compare to baseline |
| Audio | music + notification sound, A/V sync within ~50 ms |
| Input | tap, long-press, swipe, scroll, pinch, hardware-keyboard typing, IME text, clipboard copy both ways |
| Rotation | portrait ↔ landscape in an app (e.g. YouTube) |
| Reconnect | toggle Wi-Fi on phone, close lid on Mac, kill the phone app — all must end in a clear state with a working *Try Again* |
| Security | wrong token rejected; unpaired Mac cannot connect; non-loopback connection to server port impossible (`netstat`/`ss` on device); second Mac blocked while one is connected |
| Cleanliness | `which adb` empty on the test Mac; no stray `app_process` left on the phone after Disconnect |

Also keep the upstream unit tests that still apply (`app/tests`, `server/src/test`) green.

---

## 12. Risks & how to react

| Risk | Plan |
|---|---|
| libadb-android doesn't work on the phone's Android version | Try `dadb`/`Kadb`; as last resort document a one-time "run one command on a computer" bootstrap — but only after telling the user |
| SELinux blocks app → shell-owned socket (loopback) | Section 6.2 fallback (filesystem socket), re-test |
| SDL embedding (8.4-A) fails | Go to Metal-native (B) — decision recorded in `docs/RENDER_DECISION.md` |
| Wireless debugging flips off on network change | Detect + "Fix it" card; document in Troubleshooting |
| Relay adds latency | Measure; remove any intermediate queue; if needed move TLS into the server process (accept the cost of touching `DesktopConnection.java` further) |
| Local-network permission prompts confuse users | Pre-explain in onboarding before the system prompt appears |
| Temptation to refactor the core | Re-read Section 2. Write a change request instead |

---

## 13. Assumptions (the agent should confirm with the user if any is wrong)

1. **Product name** — not chosen yet. Use `ProjectMirror` as a placeholder in code and swap later via one config constant.
2. **Minimum macOS 14**, **Apple Silicon first**, Intel build only if free.
3. **Android minimum = 11 (API 30)**; Pixel 6a is the only officially tested device for v1.
4. **Same-Wi-Fi only** (no relay server / internet). USB is not a supported connection path in v1.
5. **Sideloaded** Android app (no Play Store submission).
6. USB OTG/AOA keyboard-mouse mode is left in the tree but not exposed in either UI.
7. Features needing adb on the client (APK install, file push) are hidden in v1.

---

## 14. Suggested repo layout when finished

```
/
  app/                      # C core (macOS-only now) → libscrcpycore
  server/                   # unchanged Android server (transport edit only)
  android-app/              # NEW: Kotlin/Compose app (embeds server jar)
  mac-app/                  # NEW: Xcode project (SwiftUI/AppKit) + XCFramework
  docs/
    BASELINE.md  PROGRESS.md  RENDER_DECISION.md  CORE_CHANGE_REQUESTS.md
  LICENSE  NOTICE  README.md
```

---

## 15. Order of work (checklist)

- [ ] P0 Baseline + `git init` + metrics
- [ ] P1 Delete Windows/Linux (Section 4)
- [ ] P2 Transport: loopback TCP + token on server; `remote` mode in `server.c`
- [ ] P3 Android app: wizard, self-ADB, relay, pairing, QS tile
- [ ] P4 Core as library, CLI removed, render spike decided
- [ ] P5 Mac app UI/UX, TLS + Bonjour + pairing, settings
- [ ] P6 Sign, notarize, package, docs, soak test

**Stop and report to the user** at the end of each phase with: what changed, the measured numbers vs baseline, and any item from Section 12 that triggered.
