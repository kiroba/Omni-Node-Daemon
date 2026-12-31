"""Omni Node inside the Android app: starts the daemon (OmniDaemonService, own ":daemon" process) and
hands the Kotlin screens the shared Node core (kiroba/Omni-Daemon Admin/omni_node_core.py).

Kotlin keeps only Android environment code (service, boot, permissions, radios, charging/Wi-Fi facts,
screen lock, clipboard). Everything the screen says and decides comes from the core, through these
functions, as JSON strings (simple to pass through Chaquopy):

    ui_state_json(files_dir, env_json, refresh)        -> NodeCore.ui_state()   (screen process)
    do_json(files_dir, action, args_json, env_json)    -> NodeCore.do()         (screen process)
    duties_json(files_dir, env_json, force_peers)      -> NodeCore.sync()       (:daemon process)
    words_json(files_dir)                              -> every Node word       (notification labels)
    apk_update_json(files_dir, current, env_json)      -> newest release APK    (in-app update, Android only)

The daemon reads its settings from the environment and its paths from HOME / cwd when it is
imported, so everything is set before the import. Stopping = the service kills this process; the
OS closes every socket, so there is no half-stopped state.
"""
import json
import os
import sys
import threading

_started = False
_error = None
_core = None
_core_lock = threading.Lock()


def _run():
    global _error
    try:
        import omni_live_daemon_server as daemon
        daemon.main()
    except BaseException as e:  # noqa: BLE001 - reported to the UI as "Problem: ..."
        _error = f"{type(e).__name__}: {e}"
        print(f"[omni-node] daemon stopped: {_error}", file=sys.stderr, flush=True)


def _home(files_dir: str):
    """~ is the app's files dir in both processes: ~/.omniverse (node key), ~/.omni (tokens, settings)."""
    os.makedirs(files_dir, exist_ok=True)
    os.environ["HOME"] = files_dir
    os.environ.setdefault("NO_PROXY", "127.0.0.1,localhost,::1")


def start(files_dir: str, node_name: str = None) -> bool:
    """files_dir = Context.getFilesDir(): app-private, survives updates, removed on uninstall.
    node_name (e.g. Build.MODEL) is what a paired device shows for this phone (daemon v8.24.0+)."""
    global _started
    if _started:
        return False
    _home(files_dir)
    os.environ["OMNI_LOCAL_TOKEN"] = "1"            # other apps on the phone must not reach :5000
    os.environ["OMNI_RELAY"] = "off"                # phone relay only via Relay calls (core policy)
    os.environ["PYTHONUTF8"] = "1"
    try:                                             # the Internet switch, before the daemon's first check
        import omni_node_core as C
        upnp = C.Settings(defaults=C.profile({"platform": "android"})["defaults"])["internet_on"]
        os.environ.setdefault("OMNI_UPNP", "1" if upnp else "0")
    except Exception:  # noqa: BLE001 - an older daemon without the core: keep its default
        pass
    if node_name:
        os.environ.setdefault("OMNI_NODE_NAME", str(node_name)[:40])   # Pair a device shows this name
    os.chdir(files_dir)                              # continuity_events.db lives here
    threading.Thread(target=_run, name="omni-daemon", daemon=True).start()
    _started = True
    return True


def error() -> str:
    return _error or ""


def daemon_ref() -> str:
    try:
        with open(os.path.join(os.path.dirname(__file__), "DAEMON_REF"), encoding="utf-8") as f:
            return f.read().strip()
    except OSError:
        return "unknown"


# ---- the shared core ----------------------------------------------------------------------------

def _env(env_json: str) -> dict:
    try:
        env = json.loads(env_json or "{}")
    except ValueError:
        env = {}
    env = env if isinstance(env, dict) else {}
    env.setdefault("platform", "android")
    if _error:
        env["node_error"] = _error[:120]
    return env


def core(files_dir: str, env_json: str = "{}"):
    """One NodeCore per process (the screen and the :daemon service each have their own)."""
    global _core
    with _core_lock:
        _home(files_dir)
        import omni_node_core as C
        if _core is None:
            _core = C.NodeCore(env=_env(env_json))
            _cache_words()
        else:
            _core.set_env(_env(env_json))
        return _core


def _cache_words():
    """~/.omni/node_words.json: lets the service label its notification before Python is up."""
    try:
        import omni_node_words as W
        path = os.path.join(os.environ["HOME"], ".omni", "node_words.json")
        os.makedirs(os.path.dirname(path), exist_ok=True)
        data = json.dumps(W.all_words())
        try:
            with open(path, encoding="utf-8") as f:
                if f.read() == data:
                    return
        except OSError:
            pass
        with open(path + ".tmp", "w", encoding="utf-8") as f:
            f.write(data)
        os.replace(path + ".tmp", path)
    except Exception:  # noqa: BLE001 - only a cache
        pass


def ui_state_json(files_dir: str, env_json: str = "{}", refresh: bool = True) -> str:
    c = core(files_dir, env_json)
    if refresh:
        c.refresh()
    return json.dumps(c.ui_state())


def do_json(files_dir: str, action: str, args_json: str = "{}", env_json: str = "{}") -> str:
    c = core(files_dir, env_json)
    try:
        args = json.loads(args_json or "{}")
    except ValueError:
        args = {}
    return json.dumps(c.do(str(action), args if isinstance(args, dict) else {}))


def duties_json(files_dir: str, env_json: str = "{}", force_peers: bool = False) -> str:
    """The :daemon service's tick: read the node, apply Relay calls policy + router port, re-hand peers."""
    c = core(files_dir, env_json)
    return json.dumps(c.sync(bool(force_peers)))


def words_json(files_dir: str) -> str:
    _home(files_dir)
    import omni_node_words as W
    return json.dumps(W.all_words())


# ---- in-app update (Android only: the desktop shells open the release page instead) --------------

APK_RELEASES_URL = "https://api.github.com/repos/kiroba/Omni-Node-Daemon/releases?per_page=5"


V7A_APK_MARK = "armeabi-v7a"          # the 32-bit APK's asset name carries this (omni-node-android-armeabi-v7a.apk)
_32BIT_ABIS = {"armeabi-v7a", "armeabi"}


def apk_wants_32bit(abis) -> bool:
    """True when this APK is the 32-bit one (its ABIs, e.g. BuildConfig.OMNI_ABIS "armeabi-v7a").
    Unknown or empty = the regular arm64-v8a/x86_64 APK, which is what every build before the ABI-aware picker was."""
    names = [a.strip().lower() for a in str(abis or "").split(",") if a.strip()]
    return bool(names) and all(a in _32BIT_ABIS for a in names)


def apk_asset_for(assets, abis=""):
    """The release asset this phone should install, or None. The 32-bit APK takes only an asset named
    for armeabi-v7a; every other APK takes an .apk that is not the 32-bit one. Never the first .apk blindly:
    an arm64 APK can't install on a 32-bit phone, and a 32-bit one would downgrade a 64-bit phone."""
    apks = [a for a in (assets or []) if isinstance(a, dict)
            and str(a.get("name") or "").lower().endswith(".apk") and a.get("browser_download_url")]
    want32 = apk_wants_32bit(abis)
    for a in apks:
        if (V7A_APK_MARK in str(a.get("name") or "").lower()) == want32:
            return a
    return None


def pick_apk_release(releases, current: str, abis: str = "") -> dict:
    """Newest non-draft release (pre-releases count) that carries an .apk for this APK's ABIs, compared
    with current. A release without one (a desktop-only fix, or for a 32-bit phone a release from before
    the 32-bit APK was attached) is skipped, so the phone never offers what it can't install."""
    import omni_node_core as C
    best = None
    for r in releases if isinstance(releases, list) else []:
        if not isinstance(r, dict) or r.get("draft"):
            continue
        v = C.parse_version(str(r.get("tag_name") or ""))
        a = apk_asset_for(r.get("assets"), abis)
        if v and a and (best is None or v > best[0]):
            best = (v, r, a)
    abi_word = "armeabi-v7a" if apk_wants_32bit(abis) else "arm64-v8a,x86_64"
    if best is None:
        return {"latest": "", "tag": "", "page_url": "", "apk_url": "", "apk_name": "", "size": 0,
                "newer": False, "abis": abi_word}
    v, r, a = best
    cur = C.parse_version(current)
    return {"latest": ".".join(map(str, v)), "tag": r.get("tag_name") or "", "page_url": r.get("html_url") or "",
            "apk_url": a.get("browser_download_url") or "", "apk_name": a.get("name") or "",
            "size": int(a.get("size") or 0), "newer": cur is None or v > cur, "abis": abi_word}


def _fetch_releases(timeout: float = 8.0):
    import urllib.request
    import omni_node_core as C
    url = os.environ.get("OMNI_NODE_APK_UPDATE_URL", "").strip() or APK_RELEASES_URL
    req = urllib.request.Request(url, headers={"Accept": "application/vnd.github+json",
                                               "User-Agent": f"OmniNode/{C.node_version()}"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read() or b"[]")


def apk_update_json(files_dir: str, current: str = "", env_json: str = "{}", abis: str = "") -> str:
    """{ok, newer, latest, tag, page_url, apk_url, apk_name, size, abis, line} or {ok: false, error, line}.
    current = the installed versionName (BuildConfig); abis = this APK's ABIs (BuildConfig.OMNI_ABIS). The answer is also saved as the core's update
    state, so the Updates line and the "Get it" button on every screen agree with it. Never raises."""
    try:
        c = core(files_dir, env_json)
        import time
        import omni_node_core as C
        import omni_node_words as W
    except Exception as e:  # noqa: BLE001 - the screen shows the reason, never crashes
        return json.dumps({"ok": False, "newer": False, "error": type(e).__name__, "line": type(e).__name__})
    current = (current or C.node_version()).strip()
    try:
        info = pick_apk_release(_fetch_releases(), current, abis)
    except Exception as e:  # noqa: BLE001 - no network, GitHub down, rate limit, bad JSON
        reason = str(getattr(e, "reason", None) or getattr(e, "code", None) or type(e).__name__)[:80]
        return json.dumps({"ok": False, "newer": False, "error": reason, "line": W.update_failed(reason)})
    info["ok"] = True
    info["line"] = W.update_available(info["latest"]) if info["newer"] else W.update_newest(current)
    try:
        c.settings.set(update={"latest": info["latest"], "tag": info["tag"], "url": info["page_url"],
                               "newer": info["newer"], "error": "", "checked": int(time.time())})
    except Exception:  # noqa: BLE001 - only the shared banner; the answer above still stands
        pass
    return json.dumps(info)


# ---- Bluetooth encounters (daemon v8.35.0+, Omni Node 0.6.6) -------------------------------------
# NodeRadio (Kotlin) owns the radio and stays dumb: it advertises whatever ble_enc_advert_json() says and
# hands every raw 0xFFA3 service-data value it heard to ble_enc_report_json(). The frame logic, the
# opt-in check and the daemon calls live here, so CI can test them without a phone.
#   Frame (Omni-Daemon omni_ble_discovery_engine.encode_enc_service_data): 0x01 + 16-byte rotating enc id.
#   Nothing in it is stable: no node key, node id, name, or device address.
ENC_SERVICE_UUID = "0000FFA3-0000-1000-8000-00805F9B34FB"
ENC_FRAME_VERSION = 0x01
ENC_REPORT_MAX = 32                    # daemon BLE_ENC_REPORT_MAX
ENC_CHECK_MIN_MS = 5_000
ENC_CHECK_MAX_MS = 60_000              # NodeRadio's normal refresh tick
_HEX = set("0123456789abcdef")


def parse_enc_frame(data_hex) -> str:
    """The 32-hex encounter id in a 0xFFA3 service-data value (hex string), or "" when it isn't a
    version-1 frame. Same rule as the daemon's decode_enc_service_data."""
    h = str(data_hex or "").strip().lower()
    if len(h) != 34 or any(c not in _HEX for c in h) or int(h[:2], 16) != ENC_FRAME_VERSION:
        return ""
    return h[2:]


def enc_report_body(raw_values) -> dict:
    """{"seen": [...]} for POST /api/encounters/ble/sightings: valid frames only, de-duplicated, at most
    ENC_REPORT_MAX, in the order heard. Raw values are hex strings straight from the scanner."""
    out = []
    for v in raw_values if isinstance(raw_values, list) else []:
        enc = parse_enc_frame(v)
        if enc and enc not in out:
            out.append(enc)
        if len(out) >= ENC_REPORT_MAX:
            break
    return {"seen": out}


def advert_from_daemon(code: int, body) -> dict:
    """What NodeRadio should advertise, from GET /api/encounters/ble. {on, uuid, data_hex, check_in_ms,
    reason}. Off (and nothing advertised) unless the daemon says encounters are on AND its frame is valid."""
    off = {"on": False, "uuid": ENC_SERVICE_UUID, "data_hex": "", "check_in_ms": ENC_CHECK_MAX_MS}
    if code == 404:
        return dict(off, reason="daemon_too_old")
    if code != 200 or not isinstance(body, dict):
        return dict(off, reason=f"daemon_http_{code}")
    if body.get("enabled") is not True:
        return dict(off, reason="encounters_off")
    data = str(body.get("service_data_hex") or "").lower()
    enc = parse_enc_frame(data)
    if not enc or enc != str(body.get("enc") or "").lower():
        return dict(off, reason="bad_frame")
    try:
        left_ms = int(float(body.get("expires_in_s") or 0) * 1000) + 1000
    except (TypeError, ValueError):
        left_ms = ENC_CHECK_MAX_MS
    return {"on": True, "uuid": ENC_SERVICE_UUID, "data_hex": data, "reason": "",
            "check_in_ms": max(ENC_CHECK_MIN_MS, min(ENC_CHECK_MAX_MS, left_ms))}


def _local_call(path: str, body: dict = None, timeout: float = 4.0) -> tuple:
    """(status, json) from this phone's daemon on loopback :5000, with the local token. Never raises."""
    import urllib.error
    import urllib.request
    port = os.environ.get("OMNI_IPC_PORT", "").strip() or "5000"
    tok_file = os.environ.get("OMNI_LOCAL_TOKEN_FILE", "").strip() or os.path.join(
        os.environ.get("HOME", ""), ".omni", "local_token")
    try:
        with open(tok_file, encoding="utf-8") as f:
            token = f.read().strip()
    except OSError:
        token = ""
    data = None if body is None else json.dumps(body).encode("utf-8")
    req = urllib.request.Request(f"http://127.0.0.1:{port}{path}", data=data,
                                 method="GET" if body is None else "POST",
                                 headers={"Content-Type": "application/json", "X-Omni-Local-Token": token})
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    try:
        with opener.open(req, timeout=timeout) as r:
            return r.status, json.loads(r.read() or b"{}")
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read() or b"{}")
        except ValueError:
            return e.code, {}
    except (OSError, ValueError) as e:
        return 0, {"error": type(e).__name__}


def ble_enc_advert_json(files_dir: str) -> str:
    """NodeRadio's tick: should this phone advertise its rotating encounter id over Bluetooth, and what."""
    _home(files_dir)
    code, body = _local_call("/api/encounters/ble")
    return json.dumps(advert_from_daemon(code, body))


def ble_enc_report_json(files_dir: str, raw_json: str = "[]") -> str:
    """Hands the 0xFFA3 values NodeRadio heard to the daemon. {ok, sent, off?, status}. The daemon keeps
    them in memory only and refuses them (409) while encounters are off."""
    _home(files_dir)
    try:
        raw = json.loads(raw_json or "[]")
    except ValueError:
        raw = []
    body = enc_report_body(raw)
    if not body["seen"]:
        return json.dumps({"ok": True, "sent": 0, "status": 0})
    code, out = _local_call("/api/encounters/ble/sightings", body)
    return json.dumps({"ok": code == 200, "sent": len(body["seen"]) if code == 200 else 0, "status": code,
                       "off": code == 409, "pending": (out or {}).get("pending", 0) if code == 200 else 0})


# ---- 0xFFA0 discovery advert (daemon 8.35.0+ "ble_rpa"): a rotating resolvable token, never key bytes ----
# Frame (Omni-Daemon omni_ble_discovery_engine.build_rpa_frame): 0x02 + 4-byte nonce + 3 x 5-byte HMAC tags
# only paired peers can resolve. The daemon builds and resolves it; this side only checks the shape, so an
# older daemon (or any malformed answer) means: do not advertise 0xFFA0 at all.
RPA_SERVICE_UUID = "0000FFA0-0000-1000-8000-00805F9B34FB"
RPA_FRAME_VERSION = 0x02
RPA_FRAME_HEX = 40
RPA_REPORT_MAX = 64                    # daemon /api/ble/nearby limit


def parse_rpa_frame(data_hex) -> str:
    """The lowercase 40-hex frame when it is a version-2 0xFFA0 value, else ""."""
    h = str(data_hex or "").strip().lower()
    if len(h) != RPA_FRAME_HEX or any(c not in _HEX for c in h) or int(h[:2], 16) != RPA_FRAME_VERSION:
        return ""
    return h


def rpa_advert_from_daemon(code: int, body) -> dict:
    """What NodeRadio should put in the 0xFFA0 advert, from GET /api/ble/advert. {on, data_hex,
    check_in_ms, reason}. Off unless the daemon gave a valid version-2 frame (never a key prefix)."""
    off = {"on": False, "uuid": RPA_SERVICE_UUID, "data_hex": "", "check_in_ms": ENC_CHECK_MAX_MS}
    if code == 404:
        return dict(off, reason="daemon_too_old")
    if code != 200 or not isinstance(body, dict):
        return dict(off, reason=f"daemon_http_{code}")
    if body.get("enabled") is not True:
        return dict(off, reason=str(body.get("reason") or "off"))
    data = parse_rpa_frame(body.get("service_data_hex"))
    if not data:
        return dict(off, reason="bad_frame")
    try:
        left_ms = int(float(body.get("expires_in_s") or 0) * 1000) + 1000
    except (TypeError, ValueError):
        left_ms = ENC_CHECK_MAX_MS
    return {"on": True, "uuid": RPA_SERVICE_UUID, "data_hex": data, "reason": "",
            "check_in_ms": max(ENC_CHECK_MIN_MS, min(ENC_CHECK_MAX_MS, left_ms))}


def ble_advert_json(files_dir: str) -> str:
    """NodeRadio's tick: the 0xFFA0 advert data (a resolvable token), or off."""
    _home(files_dir)
    code, body = _local_call("/api/ble/advert")
    return json.dumps(rpa_advert_from_daemon(code, body))


def ble_nearby_json(files_dir: str, raw_json: str = "[]") -> str:
    """Hands the 0xFFA0 values NodeRadio heard to the daemon, which resolves them against paired keys.
    {ok, sent, resolved: [frames that are paired peers], status}. Only valid frames are sent."""
    _home(files_dir)
    try:
        raw = json.loads(raw_json or "[]")
    except ValueError:
        raw = []
    seen = []
    for v in raw if isinstance(raw, list) else []:
        f = parse_rpa_frame(v)
        if f and f not in seen:
            seen.append(f)
        if len(seen) >= RPA_REPORT_MAX:
            break
    if not seen:
        return json.dumps({"ok": True, "sent": 0, "resolved": [], "status": 0})
    code, out = _local_call("/api/ble/nearby", {"seen": seen})
    res = [f for f in ((out or {}).get("resolved") or []) if f in seen] if code == 200 else []
    return json.dumps({"ok": code == 200, "sent": len(seen) if code == 200 else 0, "resolved": res,
                       "status": code})


# ---- GATT introduction handshake (daemon 8.36.0+ "ble_intro_v3") ----
# NodeRadio only carries bytes between the Bluetooth link and the daemon's POST /api/ble/intro, which runs
# the handshake (nonces both ways, mutual pairing proof, then sealed introductions). Nothing identifying is
# served before both proofs verify; close=true means drop the link and send nothing. Never logged.
INTRO_MSG_MAX_HEX = 4096


def intro_answer(code: int, body) -> dict:
    """Normalises the daemon's answer for NodeRadio: {ok, sid, msg (hex), done, close, met, status}.
    Anything but a well-formed 200 closes the link (an older daemon answers 404: no introductions).
    0.6.9: a finished exchange (done=true) is never a refusal. Daemons 8.36.0-8.36.2 also set close=true on
    the last step; read as a refusal, that dropped M5 (the server phone's introduction) and logged
    client_refused (http_200) - the Dec 27 Verde + Samsung test. done wins over close; the message still goes."""
    if code == 200 and isinstance(body, dict) and body.get("done") is True and body.get("close") \
            and "reason" not in body:
        body = dict(body, close=False)
    if code != 200 or not isinstance(body, dict) or body.get("close"):
        return {"ok": False, "sid": "", "msg": "", "done": False, "close": True, "met": False, "status": code,
                "reason": str((body if isinstance(body, dict) else {}).get("reason") or
                              ("daemon_too_old" if code == 404 else f"http_{code}"))[:40]}
    msg = str(body.get("msg") or "").lower()
    if len(msg) > INTRO_MSG_MAX_HEX or len(msg) % 2 or any(c not in _HEX for c in msg):
        return {"ok": False, "sid": "", "msg": "", "done": False, "close": True, "met": False, "status": code,
                "reason": "bad_answer"}
    return {"ok": True, "sid": str(body.get("sid") or "")[:64], "msg": msg, "done": bool(body.get("done")),
            "close": False, "met": bool(body.get("met")), "status": code, "reason": ""}


def ble_intro_json(files_dir: str, step_json: str = "{}") -> str:
    """One handshake step for NodeRadio. step_json: {"role", "sid"?, "msg"? (hex), "token"? (resolved
    0xFFA0 frame, client start), "endpoints"? [{"host","port"}]}."""
    _home(files_dir)
    try:
        step = json.loads(step_json or "{}")
    except ValueError:
        step = {}
    if not isinstance(step, dict) or step.get("role") not in ("client", "server"):
        return json.dumps(intro_answer(400, {"close": True, "reason": "bad_step"}))
    body = {k: step[k] for k in ("role", "sid", "msg", "token", "endpoints") if k in step}
    if len(str(body.get("msg") or "")) > INTRO_MSG_MAX_HEX:
        return json.dumps(intro_answer(400, {"close": True, "reason": "too_long"}))
    code, out = _local_call("/api/ble/intro", body)
    return json.dumps(intro_answer(code, out))


# ---- Wi-Fi Aware publish token (daemon 8.36.0+ "aware_rpa") ----
# The publish's service-specific info is {"r": <rotating resolvable token>, "p": port}, never the node key.
AWARE_TOKEN_MAX = 16


def aware_info_from_daemon(code: int, body) -> dict:
    """{on, token, check_in_ms, reason}: publish only with a valid token (off with no pairing / old daemon)."""
    off = {"on": False, "token": "", "check_in_ms": ENC_CHECK_MAX_MS}
    if code == 404:
        return dict(off, reason="daemon_too_old")
    if code != 200 or not isinstance(body, dict):
        return dict(off, reason=f"daemon_http_{code}")
    if body.get("enabled") is not True:
        return dict(off, reason=str(body.get("reason") or "off"))
    tok = parse_rpa_frame(body.get("token_hex"))
    if not tok:
        return dict(off, reason="bad_frame")
    try:
        left_ms = int(float(body.get("expires_in_s") or 0) * 1000) + 1000
    except (TypeError, ValueError):
        left_ms = ENC_CHECK_MAX_MS
    return {"on": True, "token": tok, "reason": "", "check_in_ms": max(ENC_CHECK_MIN_MS, min(ENC_CHECK_MAX_MS, left_ms))}


def aware_token_json(files_dir: str) -> str:
    _home(files_dir)
    code, body = _local_call("/api/radio/aware-token")
    return json.dumps(aware_info_from_daemon(code, body))


AWARE_PSK_MIN, AWARE_PSK_MAX = 8, 63          # Android WifiAwareNetworkSpecifier.setPskPassphrase bounds


def aware_psk_from_daemon(code: int, body) -> dict:
    """{ok, passphrase, reason}: a usable per-pairing Aware passphrase, or none at all (no shared fallback)."""
    none = {"ok": False, "passphrase": ""}
    if code == 404 and not (isinstance(body, dict) and body.get("status")):
        return dict(none, reason="daemon_too_old")
    if code != 200 or not isinstance(body, dict):
        return dict(none, reason="unknown_peer" if code == 404 else f"daemon_http_{code}")
    p = body.get("passphrase")
    if not isinstance(p, str) or not (AWARE_PSK_MIN <= len(p) <= AWARE_PSK_MAX) \
            or not all(33 <= ord(c) <= 126 for c in p):
        return dict(none, reason="bad_passphrase")
    return {"ok": True, "passphrase": p, "reason": ""}


def aware_psk_json(files_dir: str, peer_token: str, own_token: str) -> str:
    """The Wi-Fi Aware data-path passphrase for one resolved peer (daemon 8.36.1+ "aware_psk"), bound to both
    tokens: `peer_token` from its publish/message, `own_token` our token as that peer saw it. Asked over
    loopback with the local token; never logged. {ok: false} means: build no data path."""
    _home(files_dir)
    peer, own = parse_rpa_frame(peer_token), parse_rpa_frame(own_token)
    if not peer or not own or peer == own:
        return json.dumps({"ok": False, "passphrase": "", "reason": "bad_tokens"})
    code, out = _local_call("/api/radio/aware-psk", {"peer": peer, "own": own})
    return json.dumps(aware_psk_from_daemon(code, out))


def aware_resolve_json(files_dir: str, raw_json: str = "[]") -> str:
    """{ok, resolved: [tokens that are paired peers]}. Who they are stays in the daemon."""
    _home(files_dir)
    try:
        raw = json.loads(raw_json or "[]")
    except ValueError:
        raw = []
    seen = []
    for v in raw if isinstance(raw, list) else []:
        f = parse_rpa_frame(v)
        if f and f not in seen:
            seen.append(f)
    seen = seen[:AWARE_TOKEN_MAX]
    if not seen:
        return json.dumps({"ok": True, "resolved": [], "status": 0})
    code, out = _local_call("/api/radio/aware-resolve", {"seen": seen})
    res = [f for f in ((out or {}).get("resolved") or []) if f in seen] if code == 200 else []
    return json.dumps({"ok": code == 200, "resolved": res, "status": code})
