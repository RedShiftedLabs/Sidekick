# Mac App — UI/UX Design Spec (menu-bar-first)

> Companion to `PLAN-mac-android-mirror.md` (Sections 9 and 2). Product name below is the placeholder **ProjectMirror**; use one constant so it can be renamed.
> Rule from the plan still applies: this spec only covers **UI/UX**. Nothing here changes the streaming core.
> Use original artwork and wording. Take *behaviour and layout* inspiration from iPhone Mirroring, never copy Apple's assets, icons, text or the word "iPhone".

---

## 1. Design principles

1. **Lives in the menu bar.** The app is an *agent app*: a menu bar icon is the home base. No Dock icon, no main window to hunt for. Everything (connect, navigate, settings, quit) is reachable from the icon.
2. **One click to mirror.** Icon → phone card → "Mirror". Never more than two clicks from "I want my phone" to a live screen.
3. **The phone is the star.** While mirroring, there is no toolbar and no title text. The window is just the phone's screen, with controls that appear only when needed.
4. **Native or nothing.** System fonts, system materials (vibrancy), system controls, SF Symbols, standard shortcuts, dark/light/accent-colour aware, VoiceOver-labelled.
5. **Calm errors.** Every failure state says *what happened*, *what to check*, and has a *Try Again* button. No error codes in the main text.

---

## 2. App structure

| Surface | What it is | Tech |
|---|---|---|
| **Menu bar icon + panel** | Home base, controls everything | `MenuBarExtra` (window style) |
| **Mirror window** | The live phone screen | `NSWindow` hosting the core's render view |
| **Setup / status windows** | Onboarding, pairing, "Unable to connect" | Small SwiftUI windows, one at a time |
| **Settings window** | All preferences (replaces CLI flags) | SwiftUI `Settings` scene |
| **Notifications** | Connection events | `UNUserNotificationCenter` |

Launch behaviour:
- `LSUIElement = YES` (no Dock icon) by default. Setting: *Show in Dock* (off by default). When a mirror window is open the Dock icon may appear temporarily only if the user enabled *Show in Dock*.
- First launch opens the onboarding window **and** the menu bar icon.
- Optional: *Open at login* (uses `SMAppService`).

---

## 3. Menu bar icon

Template image (monochrome, auto-tints for light/dark/wallpaper), 18×18 pt, SF-Symbol-style stroke weight. Concept: a phone outline with a small signal arc. Draw originally.

| State | Icon | Notes |
|---|---|---|
| Idle, no phone paired | outline phone | default |
| Searching / connecting | outline phone + animated arc (subtle, 1 s loop) | stops when connected |
| Phone available (nearby, ready) | outline phone + small dot (bottom-right) | dot uses the system accent colour only if *Colour status* is on; otherwise stays monochrome |
| Mirroring | filled phone | |
| Problem (can't connect) | outline phone + `!` badge | clears when resolved |

- **Click** → opens the panel (Section 4).
- **Right-click / ⌥-click** → classic menu: *Mirror / Disconnect*, *Settings…*, *Quit* (fast path for power users).
- **Hover tooltip:** "ProjectMirror — Pixel 6a ready".

---

## 4. The menu bar panel (main control centre)

A popover panel anchored to the icon, **≈ 320 pt wide**, height adapts (max ≈ 520 pt), system material background (`.regularMaterial`), 14 pt corner radius, 12 pt padding. Closes on click outside or Esc.

### 4.1 Wireframe — phone ready

```
┌──────────────────────────────────────────┐
│  ProjectMirror                     ⚙︎  ⏻  │  ← header: Settings, Quit
├──────────────────────────────────────────┤
│  ┌────┐  Pixel 6a                         │
│  │ 📱 │  ● Ready · Wi-Fi · 87 %           │  ← device card (live thumbnail if mirroring)
│  └────┘  Last used today, 10:42           │
│                                          │
│  [        Mirror Phone        ]          │  ← primary button (⌘⏎)
├──────────────────────────────────────────┤
│  PHONE CONTROLS                          │
│   ◁ Back     ○ Home     ▢ Recents        │  ← 3 big buttons (work only while mirroring)
│   🔔 Notifications   ⏻ Screen off        │
│   ⟲ Rotate           🔊 ──●────── Volume │
├──────────────────────────────────────────┤
│  QUICK TOGGLES                           │
│   Control phone (mouse & keyboard)  [on] │
│   Phone audio on Mac                [on] │
│   Keep phone awake                  [on] │
│   Always on top                    [off] │
│   Clipboard sync                    [on] │
├──────────────────────────────────────────┤
│  QUALITY  (Balanced ▾)                   │  ← Balanced / High / Max / Custom…
├──────────────────────────────────────────┤
│  Recent phones ▸                         │
│  Pair a new phone…                       │
│  Settings…                          ⌘,   │
│  Quit ProjectMirror                 ⌘Q   │
└──────────────────────────────────────────┘
```

### 4.2 Panel states

| State | Header status line | Primary button | What else changes |
|---|---|---|---|
| **No phone paired** | "No phone yet" | **Set up a phone** → opens onboarding | Controls/toggles hidden |
| **Searching** | "Looking for your phone…" + spinner | disabled **Searching…** | — |
| **Ready** | "● Ready" | **Mirror Phone** | Controls greyed out |
| **Waiting for approval** | "Approve on your phone" + phone illustration | **Cancel** | Timeout 60 s |
| **Mirroring** | "● Mirroring · 8 ms" (optional latency, hidden by default) | **Show Window** / **Disconnect** (split) | Controls active, live mini-thumbnail in device card |
| **Can't connect** | "! Unable to connect" | **Try Again** | Shows a 3-line checklist inline (Section 7.5) |
| **Phone locked / app closed** | "Open the app on your phone" | **Try Again** | — |

### 4.3 Behaviour details

- **Esc** closes the panel; **⌘⏎** triggers the primary button; arrow keys + space navigate (full keyboard access).
- The three nav buttons send Android keys (Back / Home / Recents). While *not* mirroring they are disabled (`.disabled(true)` + tooltip "Start mirroring first").
- *Screen off* turns the **phone** screen off while the stream continues (existing server capability); clicking again turns it on.
- Quality presets are a compact dropdown; *Custom…* opens Settings → Video.
- A tiny **latency/FPS readout** can be shown by *⌥-clicking the status line* (hidden by default; useful for you while developing).
- Changing a toggle while mirroring that needs a restart (quality, audio on/off) shows an inline "Reconnecting…" for ≈ 1–2 s; toggles that don't need a restart apply instantly.

### 4.4 "Recent phones" submenu

List of paired phones: name, status dot, last-used. Row actions: **Mirror**, **Rename**, **Forget**. At most 5 shown; more under *Manage in Settings…*.

---

## 5. Mirror window

### 5.1 Anatomy

```
        ┌─────────────────────────┐   ← 12 % corner radius, soft shadow, 1 px hairline border
 ● ● ●  │                         │      (traffic lights appear on hover only)
        │      PHONE SCREEN       │
        │    (live video, 9:20)   │
        │                         │
        │                         │
        │   ◁      ○      ▢       │   ← nav strip, appears when mouse nears bottom edge
        └─────────────────────────┘
```

- **Aspect:** locked to the phone's current aspect ratio (Pixel 6a portrait 9:20; landscape 20:9). Window resizes by **scale** only, corners and content scale together. Default size = 50 % of phone pixels (≈ 540×1200 pt on a Retina display — clamp to fit the screen with 40 pt margin).
- **Chrome:** `titlebarAppearsTransparent`, `fullSizeContentView`, no title text. Traffic lights fade **in** on mouse-move (150 ms), fade **out** after 2 s idle (300 ms). The whole top ≈ 28 pt strip is draggable when chrome is visible.
- **Corner radius** matches a phone screen (≈ 12 % of window width); the video is clipped to it. Optional *Bezel* setting (off by default): 6 pt black frame.
- **Rotation:** when the phone rotates, the window animates to the new aspect (250 ms ease-in-out), keeping its centre point.
- **Overlay messages** (centred pill, blurred background): "Reconnecting…", "Phone screen is off", "Phone is locked". Fade in/out 150 ms.
- **Cursor:** the system arrow stays by default; optional *Show touch ring* draws a faint circle under the pointer to hint at "tap".

### 5.2 Navigation strip (bottom)

Appears when the pointer is within 56 pt of the bottom edge or after any shortcut press; auto-hides after 1.5 s. Three symbols (SF Symbols look-alikes: `chevron.backward`, `circle`, `square`) on a capsule `.ultraThinMaterial`. Clicking sends Back / Home / Recents. Can be disabled in Settings (*Show navigation strip*).

### 5.3 Input mapping (UI layer only — never edit injection code)

| Mac input | Phone action |
|---|---|
| Click | Tap |
| Click + drag | Swipe / drag |
| Click + hold | Long-press |
| Two-finger scroll (trackpad / wheel) | Scroll |
| Pinch (trackpad) | Pinch-zoom |
| Right-click | Back |
| Middle-click | Home |
| Hardware keyboard typing | Text input on phone |
| ⌘1 | Home |
| ⌘2 | Recents |
| ⌘[ (and Esc-hold 0.5 s) | Back |
| ⌘3 | Notification shade |
| ⌘P | Phone screen off / on |
| ⌘R | Rotate |
| ⌘⌃F / ⌃⌘F | Full screen (native) |
| ⌘+ / ⌘− / ⌘0 | Window scale up / down / reset |
| ⌘C / ⌘V | Clipboard sync (Mac ↔ phone) when enabled |
| ⌘W | Close window (disconnects, with a 1-second *Undo* toast) |

### 5.4 Window menu bar (when the mirror window is key)

- **Phone:** Back, Home, Recents, Notifications, Rotate, Screen Off/On, Disconnect (⌘D)
- **View:** Scale presets (50 / 75 / 100 %), Always on Top, Enter Full Screen, Show Navigation Strip
- **Window:** standard
- **Help:** Troubleshooting, Learn More…

(These exist only while the app has a mirror window; the app is otherwise menu-bar-only.)

---

## 6. Onboarding (first launch)

Small centred windows, ≈ 520×420 pt, dark/light aware, rounded, **no resizing**, one illustration + title + body + buttons. Layout pattern (borrowed from the status window in your screenshot): illustration on top, bold title, 2–3 lines of secondary text, buttons along the bottom — *Learn More…* left, *Not Now* and primary right.

| # | Window | Title | Body | Buttons |
|---|---|---|---|---|
| 1 | Welcome | "Your Android phone, on your Mac" | "See and control your phone right from your menu bar. Nothing to install on the command line." | **Continue** |
| 2 | Get the phone app | "Install the app on your phone" | QR code + short link to the Android app. "Open the camera on your phone and scan." | Back · **I've installed it** |
| 3 | Local network access | "Allow local network access" | "ProjectMirror talks to your phone over your Wi-Fi. macOS will ask for permission — choose Allow." | **Continue** (then the system prompt appears) |
| 4 | Pair | "Scan this with your phone" | Large live QR (refreshes every 2 min) + 6-digit code below as fallback. | Cancel |
| 5 | Verify | "Does your phone show *7421 · 8830*?" | Both devices show the same short fingerprint. | **Yes, they match** · Doesn't match |
| 6 | Done | "You're all set" | "Click the phone icon in your menu bar any time." Arrow animation pointing at the menu bar. | **Start Mirroring** · Done |

Skippable: *Not Now* on window 2 exits onboarding and leaves the panel in the "No phone yet" state.

---

## 7. Status windows & copy

Same layout pattern as onboarding (illustration · bold title · secondary text · bottom buttons).

### 7.1 Searching
- **Title:** "Looking for your phone…"
- **Body:** "Make sure your phone is unlocked and on the same Wi-Fi."
- **Buttons:** *Not Now*

### 7.2 Waiting for approval
- **Title:** "Approve on your phone"
- **Body:** "Tap **Allow** on your phone to start mirroring."
- **Buttons:** *Cancel*

### 7.3 Denied
- **Title:** "Your phone declined the request"
- **Buttons:** *Not Now* · **Try Again**

### 7.4 Phone app not running
- **Title:** "Open ProjectMirror on your phone"
- **Body:** "The phone app needs to be open to start a session." (+ small "Send notification to phone" button if the phone app is in the background and reachable.)

### 7.5 Unable to connect (the main error window)
- **Title:** "Unable to connect to your phone"
- **Body (checklist):**
  "To start mirroring, make sure your phone is:
  • nearby and unlocked
  • on the same Wi-Fi as this Mac
  • running the ProjectMirror app with **Wireless debugging** turned on"
- **Buttons:** *Learn More…* (left) · *Not Now* · **Try Again** (right, default)

### 7.6 Connection lost (during mirroring)
- Mirror window stays; centred pill "Reconnecting…" for 5 s with auto-retry ×3, then the window closes and status window 7.5 appears.

### 7.7 Pairing problems
- QR expired → inline "Code expired. **New code**".
- Fingerprint mismatch → "This could be someone else's phone. Cancel and try again." (danger-coloured title).

---

## 8. Settings window

Standard macOS Settings layout (tabs along the top: **General · Video · Audio · Control · Phones · Advanced**), fixed width ≈ 560 pt, content height adapts. Everything auto-saves; no Apply button.

### General
- Open at login
- Show in Dock *(default off)*
- Show menu bar icon status colour
- Start mirroring automatically when my phone is ready *(default off)*
- Show navigation strip while mirroring
- Window: remember position & size · Always on top · Bezel

### Video
- Quality: **Balanced** (default) · High · Max · Custom
- *Custom:* Resolution cap (Native / 1440 / 1080 / 720), Max FPS (30 / 60), Bitrate slider (2–40 Mbps), Codec (H.264 default; H.265 enabled only if the phone reports support)
- Info line: "Higher quality needs a good 5 GHz Wi-Fi connection."

### Audio
- Play phone audio on this Mac (on/off) · Output device (system default or choose) · Volume

### Control
- Allow mouse & keyboard control · Keep phone awake while mirroring · Turn phone screen off while mirroring · Clipboard sync (both ways) · Shortcut cheat-sheet (read-only list from Section 5.3)

### Phones
List of paired phones (name, last seen, fingerprint short code). Actions: Rename, **Forget**, "Require approval on phone each time" per phone.

### Advanced
- Local relay port range (default random) · Network interface preference · Diagnostics: *Show live stats*, *Save log…* (copies a redacted log file) · *Reset app*

Quality presets mapping lives in one file (`SessionConfig.swift`) so values are auditable: Balanced ≈ 1080p cap/8 Mbps/60 fps/H.264; High ≈ native/16 Mbps/60 fps; Max ≈ native/24 Mbps/60 fps/H.265 if available.

---

## 9. Notifications

Only these, all optional in Settings:
- "Pixel 6a is ready" (when it appears nearby and auto-start is off) — action **Mirror**
- "Connection lost" — action **Try Again**
- "Phone battery low (15 %)" while mirroring *(only if the phone reports it)*

No sounds by default.

---

## 10. Visual design tokens

| Token | Value |
|---|---|
| Font | SF Pro (system), SF Mono for stats/codes |
| Title / Body / Caption | 20 pt semibold / 13 pt regular / 11 pt regular secondary |
| Accent | System accent colour (respects user choice). Brand colour only on the app icon & illustrations. |
| Corner radii | Panel 14 · Buttons 8 · Cards 10 · Mirror window 12 % of width |
| Materials | Panel `.regularMaterial` · Nav strip `.ultraThinMaterial` · Status windows use window background |
| Spacing | 4 / 8 / 12 / 16 / 24 pt grid |
| Motion | 150 ms fades, 250 ms ease-in-out resizes, spring only for the panel open (response 0.3, damping 0.85). Respect *Reduce Motion* (fall back to instant/fade) |
| Icons | SF Symbols where an equivalent exists; custom only for the app/menu bar icon and illustrations |
| Illustrations | Flat, two-tone, original: Mac + phone with dotted signal arc; one per status window; separate light/dark variants |
| App icon | Rounded-square, original mark (phone silhouette + signal arc); do not resemble Apple's iPhone Mirroring icon |

### Accessibility
- All controls labelled for VoiceOver; the mirror window announces "Mirroring Pixel 6a" on connect.
- Full keyboard access in panel and settings; visible focus rings.
- Contrast ≥ 4.5:1 for text; don't rely on colour alone for status (always include text + icon shape).
- Honour *Reduce Motion*, *Increase Contrast*, *Reduce Transparency* (replace materials with solid colours).

---

## 11. Flows

**First-time:** launch → onboarding 1–6 → panel shows *Ready* → **Mirror Phone** → approval on phone (first time) → mirror window.

**Daily use:** click menu bar icon → **Mirror Phone** → window appears (≈ 1–2 s) → use → ⌘W or panel **Disconnect**.

**Lost connection:** pill "Reconnecting…" → auto-retry ×3 → status window 7.5 → **Try Again**.

**Forget phone:** Settings → Phones → Forget → confirm sheet ("The phone will need to be paired again.") → also tells the phone to remove this Mac if reachable.

---

## 12. Implementation notes for the agent (SwiftUI/AppKit mapping)

| UI piece | Build with |
|---|---|
| Menu bar icon + panel | `MenuBarExtra { PanelView() } label: { StatusIcon(state) }.menuBarExtraStyle(.window)` |
| Right-click menu | `NSStatusItem` button action with `NSEvent.modifierFlags` / right-mouse check (or a small `NSMenu` on secondary click) |
| Mirror window | `NSWindow` (`styleMask: [.titled, .closable, .miniaturizable, .resizable, .fullSizeContentView]`), `titlebarAppearsTransparent = true`, `contentAspectRatio` set on orientation change, hosting the core's render `NSView` (see Plan §8.4) |
| Fading traffic lights | `NSTrackingArea` on the window content view + animate the standard window buttons' `alphaValue` |
| Corner clipping | `contentView.wantsLayer = true; layer.cornerRadius; layer.masksToBounds` (on the host view, not on SDL/Metal internals) |
| Nav strip | SwiftUI overlay in an `NSHostingView` above the render view, mouse-tracking to show/hide |
| Onboarding windows | One `Window` scene each, or a single `NSWindow` swapping SwiftUI views with a cross-fade |
| Settings | `Settings { TabView { … } }` |
| State | A single `@Observable AppModel` with `enum ConnectionState { noPhone, searching, ready, awaitingApproval, mirroring, error(kind) }`; panel, icon and windows all derive from it |
| Shortcuts | `.keyboardShortcut` for menu items; route to `sc_core_send_key` / existing shortcut layer |

Acceptance checklist for this spec:
- [ ] No Dock icon by default; menu bar icon changes with all 5 states
- [ ] Panel reaches every action in Sections 4.1 without opening Settings
- [ ] Mirror window shows no title text, fades chrome, keeps aspect through rotation
- [ ] All status windows from Section 7 exist with the stated copy
- [ ] Works in light/dark, Reduce Motion, VoiceOver sanity pass
- [ ] Performance budget from the plan (§2.2) still holds with all UI overlays active
