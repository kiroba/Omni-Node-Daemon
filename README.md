# Omni-Node-Daemon

The Omniverse node daemon as its own Android app: a one-tap **Network** switch that keeps you
connected to people nearby, even when your other Omni apps are closed. Your own mesh: no accounts,
no outside service, no one who can switch it off. (Directive v7, step 1: this ships and passes field tests on real phones *before*
the daemon is ever merged into Omni-Hub.)

**Current: Omni Node 0.5.7** (`VERSION` is the one version source), shipping daemon **8.33.2**.
Released as `v0.5.7-prealpha` on Nov 16, 2026 (Android APK + Windows + Linux archives from the
same release). Field proof so far: on Nov 14, 2026 the desktop node synced with a phone on the
same LAN and over the internet rendezvous — 128 reconciles, 0 errors, stores converged (flow
proven phone → desktop; phone inbound still 0 events).

## What it does
- **ON**: starts a foreground service (`START_STICKY`, type *connected device*) in its own process,
  running the embedded [Omni-Daemon](https://github.com/kiroba/Omni-Daemon) with zero setup:
  IPC `127.0.0.1:5000`, telemetry `:9100`, P2P sync `:5005`, UDP beacons `:9101`.
- **OFF** (in the app or from the notification): the service stops and its process exits, so every
  socket closes. Nothing half-running.
- One plain status line in the app and the notification: `Network status: Off`,
  `Looking for nearby people...`, `Connected to N nearby`, `Problem: <reason>`.
- Comes back after a reboot or update only if you left it ON. Asks once, in plain words, to skip
  battery optimisation.
- **Locked loopback:** sets `OMNI_LOCAL_TOKEN=1` (daemon v8.19.0+), so other apps on the phone can't
  use `:5000`/`:9100` without the token in the app's private storage.
- **Nearby radios (0.2.0):** BLE and Wi-Fi Aware discovery live in Omni Node, with an Add peer
  list and an Internet status line (reachable directly, through the router, or not yet).
- **Relay calls (0.3.0, opt-in, off by default):** lets this phone relay OmniCast calls for people
  who can't connect directly. It only relays while the phone is **charging and on unmetered
  Wi-Fi/Ethernet**, never on mobile data, with a daily cap (250 MB, 1 GB default, 5 GB). The card
  shows why it's waiting, active calls, MB used today, and whether the router opened the ports.
  Desktops running Omni-Daemon relay by default, so phones are only a backup.

- **Pair a device (0.4.0, needs daemon v8.24.0):** Show a code (6 digits, 5 minutes, 5 tries, plus
  the pairing text to paste), Enter a code (or `123456 192.168.1.20` if the other device isn't found),
  the paired devices (tap one to remove it) and a Quiet mode line. Once paired, the node's beacons
  carry only a rotating token and `:5005` stays silent for anyone who isn't paired. Unpaired phones
  behave as before. The daemon side is documented in Omni-Daemon `Admin/docs/QUIET_MESH.md`. No QR
  drawing on the phone before 0.6.0; the desktop draws one when `qrcode` is installed.

- **Pair by QR (0.6.0):** Show a code also draws the QR (screen kept out of screenshots while it shows);
  Scan a code opens the camera (asked only when tapped; denied falls back to Enter a code) and pairs
  through the same path as pasted text. ZXing embedded scanner, no Google Play services.

- **Scan a code on the desktop (0.6.1):** the laptop reads a phone's pairing QR with its camera. The camera
  opens only when Scan a code is clicked and closes on a read, Cancel, 60 s, or when the app loses focus.
  Nothing is recorded or logged. Uses OpenCV (`opencv-python-headless==4.10.0.84`, offline, Apache-2.0), installed by the launcher.
- **Desktop draws the QR (0.6.2):** the launchers now install `qrcode==8.2` (pure Python, offline), so Show a code on the
  laptop draws a QR the phone can scan. Before 0.6.2 nothing installed it, and the QR stayed hidden.


- **Game match results (0.5.2, needs daemon v8.28.0):** the embedded daemon takes finished matches
  from Omni games (first: Plaza Brawler) on loopback `POST :5000/api/games/match` (Omni Node token
  required, like every app call) and lists them on `GET /api/games/matches`. Results are signed
  `game_match` events that sync to your other devices and stay out of the social feed. Apps can check
  node-health `features` for `games_match`. Daemon side: Omni-Daemon `Admin/docs/GAMES_MATCH.md`.

- **LAN encounters (0.5.3, needs daemon v8.29.0):** opt-in, StreetPass-style. With encounters on,
  nodes on the same network notice each other by a rotating beacon id, swap a signed card holding only
  a display name on first meeting, and run a rate-limited catch-up sync afterwards. Manage them on
  loopback `GET/DELETE :5000/api/encounters` and `/api/encounters/settings` (node-health `features`
  lists `encounters`). Off by default. From 0.5.4 (daemon v8.31.0) the app has a People you met section: a switch, your display
  name, the list of people you met, and Forget / Forget everyone. Daemon side: Omni-Daemon `Admin/docs/ENCOUNTERS.md`.

- **Bluetooth encounters (0.6.6, needs daemon v8.35.0):** with People you met on, the phone also sends a
  second, non-connectable BLE advertisement (UUID `0xFFA3`) holding only the daemon's rotating encounter id
  (`0x01` + 16 random bytes, new every 15 min, restarted on each rotation), and listens for others. Heard ids
  go to the daemon (`POST :5000/api/encounters/ble/sightings`, memory only), which finishes the meeting over
  whatever already reaches that phone (Wi-Fi Aware, a shared network, an earlier BLE introduction). Turning
  encounters off stops the advertisement within a minute. The Nearby devices permission is asked when you
  turn the switch on. Logic in `omni_node_entry.py` (`ble_enc_advert_json`, `ble_enc_report_json`), covered by
  `scripts/entry_smoke.py`. Not yet tried on two real phones.

- **Private Bluetooth discovery (0.6.6, needs daemon v8.35.0 `ble_rpa`):** the `0xFFA0` advert no longer
  carries the first 16 bytes of the node key. It carries a rotating resolvable token (`0x02` + nonce + HMAC
  tags keyed from each pairing's mesh key, new every ~15 min with jitter, advert restarted on each rotation):
  only paired devices can tell it is you, strangers see random bytes. With no pairing (or an older daemon)
  the phone does not advertise `0xFFA0` at all. Heard tokens go to the daemon (`POST /api/ble/nearby`), which
  resolves them; GATT introductions run only with devices that resolved. Old-format adverts are ignored.
  While encounters are on both adverts run; on a phone that allows only one, `0xFFA3` wins. Logic in
  `omni_node_entry.py` (`ble_advert_json`, `ble_nearby_json`). Daemon docs: `Admin/docs/BLE_DISCOVERY.md`.

- **No key before proof (0.6.7, needs daemon v8.36.0 `ble_intro_v3` + `aware_rpa`):** the GATT introduction
  no longer hands the node key to whoever connects. The phone relays bytes to the daemon's
  `POST /api/ble/intro`: nonces both ways, the connecting side proves the pairing (HMAC keyed from the pairing),
  then the serving side, and only then do the introductions move, encrypted (AES-GCM, session key from both
  nonces). Strangers get a random nonce and are disconnected; attempts per device are limited (memory only).
  Old-version peers fail closed. The Wi-Fi Aware publish carries `{"r": rotating token, "p": port}` instead of
  the key (separate HKDF label, unlinkable to the BLE token); peers' tokens are resolved by the daemon before
  any data path, and there is no publish with no pairing. Logic in `omni_node_entry.py` (`ble_intro_json`,
  `aware_token_json`, `aware_resolve_json`). Daemon docs: `Admin/docs/BLE_DISCOVERY.md`.

- **Invitation v2 (0.6.10, needs daemon v8.37.0 `pair_invite_v2`):** the pairing QR no longer carries the
  pairing's secret mesh key. It carries a one-time offer secret that only authenticates the exchange; the mesh
  key is made on the showing device and handed over sealed inside the authenticated exchange. No app code
  change: the app draws and scans whatever the daemon offers. A v1 QR shown by an older Node still scans; an
  older Node scanning a v2 QR refuses it, so type the 6-digit code there. `entry_smoke.py` asserts the drawn
  QR has no `mk`. Daemon docs: `Admin/docs/QUIET_MESH.md`.
- **Meets between paired phones (0.6.9, needs daemon v8.36.3 `encounters_introduced`):** a finished GATT
  introduction (`done`) is no longer read as a refusal. Daemons 8.36.0-8.36.2 also sent `close` on the last
  step, so the connecting phone dropped its final message and logged `client_refused (http_200)`, and the other
  phone never got its introduction (Dec 27 Verde + Samsung test). "People you met" now also lists paired phones
  met over Bluetooth, and with pairings but no meeting yet it says what still has to happen. A QR pairing alone
  is not listed as a meeting. Logic in `omni_node_entry.py` (`intro_answer`); daemon docs: `Admin/docs/ENCOUNTERS.md`.

- **Per-pairing Wi-Fi Aware passphrase (0.6.8, needs daemon v8.36.1 `aware_psk`):** the Aware data path no
  longer uses one app-wide passphrase (anyone with the APK could join it). Each data path gets a passphrase the
  daemon derives from that pairing's key and both peers' rotating Aware tokens (`HKDF ... "OMNI_AWARE_PSK_V1"`),
  handed to the app over loopback with the local token (`POST /api/radio/aware-psk`) and never logged. Both
  sides derive the same value, it changes with every token rotation, and only peers that resolved each
  other's token get one; strangers and old daemons get no data path (no shared fallback). Peers echo the token
  they saw (`"e"`) so both bind the same pair. Logic in `omni_node_entry.py` (`aware_psk_json`).

## One app, every platform (0.5.0)
Omni Node on Android and on the desktop (Windows, macOS, Linux) is **one app**: the screen state and
every action come from one shared core in Omni-Daemon (`Admin/omni_node_core.py`, words in
`omni_node_words.py`). The Kotlin code here only renders the core's `ui_state()` and sends taps to
`do()` through Chaquopy (`NodeCore.kt`, `omni_node_entry.py`). It keeps just the Android environment:
the foreground service and boot start, permissions, radios, charging/Wi-Fi/battery-saver facts
(`NodeEnv.kt`), the screen lock before the token, the clipboard and the notification. CI's `parity` job
(`scripts/check_parity.py`) fails if a `.kt` file spells out Node words. Architecture, env adapter and
iOS notes: Omni-Daemon `Admin/docs/NODE_SHARED_CORE.md`.

New with the shared core, on both platforms at once: an **Internet** switch ("Open a port on my
router"), **Check for updates** (newest release here, daily and on demand) and the version line
"Omni Node 0.5.0 · daemon v8.27.0".

**One version, one release.** `VERSION` is the only Omni Node version. Gradle reads it for the APK,
and `fetch_daemon.sh` / `scripts/package_desktop.py` write it into the APK and every desktop archive.
One `v*` tag (it must start with `v<VERSION>`) builds the APK plus `omni-node-windows-x64.zip`,
`omni-node-linux.tar.gz` and `omni-node-macos.tar.gz` from the same Omni-Daemon commit. Each desktop
archive is smoke-tested on its own OS. The release is published only after the whole set is checked.

## One copy of the daemon
The Python daemon is developed and tested only in kiroba/Omni-Daemon. This repo packages it:
`scripts/fetch_daemon.sh <ref>` copies `omni_live_daemon_server.py` plus every `omni_*` module it
imports (signing, negentropy, wan, relay...) into `app/src/main/python/` at build time (git-ignored
here; the list lands in `DAEMON_FILES`). Embedded with [Chaquopy](https://chaquo.com/chaquopy/)
(Python 3.11 + `cryptography`).

## Build
CI (`.github/workflows/build.yml`) pins one Omni-Daemon commit, runs the parity check and an entry
smoke test on CPython (the daemon plus the shared core through the same calls the Kotlin screens make),
builds a debug APK (arm64-v8a + x86_64) and checks that the core is inside it, and builds and
smoke-tests the three desktop archives. Tags publish all four in one pre-release. Manual run:
Actions > build > Run workflow, optionally with a daemon tag.

## Not yet
- Field tests of Relay calls: charging/Wi-Fi gating, router port mapping, and calls between
  different networks. (OmniCast's first real two-phone, different-networks trial is the friend
  test on Nov 18/19, 2026.)
- Automatic token handoff to other Omni apps (needs one signing key across the apps). For now, **Connect apps** shows the token behind the screen lock to paste into each app.
- The two-phone field test (the gate before any Omni-Hub merge): two phones introducing over
  BLE and pairing on one Wi-Fi is still unproven — desktop ↔ phone sync is proven (Nov 14,
  2026), phone ↔ phone is not yet.
- Release signing / developer registration (limited-distribution account).
