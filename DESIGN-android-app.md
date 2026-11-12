# Android App — UI/UX Design Spec

> Companion to `PLAN-mac-android-mirror.md` (Section 7) and `DESIGN-mac-app.md`.
> Product name below is the placeholder **ProjectMirror** — keep it in one string resource.
> Primary device: **Pixel 6a** — 1080×2400 px, ≈ 411 × 914 dp at 420 dpi, 6.1", gesture navigation, Material You. Design for it first, then verify on a small phone (360×640 dp) and in landscape/large font.
> Scope: **UI/UX only.** The streaming server and its protocol are not designed or changed here.

---

## 1. Design principles

1. **Setup once, then disappear.** The hard part (Wireless debugging + pairing) is a guided wizard; after that the app is mostly a status card and a Stop button. The Mac does the starting.
2. **Always honest about sharing.** Whenever the screen can be seen or controlled from a Mac, the phone shows it clearly (persistent notification, in-app banner, optional status-bar chip). No hidden sessions.
3. **Material 3, Pixel-native.** Dynamic colour (Material You), standard components, system fonts, edge-to-edge, predictive back, haptics on key actions.
4. **One thing per screen.** Each wizard step has one illustration, one instruction, one primary button.
5. **Fixable problems.** Anything that can break (Wi-Fi, Wireless debugging toggled off, Mac unreachable) shows a card with a one-tap **Fix** that opens the exact Settings page.

---

## 2. Tech & theming

- **Jetpack Compose + Material 3** (`androidx.compose.material3`), single `Activity`, Navigation-Compose, edge-to-edge, `enableEdgeToEdge()`, predictive back.
- **Colour:** dynamic colour from the wallpaper (`dynamicLightColorScheme` / `dynamicDarkColorScheme`) with a static fallback seed colour (brand teal/indigo, picked once). Follows system dark mode.
- **Typography:** Material 3 type scale with the system font (Google Sans on Pixel). Titles `headlineSmall`/`titleLarge`, body `bodyLarge`/`bodyMedium`, captions `labelMedium`.
- **Shape:** M3 defaults (cards 12–16 dp, buttons full pill, dialogs 28 dp).
- **Icons:** Material Symbols (rounded). Brand mark original (phone + signal arc), adaptive icon with monochrome layer for themed icons.
- **Motion:** M3 emphasised easing, shared-axis transitions between wizard steps, status card cross-fade 200 ms. Respect "Remove animations".
- **Layout:** 16 dp side gutters, 8 dp grid, minimum touch target 48 dp, supports font scale up to 200 %.

---

## 3. Navigation map

```
Splash (system) ─► [first run] Welcome ─► Permissions ─► Developer Setup (4 steps) ─► Pair with Mac ─► Home
                   [returning]                                                                        ▲
                                                           Home ─► Settings ─► (Paired Macs / Licenses / About)
                                                           Home ─► Connection request (full-screen when asked)
Quick Settings tile ─► toggles sharing (or opens app if setup incomplete)
Foreground notification ─► Stop / Open
```

No bottom navigation (too few destinations). Home has a top app bar with a settings icon.

---

## 4. Screens

### 4.1 Welcome
```
┌────────────────────────────┐
│                            │
│      [ illustration ]      │  phone ⇄ laptop, dotted signal arc
│                            │
│   See your phone on your   │  headlineSmall
│   Mac — no cables.         │
│                            │
│   Share your screen over   │  bodyLarge, onSurfaceVariant
│   Wi-Fi and control it     │
│   with your Mac's mouse    │
│   and keyboard.            │
│                            │
│  [        Get started     ]│  filled button, full width
│        How it works        │  text button → bottom sheet (3 bullets)
└────────────────────────────┘
```

### 4.2 Permissions (one card per permission, in this order)
Single screen with a vertical list of cards; each card = icon, title, one-line reason, state chip (**Needed** / **Allowed**) and an **Allow** button. Primary **Continue** is enabled once required ones are allowed.

| Permission | Why (shown to user) | Required |
|---|---|---|
| Notifications (`POST_NOTIFICATIONS`) | "To show when your screen is being shared and to let you stop it." | Yes |
| Nearby devices / local network (`NEARBY_WIFI_DEVICES`, multicast) | "To find your Mac on Wi-Fi." | Yes |
| Camera | "To scan the pairing code on your Mac. Only used while scanning." | Yes (or use the code instead) |
| Battery: unrestricted | "So sharing keeps working when the screen is off." | Recommended |

### 4.3 Developer setup wizard (4 steps, top step indicator "Step 2 of 4")

Each step: illustration/animation of the Settings screen, **one instruction**, **primary button that deep-links to the right Settings page**, and an auto-advance when the app detects success. A small *Why is this needed?* link opens a bottom sheet:
"Android only lets screen-mirroring tools run with special permission when Developer options are on. ProjectMirror asks your phone to grant itself that permission — nothing is sent to anyone else."

| Step | Instruction | Primary button | Success detection |
|---|---|---|---|
| 1. Developer options | "Open Settings → About phone and tap **Build number** 7 times." | **Open About phone** | `DEVELOPMENT_SETTINGS_ENABLED == 1` |
| 2. Wireless debugging | "In Developer options, turn on **Wireless debugging**." Also reminds: phone must be on Wi-Fi. | **Open Developer options** | Wireless debugging port discovered via mDNS |
| 3. Pair | "Tap **Pair device with pairing code**. Then type the 6-digit code here." | **Open Wireless debugging** | See below |
| 4. Verify | App connects to the phone itself and checks it has the needed permission. Shows a progress row list: *Connecting… → Checking permission… → Ready ✓* | auto | Self-test passes |

**Step 3 detail (the tricky UX):** the system pairing dialog disappears if the user leaves it, so while the user is in Settings the app posts a **notification with an inline text field** ("Enter pairing code"). The user types the 6 digits into the notification; the app completes pairing and the notification updates to "Paired ✓". In-app fallback: a 6-digit code field with a numeric keypad and a **Pair** button.

**Errors in this wizard** use inline cards (error container colour) with **Try again**: *Wi-Fi not connected* · *Wrong code* · *Wireless debugging turned off* · *Couldn't reach the phone's debugging service*.

### 4.4 Pair with Mac
```
┌────────────────────────────┐
│ ← Pair with your Mac       │
│                            │
│  ┌──────────────────────┐  │
│  │    camera preview    │  │  CameraX, rounded 24 dp, scan-frame overlay
│  │    [ scan frame ]    │  │
│  └──────────────────────┘  │
│  Scan the code shown in    │
│  the ProjectMirror menu    │
│  on your Mac.              │
│                            │
│   Enter code instead       │  text button → 6-digit field
└────────────────────────────┘
```
After scanning: confirmation screen showing the **short fingerprint** (e.g. `7421 · 8830`) with "Does your Mac show the same numbers?" → **Yes, they match** / **No**. Then a success state "Paired with *MacBook Air*" and **Done**.

### 4.5 Home (main screen) — three states

**Top app bar:** title "ProjectMirror", settings icon (right).

**Ready (waiting for a Mac)**
```
┌────────────────────────────┐
│ ProjectMirror           ⚙  │
│                            │
│ ┌────────────────────────┐ │
│ │ ● Ready                │ │  tonal card, primary container colour
│ │ Waiting for MacBook Air│ │
│ │ on this Wi-Fi          │ │
│ │ Wi-Fi: Home_5G         │ │
│ └────────────────────────┘ │
│                            │
│ Sharing options            │
│  Allow control from Mac [●]│  switch rows (ListItem + Switch)
│  Share phone audio      [●]│
│  Keep screen awake      [●]│
│  Ask me before each     [ ]│
│  connection                │
│                            │
│ Paired Macs                │
│  💻 MacBook Air  · Active  │  ListItem, overflow ⋮ → Rename / Forget
│  + Pair another Mac        │
└────────────────────────────┘
```

**Streaming**
```
┌────────────────────────────┐
│ ┌────────────────────────┐ │
│ │ ● Your screen is being │ │  tertiary/“live” container, pulsing dot
│ │   shared with          │ │
│ │   MacBook Air          │ │
│ │   00:12:45 · 8 Mbps    │ │
│ └────────────────────────┘ │
│                            │
│ [      Stop sharing      ] │  filled, error colour (red), large, always visible
│                            │
│  Control from Mac     [●]  │  can be switched off live
│  Share phone audio    [●]  │
└────────────────────────────┘
```
Rules: the **Stop sharing** button is the biggest thing on screen; tapping stops immediately (no confirm). Switching *Control* off applies instantly. While streaming, the phone's status bar shows a small chip/icon (ongoing notification icon) — the app cannot be "hidden" from the user.

**Needs attention** (replaces the status card, each with one **Fix** button)

| Problem | Card text | Fix action |
|---|---|---|
| Wi-Fi off / not connected | "Connect to Wi-Fi to share your screen." | Opens Wi-Fi settings |
| Wireless debugging off | "Wireless debugging turned itself off." | Opens Developer options |
| Setup incomplete | "Finish setup to start sharing." | Resumes wizard at the failing step |
| No paired Mac | "Pair a Mac to get started." | Opens Pair with Mac |
| Notifications blocked | "Allow notifications so you can see when sharing is on." | Opens app notification settings |

### 4.6 Connection request (when *Ask me before each connection* is on, or for a Mac not marked trusted)
Shown as a heads-up notification and, if the phone is unlocked and the app is in the foreground, a **modal bottom sheet**:

```
 ┌──────────────────────────────┐
 │  Allow “MacBook Air” to view │
 │  and control this phone?     │
 │                              │
 │  It will see everything on   │
 │  your screen, including      │
 │  notifications.              │
 │                              │
 │ [ Allow once ] [ Always ]    │
 │        Deny                  │
 └──────────────────────────────┘
```
Auto-denies after 60 s. Uses a high-priority notification with `fullScreenIntent` only when the phone is locked or the app is closed (so the user can approve without hunting for the app).

### 4.7 Settings
Material 3 settings list, grouped:
- **Sharing:** Allow control (default on) · Share audio (default on) · Keep screen awake (default on) · Ask me before each connection (default **on** for new Macs) · Auto-stop after (Never / 30 min / 1 h / 2 h)
- **Paired Macs:** list with Rename / Forget; *Forget all*
- **Setup:** Re-run setup wizard · Re-pair debugging
- **Notifications:** link to system channel settings
- **About:** version, **Open-source licenses** (must list Apache-2.0 notice for the original scrcpy, libraries), Privacy statement, Send feedback

### 4.8 Quick Settings tile
- Label "Share screen", sub-label "Ready" / "Sharing" / "Set up needed".
- Tap: if ready → stop an active session or (when idle) shows "Waiting for Mac" state; if setup incomplete → opens app at the failing step.
- Long-press: opens Home.

### 4.9 Ongoing notification (foreground service — required by Android, also the privacy indicator)
- Title: "Sharing your screen with MacBook Air" · text: "Tap to open" · actions: **Stop**, **Control: on/off**.
- Channel "Screen sharing" (high importance while connecting, low while idle). A second quiet channel "Ready" shows "ProjectMirror is ready — waiting for your Mac" only if the user enabled *Keep ready in background*.

---

## 5. Copy deck (strings to put in `strings.xml`)

| Key | Text |
|---|---|
| `welcome_title` | See your phone on your Mac — no cables. |
| `welcome_body` | Share your screen over Wi-Fi and control it with your Mac's mouse and keyboard. |
| `status_ready` | Ready |
| `status_waiting` | Waiting for %1$s on this Wi-Fi |
| `status_sharing` | Your screen is being shared with %1$s |
| `action_stop` | Stop sharing |
| `err_wifi` | Connect to Wi-Fi to share your screen. |
| `err_wireless_debugging` | Wireless debugging turned itself off. Turn it back on to keep sharing. |
| `err_pair_code` | That code didn't work. Check the 6 digits and try again. |
| `consent_title` | Allow “%1$s” to view and control this phone? |
| `consent_body` | It will see everything on your screen, including notifications. |
| `notif_sharing` | Sharing your screen with %1$s |
| `why_dev_options` | Android only lets screen-mirroring tools run with special permission when Developer options are on. ProjectMirror asks your phone to grant itself that permission — nothing is sent to anyone else. |

Tone: short, friendly, no jargon on first mention (explain "Wireless debugging" once, then use it).

---

## 6. Accessibility, i18n, edge cases

- TalkBack: every card/state announced as a sentence ("Ready. Waiting for MacBook Air."); status changes use `liveRegion`. The **Stop sharing** button has a large 56 dp height and content description "Stop sharing your screen".
- Font scaling to 200 %: layouts scroll, never truncate critical text. Landscape: two-pane (status left, options right).
- Colour is never the only status signal (icon + text).
- All strings externalised; RTL-safe layout (`start/end`).
- Edge cases to design/handle: phone locked while streaming (show lock hint on Mac, app keeps sharing), incoming call, low battery (≤ 15 % → card suggests Stop), Wi-Fi switches networks mid-session (stop with "Network changed"), app killed (notification disappears and Mac shows "Phone app closed"), two Macs trying at once (second gets "Phone is busy"), reboot (Home shows "Ready — will start when your Mac connects").

---

## 7. Privacy & safety UX (non-negotiable)

1. Always show the ongoing notification while a session is active.
2. First connection from any Mac requires on-phone approval (consent sheet) *and* matching fingerprints at pairing.
3. **Stop sharing** is one tap from the notification, the tile and the app.
4. No session starts without the phone app running and the user having completed pairing.
5. *Auto-stop after* timer available; default **Never** but visible.
6. Forgetting a Mac immediately blocks it (revokes its pinned certificate).

---

## 8. Implementation notes for the agent (Compose mapping)

| UI piece | Compose |
|---|---|
| App shell | `Scaffold` + `CenterAlignedTopAppBar`, `NavHost` with shared-axis transitions |
| Status card | `ElevatedCard`/`Card` with `containerColor` swapped by state (`primaryContainer` ready, `tertiaryContainer` sharing, `errorContainer` attention) |
| Setting rows | `ListItem` with `trailingContent = { Switch(...) }` |
| Wizard | `HorizontalPager` (user-scroll disabled) or NavHost steps + `LinearProgressIndicator` |
| Consent sheet | `ModalBottomSheet` |
| QR scanning | CameraX `PreviewView` + ML Kit barcode (or ZXing) in `AndroidView` |
| Pairing notification | `NotificationCompat` + `RemoteInput`, receiver feeds code to `AdbSelfClient` |
| Tile | `TileService` |
| State | `HomeViewModel` exposing `StateFlow<HomeUiState>` with `Ready / Waiting(mac) / Sharing(mac, stats) / Attention(kind) / SetupIncomplete(step)` |
| Previews | `@Preview` for every state at 411 dp and 360 dp, light + dark, font scale 1.0 and 2.0 |

Acceptance checklist for this spec:
- [ ] Fresh install → wizard → paired → Home "Ready" with no computer needed
- [ ] Every "Needs attention" card has a working **Fix** deep link
- [ ] Consent sheet appears for an unknown/untrusted Mac; denying stops the Mac's attempt cleanly
- [ ] Stop sharing works from app, notification and tile
- [ ] Light/dark, dynamic colour, 360 dp width, font scale 2.0 and TalkBack pass
- [ ] No UI work blocks or copies the video stream (relay stays a pure byte pump — Plan §2.2)
