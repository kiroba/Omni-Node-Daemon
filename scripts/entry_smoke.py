#!/usr/bin/env python3
"""CI smoke test, no phone needed: runs omni_node_entry the way the app does, on plain CPython.

- start(): the daemon comes up with HOME = files dir and OMNI_LOCAL_TOKEN=1; :9100 refuses callers
  without the token.
- The shared core through the same entry functions the Kotlin shell calls (ui_state_json, do_json,
  duties_json, words_json): status line, the Node version from VERSION, Relay calls policy (not charging
  -> stays off), an added peer handed in, a pairing code, the words cache for the notification.
Run after scripts/fetch_daemon.sh, from the repo root.
"""
import json
import os
import sys
import tempfile
import time
import urllib.error
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "app", "src", "main", "python"))
os.environ.setdefault("OMNI_NODE_AUTO_UPDATE", "0")

import omni_node_entry as e  # noqa: E402

files = tempfile.mkdtemp(prefix="files_")
assert e.start(files, "CI phone")
tok_path = os.path.join(files, ".omni", "local_token")
opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
url = f"http://127.0.0.1:{os.environ.get('OMNI_TELEMETRY_PORT') or 9100}/api/v1/telemetry/node-health"
env = json.dumps({"platform": "android", "default_network_on": True, "charging": False, "unmetered": True,
                  "battery_saver": False, "radios": {"missing": False, "status": None}})

st = {}
for _ in range(150):
    st = json.loads(e.ui_state_json(files, env, True))
    if st["status"]["line"] != st["words"]["STARTING"]:
        break
    time.sleep(0.2)
print("status:", st["status"]["line"], "|", st["version_line"], "| daemon ref", e.daemon_ref())
assert st["status"]["line"] == st["words"]["LOOKING"], (st["status"], e.error())
version = open(os.path.join(ROOT, "VERSION")).read().strip()
assert st["node_version"] == version, (st["node_version"], version)

try:
    opener.open(url, timeout=2)
    sys.exit("FAIL: node-health answered without the local token")
except urllib.error.HTTPError as err:
    assert err.code == 401, err.code
print("OK: token required on :9100")

r = json.loads(e.do_json(files, "add_peer", json.dumps({"text": "198.51.100.7"}), env))
assert r["ok"] and r["effects"] == ["settings_changed"], r
json.loads(e.do_json(files, "relay", json.dumps({"on": True}), env))
d = json.loads(e.duties_json(files, env, True))
assert d["network_on"] and d["node_id"] and d["relay_active"] is False, d      # not charging: no relaying
st = json.loads(e.ui_state_json(files, env, True))
assert st["peers"]["items"][0]["label"].endswith(st["words"]["PEER_SYNCING"]), st["peers"]
print("relay:", st["relay"]["line"])
r = json.loads(e.do_json(files, "pair_offer", "{}", env))
assert r["ok"], r
offer = json.loads(e.ui_state_json(files, env, False))["pairing"]["offer"]
assert offer and offer["payload"].startswith("omni://pair?p="), offer
# 0.6.9 / daemon 8.37.0 invitation v2: the QR the app draws carries no mesh key.
import base64  # noqa: E402
_p = offer["payload"][len("omni://pair?p="):]
_qr = json.loads(base64.urlsafe_b64decode(_p + "=" * (-len(_p) % 4)))
assert _qr.get("v") == 2 and "mk" not in _qr and set(_qr) == {"v", "pk", "s", "c", "a", "n"}, sorted(_qr)
print("pair QR: invitation v2, no mesh key")
# In-app update (Android): newest release WITH an .apk wins; a desktop-only newer release is skipped.
rels = [
    {"tag_name": "v9.9.9-prealpha", "draft": True, "assets": [{"name": "app-debug.apk", "browser_download_url": "x"}]},
    {"tag_name": "v0.9.0-prealpha", "assets": [{"name": "omni-node-linux.tar.gz", "browser_download_url": "x"}]},
    {"tag_name": "v0.8.1-prealpha", "html_url": "https://example/r", "assets": [
        {"name": "app-debug.apk", "size": 123, "browser_download_url": "https://example/a.apk"}]},
    {"tag_name": "v0.5.0-prealpha", "assets": [{"name": "app-debug.apk", "browser_download_url": "y"}]},
]
u = e.pick_apk_release(rels, version)
assert u["latest"] == "0.8.1" and u["newer"] and u["apk_url"] == "https://example/a.apk" and u["size"] == 123, u
assert not e.pick_apk_release(rels, "0.8.1")["newer"] and not e.pick_apk_release([], version)["newer"]
# ABI-aware picker: a release carrying both APKs gives each phone its own; a 32-bit phone skips releases
# that only carry the arm64/x86_64 APK, and never the reverse. Asset order doesn't matter.
both = [
    {"tag_name": "v0.7.0-prealpha", "html_url": "https://example/r7", "assets": [
        {"name": "omni-node-android-armeabi-v7a.apk", "size": 7, "browser_download_url": "https://example/v7a.apk"},
        {"name": "app-debug.apk", "size": 64, "browser_download_url": "https://example/arm64.apk"}]},
    {"tag_name": "v0.8.0-prealpha", "assets": [{"name": "app-debug.apk", "browser_download_url": "https://example/only64.apk"}]},
]
assert e.pick_apk_release(both, version, "arm64-v8a,x86_64")["apk_url"] == "https://example/only64.apk"
assert e.pick_apk_release(both, version, "")["apk_url"] == "https://example/only64.apk"     # unknown = 64-bit
w = e.pick_apk_release(both, version, "armeabi-v7a")
assert w["latest"] == "0.7.0" and w["apk_url"] == "https://example/v7a.apk" and w["size"] == 7 and w["abis"] == "armeabi-v7a", w
assert e.pick_apk_release(list(reversed(both[:1])), version, "arm64-v8a,x86_64")["apk_url"] == "https://example/arm64.apk"
none32 = e.pick_apk_release(rels, "0.0.1", "armeabi-v7a")                              # old releases: no 32-bit APK
assert not none32["newer"] and none32["apk_url"] == "", none32
assert e.apk_wants_32bit("armeabi-v7a") and not e.apk_wants_32bit("arm64-v8a,x86_64") and not e.apk_wants_32bit("")
rel_file = os.path.join(files, "releases.json")
with open(rel_file, "w") as f:
    json.dump(rels, f)
os.environ["OMNI_NODE_APK_UPDATE_URL"] = "file://" + rel_file
u = json.loads(e.apk_update_json(files, version, env))
assert u["ok"] and u["newer"] and "0.8.1" in u["line"], u
st = json.loads(e.ui_state_json(files, env, False))
assert st["update"]["newer"] and st["update"]["line"] == u["line"] and st["update"]["url"] == "https://example/r", st["update"]
u32 = json.loads(e.apk_update_json(files, version, env, "armeabi-v7a"))
assert u32["ok"] and not u32["newer"] and u32["abis"] == "armeabi-v7a", u32
os.environ["OMNI_NODE_APK_UPDATE_URL"] = "http://127.0.0.1:9/nothing"
u = json.loads(e.apk_update_json(files, version, env))
assert not u["ok"] and not u["newer"] and u["line"], u                  # plain message, no exception
del os.environ["OMNI_NODE_APK_UPDATE_URL"]
print("OK: in-app update picks the newest APK release;", u["line"])
# Bluetooth encounters (Node 0.6.6, daemon 8.35.0+): frame parsing always; the live round trip when the
# packaged daemon has the "ble_encounters" feature (a PR build packages Omni-Daemon main, which may be older).
enc = "0123456789abcdef" * 2
assert e.parse_enc_frame("01" + enc) == enc and e.parse_enc_frame("01" + enc.upper()) == enc
for bad in ("", "02" + enc, enc, "01" + enc[:-2], "01" + enc + "00", "01" + "zz" * 16, None, 5):
    assert e.parse_enc_frame(bad) == "", bad
body = e.enc_report_body(["01" + enc, "01" + enc, "junk", "02" + enc] + ["01%032x" % i for i in range(40)])
assert body["seen"][0] == enc and len(body["seen"]) == 32 and len(set(body["seen"])) == 32, body
assert e.advert_from_daemon(404, {})["reason"] == "daemon_too_old"
assert not e.advert_from_daemon(200, {"enabled": False})["on"]
assert not e.advert_from_daemon(200, {"enabled": True, "enc": enc, "service_data_hex": "02" + enc})["on"]
assert not e.advert_from_daemon(200, {"enabled": True, "enc": "f" * 32, "service_data_hex": "01" + enc})["on"]
a = e.advert_from_daemon(200, {"enabled": True, "enc": enc, "service_data_hex": "01" + enc, "expires_in_s": 900})
assert a["on"] and a["data_hex"] == "01" + enc and a["check_in_ms"] == 60_000 and a["uuid"][4:8] == "FFA3", a
assert e.advert_from_daemon(200, {"enabled": True, "enc": enc, "service_data_hex": "01" + enc,
                                  "expires_in_s": 0.5})["check_in_ms"] == 5_000
assert json.loads(e.ble_enc_report_json(files, "[]")) == {"ok": True, "sent": 0, "status": 0}
adv = json.loads(e.ble_enc_advert_json(files))
if adv["reason"] == "daemon_too_old":
    print("SKIP: packaged daemon has no Bluetooth encounters (needs 8.35.0+); frame logic checked")
else:
    assert adv == dict(adv, on=False, reason="encounters_off"), adv          # off by default: no advert
    r = json.loads(e.ble_enc_report_json(files, json.dumps(["01" + enc])))
    assert r["off"] and not r["ok"], r
    r = json.loads(e.do_json(files, "encounters", json.dumps({"on": True, "name": "CI phone"}), env))
    assert r["ok"], r
    adv = json.loads(e.ble_enc_advert_json(files))
    assert adv["on"] and len(adv["data_hex"]) == 34 and adv["data_hex"].startswith("01"), adv
    st = json.loads(e.ui_state_json(files, env, True))
    assert st["encounters"]["ble"] and st["encounters"]["hint"] == st["words"]["ENC_HINT_BLE"], st["encounters"]
    node_id = json.loads(e.duties_json(files, env, False))["node_id"]
    assert node_id[:32] not in adv["data_hex"], "the advert must never carry the node key"
    r = json.loads(e.ble_enc_report_json(files, json.dumps(["01" + "ab" * 16, adv["data_hex"], "junk"])))
    assert r["ok"] and r["sent"] == 2, r                                     # own id: the daemon ignores it
    r = json.loads(e.do_json(files, "encounters", json.dumps({"on": False}), env))
    assert r["ok"], r
    adv = json.loads(e.ble_enc_advert_json(files))
    assert not adv["on"] and adv["reason"] == "encounters_off", adv          # off again: radio stops
    print("OK: Bluetooth encounters advert follows the opt-in; sightings reach the daemon")
# 0xFFA0 discovery advert (daemon 8.35.0 "ble_rpa"): a resolvable token, never key bytes; off with no pairing.
fr = "02" + "ab" * 19
assert e.parse_rpa_frame(fr) == fr and e.parse_rpa_frame(fr.upper()) == fr
for bad in ("", "01" + "ab" * 19, "ab" * 16, fr[:-2], fr + "00", "02" + "zz" * 19, None, 7):
    assert e.parse_rpa_frame(bad) == "", bad
assert e.rpa_advert_from_daemon(404, {})["reason"] == "daemon_too_old"
assert not e.rpa_advert_from_daemon(200, {"enabled": True, "service_data_hex": "ab" * 16})["on"]   # legacy prefix
a = e.rpa_advert_from_daemon(200, {"enabled": True, "service_data_hex": fr, "expires_in_s": 900})
assert a["on"] and a["data_hex"] == fr and a["uuid"][4:8] == "FFA0", a
assert json.loads(e.ble_nearby_json(files, json.dumps(["ab" * 16, "junk"])))["sent"] == 0     # nothing valid sent
adv = json.loads(e.ble_advert_json(files))
if adv["reason"] == "daemon_too_old":
    print("SKIP: packaged daemon has no resolvable 0xFFA0 token (needs 8.35.0+ ble_rpa); frame logic checked")
else:
    node_id = json.loads(e.duties_json(files, env, False))["node_id"]
    assert not adv["on"] and adv["reason"] == "no_paired_peers", adv          # nobody could resolve it
    r = json.loads(e.ble_nearby_json(files, json.dumps([fr])))
    assert r["ok"] and r["sent"] == 1 and r["resolved"] == [], r              # a stranger never resolves
    assert node_id[:32] not in json.dumps(adv)
    print("OK: 0xFFA0 advert is off with no pairing; unknown tokens stay unresolved")
# GATT introduction handshake + Wi-Fi Aware token (daemon 8.36.0 "ble_intro_v3" / "aware_rpa"): nothing
# identifying before a mutual pairing proof; the Aware publish carries a resolvable token, never the key.
assert e.intro_answer(404, {})["close"] and e.intro_answer(404, {})["reason"] == "daemon_too_old"
assert e.intro_answer(200, {"close": True, "reason": "unpaired"})["close"]
assert e.intro_answer(200, {"sid": "s", "msg": "zz"})["close"]                        # malformed answer
ok = e.intro_answer(200, {"sid": "s", "msg": "ab" * 18, "done": False})
assert ok["ok"] and not ok["close"] and ok["msg"] == "ab" * 18, ok
# 0.6.9: a finished exchange is not a refusal, even from a daemon (8.36.0-8.36.2) that also set close=true;
# M5 still goes out and "met" is counted. A real refusal (reason given) still closes.
fin = e.intro_answer(200, {"sid": "s", "msg": "cd" * 40, "done": True, "close": True, "met": True})
assert fin["ok"] and fin["done"] and fin["met"] and not fin["close"] and fin["msg"] == "cd" * 40, fin
fin = e.intro_answer(200, {"sid": "s", "msg": "cd" * 40, "done": True, "close": False, "met": True})
assert fin["ok"] and fin["done"] and fin["met"] and not fin["close"], fin
assert e.intro_answer(200, {"close": True, "done": False, "msg": "", "sid": "", "reason": "bad server proof"})["close"]
assert e.intro_answer(200, {"close": True, "done": True, "reason": "x"})["close"]
assert json.loads(e.ble_intro_json(files, json.dumps({"role": "nobody"})))["close"]
assert e.aware_info_from_daemon(404, {})["reason"] == "daemon_too_old"
assert not e.aware_info_from_daemon(200, {"enabled": True, "token_hex": "ab" * 32})["on"]   # a key: refused
assert e.aware_info_from_daemon(200, {"enabled": True, "token_hex": fr, "expires_in_s": 900})["token"] == fr
aw = json.loads(e.aware_token_json(files))
if aw["reason"] == "daemon_too_old":
    print("SKIP: packaged daemon has no Aware token / intro handshake (needs 8.36.0+); answer logic checked")
else:
    node_id = json.loads(e.duties_json(files, env, False))["node_id"]
    assert not aw["on"] and aw["reason"] == "no_paired_peers", aw                # no pairing: no publish
    assert json.loads(e.aware_resolve_json(files, json.dumps([fr])))["resolved"] == []   # stranger
    import omni_ble_discovery_engine as ble_engine                                # the packaged daemon's
    V = ble_engine.INTRO_VERSION
    hello = "%02x%02x" % (V, ble_engine.M_HELLO) + os.urandom(16).hex()                                   # a stranger's M1
    r = json.loads(e.ble_intro_json(files, json.dumps({"role": "server", "msg": hello})))
    assert r["ok"] and len(r["msg"]) == 2 * (2 + 16) and node_id not in json.dumps(r), r   # a nonce only
    r2 = json.loads(e.ble_intro_json(files, json.dumps({"role": "server", "sid": r["sid"],
                                                         "msg": "%02x%02x" % (V, ble_engine.M_PROOF) + "00" * 32})))
    assert r2["close"] and r2["msg"] == "", r2                                    # no proof: closed, nothing
    old = json.loads(e.ble_intro_json(files, json.dumps({"role": "server", "msg": "%02x%02x" % ((V - 1) & 0xFF, ble_engine.M_HELLO) + "11" * 16})))
    assert old["close"], old                                                      # other version: fail closed
    print("OK: GATT introduction gives strangers nothing; Aware publish is off with no pairing")
# Wi-Fi Aware passphrase (daemon 8.36.1 "aware_psk"): per pairing + per session, no shared fallback.
assert e.aware_psk_from_daemon(404, {})["reason"] == "daemon_too_old"
assert not e.aware_psk_from_daemon(404, {"status": "ERROR"})["ok"]
assert not e.aware_psk_from_daemon(200, {"passphrase": "short"})["ok"]
assert not e.aware_psk_from_daemon(200, {"passphrase": "x" * 64})["ok"]
assert e.aware_psk_from_daemon(200, {"passphrase": "A" * 43})["passphrase"] == "A" * 43
assert json.loads(e.aware_psk_json(files, fr, fr))["reason"] == "bad_tokens"
_kt = open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "app", "src", "main", "kotlin",
                        "com", "omniverse", "node", "NodeRadio.kt"), encoding="utf-8").read()
assert "omniverse-mesh-dev" not in _kt and "AWARE_PSK =" not in _kt, "shared Aware passphrase is back"
fr2 = "02" + os.urandom(19).hex()
ps = json.loads(e.aware_psk_json(files, fr, fr2))
assert not ps["ok"] and ps["passphrase"] == "", ps                                  # stranger: nothing
if ps["reason"] == "daemon_too_old":
    print("SKIP: packaged daemon has no aware-psk (needs 8.36.1+); answer logic checked")
else:
    assert ps["reason"] == "unknown_peer", ps
    print("OK: Wi-Fi Aware passphrase only for paired tokens; no shared passphrase")
words = json.loads(e.words_json(files))
assert words["NOTIF_TURN_OFF"] and os.path.exists(os.path.join(files, ".omni", "node_words.json"))
print(f"OK: shared core through omni_node_entry on Python {sys.version.split()[0]} (Node {version})")
