# Networking Optimization Brief: MirrorGuard / scrcpy-TLS fork

**Audience:** a coding agent working in this repo.
**Goal:** cut connect time and make the connection less tedious, without weakening the security model.
**Basis:** static reading of the source only. Nothing was built or run, and no phone was attached. Impact estimates below come from the timeouts and sleeps in the code, not from measurements. **Do Step 0 (measure) first.**

---

## 0. Context: what this fork actually is

This is not stock scrcpy. The connection path was replaced with a custom, ADB-free transport:

| Layer | Where | What it does |
|---|---|---|
| Mac launcher UI | `MirrorGuardApp/Sources/MirrorGuard/Services/ScrcpyLauncher.swift` | Spawns `scrcpy` with args. **Always passes `--tls-p2p`.** |
| Mac client | `app/src/server.c` → `run_server_tls()` | Touch ID → discovery → 3 mTLS 1.3 sockets (video, audio, control) |
| Discovery A (LAN) | `app/src/util/mdns_macos.c` | Bonjour: browse → resolve → getaddrinfo (3 serial stages) |
| Discovery B (routerless) | `app/src/util/p2p_macos.m` | Signed BLE wake → phone creates Wi-Fi Direct group → CoreWLAN scan/join → DHCP wait |
| TLS | `app/src/util/tls.c` | TLS 1.3 only, SPKI-pinned server, client cert (ECDSA P-256) |
| Phone daemon | `server/.../net/TlsGate.java`, `device/DesktopConnection.java` | mTLS accept loop, assembles the 3-socket session |
| Phone companion | `companion/.../p2p/*.kt` | BLE GATT server, Wi-Fi Direct group controller |

Things that are already good and should be left alone: `TCP_NODELAY` + `IP_TOS=LOWDELAY` on the client (`net.c`), `setTcpNoDelay` on the server, ECDSA P-256 keys (cheap handshakes), buffered 32 KB `BufferedOutputStream` with per-packet flush on the phone, directed (SSID-specific) CoreWLAN probe scan, hardware decode via VideoToolbox.

---

## 1. Where the time goes (worst-case budget from the code)

Because the launcher forces `--tls-p2p`, **every** connect takes the slowest path:

```
Touch ID prompt (human, blocking, before anything else)
  → BLE scan + GATT challenge/response        up to 20 s (SC_P2P_DEFAULT_TIMEOUT_MS), 2 attempts
  → usleep 250 ms
  → CoreWLAN directed scan loop               up to 13.5 s (1 s sleeps on EBUSY; macOS rate-limits scans)
  → associateToNetwork
  → DHCP wait (50 ms polling)                 up to 10 s
  → 3 × (TCP connect + TLS 1.3 handshake)     SEQUENTIAL, 5 s timeout each; first stream gets 3 attempts × 250 ms
  → read dummy byte + device info → window
```

Phone side in parallel: `WifiP2pGroupController` tries 5 GHz → auto → 2.4 GHz with a 14 s total budget and 3.5 s per `createGroup`.

Side effect worth knowing: the Mac has one Wi-Fi radio, so joining the phone's Wi-Fi Direct group **drops the Mac's normal Wi-Fi/internet** for the whole session. If the Mac and phone are already on the same router, this is pure cost.

---

## 2. Findings, ranked by expected impact

### P0-1. The launcher always forces the slowest path
**Evidence:** `ScrcpyLauncher.swift`, `launch()` appends `"--tls-p2p"` unconditionally (both the direct-binary and `run build` branches).
**Problem:** The non-P2P path (`--tls` with Bonjour, `SC_MDNS_FALLBACK_TIMEOUT_MS = 1500`, default 3000 ms) is seconds faster and keeps the Mac online. `run_server_tls()` already has LAN→BLE-P2P fallback logic (it falls back to P2P if the first LAN stream fails), so P2P-first is not needed for correctness.
**Fix (smallest change):** make the strategy a setting, default **"Auto"**:
1. Probe LAN first: `--tls=auto` / known `mdns_name` (≤1.5 s budget).
2. Only if that fails, fall back to `--tls-p2p`.

`MdnsProber.swift` already knows how to test reachability; reuse it (or add a flag to the C client) rather than inventing a new probe. Keep "Always P2P" as an explicit option for off-router use.
**Risk:** low. The fallback code path already exists in C.

### P0-2. Race LAN against P2P instead of choosing one (optional follow-up to P0-1)
Start Bonjour discovery and the BLE wake concurrently; take whichever yields a reachable endpoint first, and cancel the loser (`sc_p2p_macos_stop_remote` / `sc_p2p_macos_teardown` already exist for cleanup). This removes the "LAN failed, now start the 20 s P2P path" serial penalty.
**Caveat:** BLE wake makes the phone create a Wi-Fi Direct group. If LAN wins, you must send STOP_P2P promptly so the phone tears it down (it also has a 60 s idle timeout, `IDLE_TIMEOUT_MS`).

### P0-3. BLE handshake should be able to return the phone's LAN address and skip Wi-Fi Direct
**Evidence:** `struct sc_p2p_response` already carries `ipv4` + `tls_port`. The hotspot-active case in `run_server_tls()` already uses a BLE-authenticated `ipv4` to connect without a Wi-Fi Direct group.
**Idea:** add a new opcode (e.g. `SC_P2P_OPCODE_START_AUTO = 0x04`; keep the existing opcodes unchanged for compatibility). On the phone: if it has an active Wi-Fi (infrastructure) connection, reply with that IPv4 + port and **do not** create a Wi-Fi Direct group. On the Mac: if the returned IP is on one of the Mac's local subnets (`getifaddrs`), connect directly; otherwise issue the normal START_P2P.
**Why it's valuable:** BLE becomes just an authenticated "arm + where are you?" call (~1 s), and the 10–25 s Wi-Fi Direct bring-up only happens when truly routerless.
**Touch points (must change together):** `app/src/util/p2p_crypto.{c,h}`, `companion/.../p2p/BleP2pCrypto.kt`, `BleGattP2pServer.kt`, `WifiP2pGroupController.kt`, `p2p_macos.m`. Bump/negotiate `SC_P2P_PROTOCOL_VERSION` handling so old/new peers fail cleanly. Add to the existing unit tests (`BleP2pCryptoTest.kt`).
**Risk:** medium (protocol change, both sides). Highest payoff after P0-1.

### P1-1. The three TLS streams are opened one after another
**Evidence:** `run_server_tls()`, the `streams[3]` loop: video, then audio, then control, each doing connect + full handshake + role byte.
**Fix:** open the enabled streams concurrently (one short-lived `sc_thread` per stream, or three non-blocking connects driven from one thread). The phone already handles this: `TlsGate` has `MAX_CONCURRENT_HANDSHAKES = 4`, and `DesktopConnection.openTls` assembles sockets by role in any order, locked to one client fingerprint, with a 10 s assembly window.
**Keep:**
- The "dummy byte" must still be read from the **first enabled** stream (video → audio → control), exactly as today.
- Preserve the first-stream retry logic for the P2P post-DHCP window, but apply it once, not per stream.
- On any failure, close all sockets already opened.

**Expected gain:** small on a quiet LAN (a few hundred ms), larger on Wi-Fi Direct or a congested network, where each sequential handshake pays several RTTs plus phone-side JVM/cert work.
**Pitfall, read P1-3 first:** failed handshakes are counted against an IP-based throttle on the phone.

### P1-2. Touch ID is serialized in front of all discovery
**Evidence:** `run_server_tls()` calls `sc_tls_macos_authenticate_session()` (blocks on a semaphore with `DISPATCH_TIME_FOREVER`) before mDNS/BLE starts. `tls_auth_macos.m` sets no LocalAuthentication reuse window, so every launch prompts.
**Options (pick consciously, these are security trade-offs the owner must approve):**
- **(a) Overlap, don't skip:** start Bonjour browse (read-only, no side effects) on a background thread while the Touch ID prompt is up. Safe: it only discovers, it doesn't wake the phone.
- **(b) Do not** start the BLE wake before authentication unless the owner explicitly accepts that the phone will begin forming a Wi-Fi Direct group before the user has authenticated. (Credentials are derived from the signed challenge, so it isn't a credential leak, but it changes the "user presence first" property.)
- **(c) Session reuse:** `LAContext.touchIDAuthenticationAllowableReuseDuration` (or keeping the unlocked passphrase in the long-running MirrorGuard app for N minutes) would make reconnects instant. This weakens per-session user presence, so make it an opt-in setting with a short, visible window, never a default.

### P1-3. Phone-side throttling can turn retries into mystery multi-second stalls
**Evidence:** `TlsGate.java`: `RATE_LIMIT_THRESHOLD = 5` failures per IP, then exponential backoff from 2 s up to 60 s (`recordFailure`). `HANDSHAKE_TIMEOUT_MS = 3000` on the server vs `SC_TLS_HANDSHAKE_TIMEOUT_MS = 5000` on the client. A timed-out or aborted handshake throws an `IOException` and counts as a failure.
**Implications for any change above:**
- Parallelizing + aggressive retries can trip the lockout. Bound retries (≤3 total per session) and don't retry on pin mismatch / unpaired errors.
- Align the timeouts (client slightly **above** server, or both around 3–4 s) so the client doesn't give up on an attempt the server is still counting.
- Surface the lockout to the user: if the phone closes the socket immediately after TCP accept, log "possibly rate-limited by phone, wait N s" instead of a generic failure.

### P2-1. Bonjour discovery runs three serial stages
**Evidence:** `sc_mdns_discover()` does Browse → Resolve → GetAddrInfo, each pumped separately against one shared deadline.
**Fix:** when the instance name is known (it is, via `mdns_name`), skip Browse (already done) and consider caching the last resolved `ip:port` per device in `~/.config/scrcpy-tls/` and trying a direct TCP connect to it first (≈ one RTT). Fall back to Bonjour if it fails. Validity is still enforced by SPKI pinning, so a stale or spoofed IP can't succeed, only waste a timeout, so cap the cached attempt at ~500 ms.

### P2-2. BLE discovery latency
- **Phone advertising:** `BleGattP2pServer.kt:~231` uses `ADVERTISE_MODE_BALANCED`. While the daemon is armed, `ADVERTISE_MODE_LOW_LATENCY` (~100 ms interval) shortens discovery noticeably; drop back to BALANCED/LOW_POWER when disarmed. Costs some battery only while armed.
- **Mac scanning:** `p2p_macos.m:~140` scans with `services:nil` and `AllowDuplicates`. CoreBluetooth can only filter on advertised **service UUIDs**, not service data. If the RPI is currently in service data (`SC_P2P_ADV_UUID_16 "F5C2"`), consider also advertising the 128-bit GATT service UUID (in the scan response if the primary packet is full) so the Mac can scan with a UUID filter. Verify the legacy-advertising 31-byte limits on the target phones before relying on this.
- Cache the last-seen peripheral identifier and try `retrievePeripheralsWithIdentifiers:` + direct `connectPeripheral` before scanning.

### P2-3. Wi-Fi Direct group bring-up (phone side)
- `WifiP2pGroupController.kt:~248-254` plan is 5 GHz → auto → 2.4 GHz with `CREATE_GROUP_TIMEOUT_MS = 3500`. On devices known to support 5 GHz GO, lower the first attempt's timeout so a failing 5 GHz attempt falls through sooner, and **remember the last band that worked** (persist per-device) to try it first.
- Always log and show the negotiated band. A silent fallback to 2.4 GHz is a common reason a stream feels "slow" even though connect succeeded (see §4).
- Leave the CoreWLAN scan loop alone: it already uses a directed SSID probe, and the `EBUSY` cooldown is an OS limit.

### P3. Minor / hygiene
- `TlsGate.checkClientTrusted()` calls `reloadAuthorizedClients()` (disk read + parse) on **every** handshake, i.e. 3× per session. Cache with `lastModified()` and re-read only on change.
- TLS session resumption: the client never reuses `SSL_SESSION`s. Expected gain is small because ECDSA P-256 is cheap and TLS 1.3 is already 1-RTT. Do this last and only if measurement shows handshake CPU on the phone matters. Be careful: resumption must not bypass the client-fingerprint check.
- `ScrcpyLauncher.swift` contains a hardcoded fallback path (`/Users/redshifted/Downloads/scrcpy-master 3`). Not networking, but it will break for anyone else.

---

## 3. Step 0: measure before changing anything

The code already logs stage timings. Ask the user to run once and paste the output:

```
Stage 4 P2P ready in … ms (ble_discover=… gatt_go=… wifi_scan=… wifi_join=… dhcp=… ip=…)
Pinned TLS 1.3 mTLS streams established in … ms
```

Then add the missing numbers so the whole pipeline is visible in one place (monotonic clock, one log line per phase, plus a summary):

1. `t_launch` → `t_touchid_done`
2. discovery (mDNS or BLE) and which path won
3. per-stream: TCP connect ms, TLS handshake ms, role-byte ms
4. `t_first_video_frame` (this is what the user actually feels)

Interpretation guide:
- **`ble_discover` large** → P2-2.
- **`wifi_scan` large / EBUSY** → macOS limit; avoid P2P when LAN works (P0).
- **`dhcp` large** → phone GO/DHCP slowness; check band, try the other band.
- **TLS total large (>500 ms)** → P1-1, P1-3.
- **Everything fast but video janky** → §4.

Also ask the user to say which "slow" they mean: **slow to connect**, or **laggy/choppy once connected**. They need different fixes.

---

## 4. If streaming itself is slow (after connect)

Defaults in play: `--max-size=1920`, `--max-fps=60`, `--video-buffer=0`, encoder bitrate **8 Mbps** (`Options.java: videoBitRate = 8000000`), I-frame interval **10 s** (`SurfaceEncoder.java:31`).

- **Check the band first.** 2.4 GHz Wi-Fi Direct will not sustain 1080p60 comfortably. If the log says 2.4 GHz, expect stutter regardless of code changes.
- Add an **adaptive profile**: on 2.4 GHz or high measured RTT, auto-select `--max-size=1280 --max-fps=30 --video-bit-rate=4M`; on 5 GHz keep the current profile. Expose it as a "Network: Auto" option next to the existing `low_latency/native/custom` profiles.
- A 10 s I-frame interval makes any decode error or dropped config take up to 10 s to recover. Consider 1–2 s (small bitrate cost) or request sync frames on demand.
- Ensure the Mac side keeps `video_buffer=0` only when RTT jitter is low. On a jittery link a small buffer (e.g. 30–50 ms) trades a little latency for far fewer stalls. Make it part of the adaptive profile.
- `sc_tls_send/recv` hold a per-connection mutex around each `SSL_read`/`SSL_write`. This is correct (OpenSSL objects aren't thread-safe for concurrent use) and not a bottleneck on the current design. Don't "optimize" it away.

---

## 5. Invariants that must not regress

Any agent change must keep all of these:

1. TLS 1.3 only, mutual authentication, SPKI SHA-256 pin verified **before** any application bytes.
2. `SSL_VERIFY_NONE` + manual pin check stays as-is; do not switch to CA validation or skip the pin for "trusted LAN".
3. Cached IPs/peripheral IDs are hints only. They must never replace authentication.
4. BLE commands stay signed with a monotonic counter and challenge (no replay).
5. The phone must still reject connections while disarmed and must still lock session assembly to one client fingerprint.
6. Secrets (`passphrase`, `ble_key`, creds) keep being zeroed with `OPENSSL_cleanse` on every exit path, including new threads and early returns.
7. Failure paths must still tear down the remote Wi-Fi Direct group (`sc_p2p_macos_stop_remote`) so the phone isn't left with an open group.

---

## 6. Suggested order of work

| # | Change | Effort | Expected effect |
|---|---|---|---|
| 1 | Step 0 instrumentation + collect real numbers | S | Tells us which of the below matters |
| 2 | P0-1: launcher "Auto" strategy (LAN first, P2P fallback) | S | Largest win when on the same Wi-Fi; keeps Mac online |
| 3 | P1-3: align timeouts, bound retries, show lockout message | S | Removes unexplained stalls; prerequisite for #4 |
| 4 | P1-1: parallel stream connect | M | Faster handshake phase |
| 5 | P1-2(a): overlap Bonjour browse with Touch ID | S | Hides discovery latency behind the prompt |
| 6 | P2-1/P2-2/P2-3: cached endpoint, BLE tweaks, band memory | M | Shaves the P2P path |
| 7 | P0-3: `START_AUTO` BLE opcode | L | Biggest improvement for the BLE flow; do once #2 is proven |
| 8 | §4 adaptive network profile | M | Fixes "connected but choppy" |
| 9 | P3 items | S | Cleanup |

**Acceptance criteria**
- On the same LAN with the daemon armed: time from Touch ID success to first video frame ≤ ~2 s (LAN path), Mac stays on its normal Wi-Fi.
- Routerless: no regression in success rate versus today; stage timings logged.
- Parallel connect: 100 consecutive connect/disconnect cycles with no phone-side rate-limit lockout and no leftover Wi-Fi Direct group.
- Pin mismatch, unpaired key, and disarmed-phone cases still fail closed with the same error messages.

---

## 7. Not verified

- Nothing was compiled or executed. Line numbers are approximate and refer to this zip snapshot.
- I did not read all of `scrcpy.c`, `demuxer.c`, `decoder.c`, `MonitorService.kt`, or the pairing script end to end. The findings above come from the connection, TLS, BLE/P2P, mDNS, and phone-side gate code.
- Estimated gains are reasoned from timeouts and sleeps in the code. Treat §3 measurements as the source of truth.
