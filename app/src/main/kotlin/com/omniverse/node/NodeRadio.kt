package com.omniverse.node

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.aware.AttachCallback
import android.net.wifi.aware.DiscoverySession
import android.net.wifi.aware.DiscoverySessionCallback
import android.net.wifi.aware.PeerHandle
import android.net.wifi.aware.PublishConfig
import android.net.wifi.aware.PublishDiscoverySession
import android.net.wifi.aware.SubscribeConfig
import android.net.wifi.aware.SubscribeDiscoverySession
import android.net.wifi.aware.WifiAwareManager
import android.net.wifi.aware.WifiAwareNetworkInfo
import android.net.wifi.aware.WifiAwareNetworkSpecifier
import android.net.wifi.aware.WifiAwareSession
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import com.chaquo.python.Python
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.NetworkInterface
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * The phone's radios, owned by Omni Node so every Omni app shares them (moved from the superapp's
 * OmniRadioDiscovery, same wire format so Node and older superapp builds still see each other).
 *
 * - BLE: advertises UUID 0xFFA0 with a rotating resolvable token (Node 0.6.6, daemon 8.35+ "ble_rpa"):
 *   0x02 + nonce + HMAC tags only paired peers can resolve, from omni_node_entry.ble_advert_json, never a
 *   byte of the node key. It is restarted whenever the token rotates (~15 min + jitter) so the Bluetooth
 *   random address rotates with it, and it is off when the daemon has no pairing (or is too old). Heard
 *   0xFFA0 values go to the daemon (omni_node_entry.ble_nearby_json -> POST /api/ble/nearby), which
 *   resolves them against paired keys and answers which ones are paired peers.
 *   The advertisement is connectable: a GATT service (0xFFA1 / 0xFFA2) runs the introduction
 *   handshake (Node 0.6.7, daemon 8.36+ "ble_intro_v3"). This side only carries bytes: every write a
 *   peer makes goes to the daemon (omni_node_entry.ble_intro_json -> POST /api/ble/intro) and the
 *   answer is what the peer reads next. Nonces go both ways, the connecting side proves the pairing,
 *   then the serving side, and only then do the (encrypted) introductions move - nothing identifying
 *   before that. A failed or unpaired peer is disconnected; attempts per device are limited (memory
 *   only, never logged). A peer whose 0xFFA0 token resolved is connected to once to run the same
 *   handshake as the client. BLE still gives no IP; the introduction's endpoints are where to dial
 *   when an IP path exists. Every stage counts its outcome into the status file (ble_intro).
 * - Wi-Fi Aware: publish + subscribe "omniverse", info {"r": rotating token, "p": port} (daemon 8.36+
 *   "aware_rpa", never the node key; no publish with no pairing). A peer's token is resolved by the
 *   daemon before any data path; on Android 10+ a PSK data path gives the peer's IPv6 address, which is
 *   handed to the daemon with the token (it resolves it to the pairing itself).
 * - BLE encounters (Node 0.6.6, daemon 8.35+): while the person has "Meet people nearby" on, a SECOND,
 *   non-connectable advertisement on UUID 0xFFA3 carries only the daemon's rotating encounter id
 *   (0x01 + 16 random bytes, rotating every 15 min; no key bytes, node id or name). The scanner also
 *   listens for 0xFFA3 and hands the raw values to the daemon (omni_node_entry.ble_enc_report_json ->
 *   POST /api/encounters/ble/sightings), which finishes the meeting over whatever transport reaches
 *   the peer. What to advertise, and whether to at all, comes from omni_node_entry.ble_enc_advert_json
 *   on every tick, so turning encounters off stops this advertisement within one tick. No Bluetooth
 *   address is ever kept, logged or handed on. On a phone that can run only one advertisement, 0xFFA3
 *   wins: "too many advertisers" stops 0xFFA0 until encounters are off again.
 * Every radio peer with an address is re-posted to loopback POST /api/sync/peers every 60 s (the daemon
 * forgets radio peers after 120 s), with the local token. The fresh BLE sightings go to the daemon too
 * (POST /api/ble/nearby, daemon 8.32+): the daemon's BLE registry is what node-health "ble" reads, and
 * a sighting stays a hint there as well - it never makes a peer. Added peers (the Add peer list) are the
 * shared core's job now (omni_node_core duties()), the same code as on desktop.
 * Status goes to files/radio_status.json for the screen (it runs in another process).
 */
@SuppressLint("MissingPermission")
class NodeRadio(private val context: Context) {

    companion object {
        private val SERVICE_UUID = ParcelUuid(UUID.fromString("0000FFA0-0000-1000-8000-00805F9B34FB"))
        private val ENC_SERVICE_UUID = ParcelUuid(UUID.fromString("0000FFA3-0000-1000-8000-00805F9B34FB"))
        private const val ENC_FRESH_MS = 90_000L
        private val INTRO_SERVICE_UUID = UUID.fromString("0000FFA1-0000-1000-8000-00805F9B34FB")
        private val INTRO_CHAR_UUID = UUID.fromString("0000FFA2-0000-1000-8000-00805F9B34FB")
        private const val AWARE_SERVICE = "omniverse"
        private const val REFRESH_MS = 60_000L
        private const val RPA_FRAME_BYTES = 20                    // daemon RPA_FRAME_BYTES: 0x02 + nonce + 3 tags
        private const val RPA_FRAME_VERSION: Byte = 0x02
        private const val BLE_FRESH_MS = 90_000L
        private const val INTRO_RETRY_MS = 300_000L
        private const val GATT_TIMEOUT_MS = 12_000L
        private const val SERVE_MAX_PER_DEVICE = 3                // handshakes a device may start per window
        private const val SERVE_WINDOW_MS = 300_000L
        private const val SERVE_MAX_BYTES = 2048

        fun statusFile(c: Context) = File(c.filesDir, "radio_status.json")

        /** Runtime permissions the radios need on this Android version. */
        fun permissions(): Array<String> {
            val p = ArrayList<String>()
            if (Build.VERSION.SDK_INT >= 31) {
                p += listOf("android.permission.BLUETOOTH_SCAN", "android.permission.BLUETOOTH_ADVERTISE",
                    "android.permission.BLUETOOTH_CONNECT")
            }
            if (Build.VERSION.SDK_INT >= 33) p += "android.permission.NEARBY_WIFI_DEVICES"
            else p += "android.permission.ACCESS_FINE_LOCATION"
            if (Build.VERSION.SDK_INT < 31) p += "android.permission.ACCESS_FINE_LOCATION"
            return p.distinct().toTypedArray()
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private var running = false
    private var nodeKey = ""                                      // never put on air (BLE or Wi-Fi Aware)
    private var port = 5005
    private val errors = ArrayList<String>()

    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null
    private var bleAdvertising = false
    private var bleScanning = false
    private val bleSeen = ConcurrentHashMap<String, Long>()       // heard 0xFFA0 token -> last seen ms
    private val bleDevices = ConcurrentHashMap<String, BluetoothDevice>()   // token -> device (memory only)
    @Volatile private var rpaData = ""                            // 0xFFA0 token hex being advertised ("" = none)
    @Volatile private var rpaYield = false                        // stopped so 0xFFA3 fits on a one-advert phone

    private var gattServer: BluetoothGattServer? = null
    // Server side of the handshake, per connected device (memory only, never logged or handed on):
    // the daemon's session id, the reply the device may read next, and a prepared-write buffer.
    private class Serving(var sid: String = "", var reply: ByteArray = ByteArray(0),
                          val buf: java.io.ByteArrayOutputStream = java.io.ByteArrayOutputStream())
    private val serving = ConcurrentHashMap<BluetoothDevice, Serving>()
    private val serveTries = ConcurrentHashMap<BluetoothDevice, MutableList<Long>>()
    @Volatile private var clientSid = ""                          // our handshake as the connecting side
    @Volatile private var clientToken = ""
    private val introTried = ConcurrentHashMap<String, Long>()    // token -> last GATT attempt ms
    @Volatile private var activeGatt: BluetoothGatt? = null       // one client exchange at a time
    @Volatile private var metPosted = 0                           // introductions the daemon accepted

    // Introduction-path observability (radio_status.json "ble_intro"): every stage of the GATT
    // exchange counts its outcomes and remembers the most recent one, so a failed introduction
    // is visible on the node screen instead of vanishing - the hand-in used to swallow every
    // failure, which is how the first field test (Nov 12) failed without leaving a trace.
    @Volatile private var introAttempts = 0
    @Volatile private var introConnected = 0
    @Volatile private var introReadOk = 0
    @Volatile private var introServed = 0
    @Volatile private var introServedEmpty = 0
    @Volatile private var introRefused = 0
    @Volatile private var introLast: JSONObject? = null

    /** Stamps the most recent introduction outcome (stage + short detail) for the status file. */
    private fun introNote(stage: String, detail: String) {
        introLast = JSONObject()
            .put("stage", stage)
            .put("detail", detail.take(120))
            .put("at_ms", System.currentTimeMillis())
    }

    /** introNote for conditions that repeat every tick (blob fetch, closed gates): record on change only. */
    private fun introNoteOnce(stage: String, detail: String) {
        val last = introLast
        if (last != null && last.optString("stage") == stage && last.optString("detail") == detail) return
        introNote(stage, detail)
    }

    // BLE encounters (0xFFA3): what we advertise comes from the daemon via omni_node_entry; what we
    // heard is the raw service-data hex (a random rotating id), never the sender's address.
    @Volatile private var encData = ""                            // service-data hex being advertised ("" = none)
    @Volatile private var encAdvertising = false
    @Volatile private var encOn = false                            // the daemon says encounters are on
    @Volatile private var encState = "off"                         // off / on / why not (status file only)
    @Volatile private var encReported = 0                          // ids the daemon accepted
    private val encSeen = ConcurrentHashMap<String, Long>()       // frame hex -> last heard ms

    private var awareSession: WifiAwareSession? = null
    private var publishSession: PublishDiscoverySession? = null
    private var subscribeSession: SubscribeDiscoverySession? = null
    private var awareState = "idle"
    private val networkCallbacks = ArrayList<ConnectivityManager.NetworkCallback>()
    private val requestedPeers = HashSet<PeerHandle>()
    private val peerInfo = HashMap<PeerHandle, AwarePeer>()
    private var messageId = 1

    /** host -> (port, transport, key) of every peer with an address we keep telling the daemon about. */
    private val addressed = ConcurrentHashMap<String, Triple<Int, String, String>>()
    private val handedIn = ConcurrentHashMap<String, String>()     // "host:port" -> "ok" / error

    fun start(key: String, p: Int = 5005) {
        if (running) return
        nodeKey = key.lowercase()
        port = p
        running = true
        safe("ble") { startBle() }
        safe("wifi_aware") { startAware() }
        main.post(refresh)
    }

    fun stop() {
        running = false
        main.removeCallbacks(refresh)
        safe("ble stop") { stopBle() }
        safe("wifi_aware stop") { stopAware() }
        writeStatus()
        io.shutdown()
    }

    private val refresh = object : Runnable {
        override fun run() {
            if (!running) return
            io.execute {
                for ((host, v) in addressed) post(host, v.first, v.second, v.third)
                postBleNearby()
                refreshRpaAdvert()
                refreshAwarePublish()
                refreshEncounterAdvert()
                reportEncounters()
                writeStatus()
            }
            main.postDelayed(this, REFRESH_MS)
        }
    }

    private fun post(host: String, p: Int, transport: String, key: String) {
        val token = NodePrefs.localToken(context) ?: return
        val id = "$host:$p"
        handedIn[id] = try {
            val c = URL("http://127.0.0.1:5000/api/sync/peers").openConnection() as HttpURLConnection
            c.connectTimeout = 2000
            c.readTimeout = 4000
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("X-Omni-Local-Token", token)
            val body = JSONObject().put("host", host).put("port", p).put("transport", transport)
            // Wi-Fi Aware peers come with their resolvable token, never a key: the daemon resolves it.
            if (key.isNotEmpty()) body.put(if (transport == "wifi_aware") "rpa" else "node_hash", key)
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = c.responseCode
            if (code == 200) "ok" else "daemon answered $code: " +
                (c.errorStream?.bufferedReader()?.readText()?.take(120) ?: "")
        } catch (e: Exception) {
            "not handed in (${e.javaClass.simpleName})"
        }
    }

    /** Hands the fresh 0xFFA0 tokens to the daemon (omni_node_entry.ble_nearby_json -> POST /api/ble/nearby),
     *  which resolves them against paired keys; the ones it answers as paired peers get a GATT introduction.
     *  Strangers' tokens are never resolved, kept or handed on. */
    private fun postBleNearby() {
        val now = System.currentTimeMillis()
        bleSeen.entries.removeIf { now - it.value >= BLE_FRESH_MS }
        bleDevices.keys.retainAll(bleSeen.keys)
        val fresh = bleSeen.keys.sorted()
        if (fresh.isEmpty()) return
        try {
            val r = JSONObject(entry().callAttr("ble_nearby_json", context.filesDir.absolutePath,
                JSONArray(fresh.take(64)).toString()).toString())
            val res = r.optJSONArray("resolved") ?: return
            for (i in 0 until res.length()) {
                val tok = res.optString(i)
                val dev = bleDevices[tok] ?: continue
                main.post { maybeIntro(dev, tok) }
            }
        } catch (_: Throwable) {
        }
    }

    private fun addAddressed(host: String, p: Int, transport: String, key: String) {
        val isNew = addressed.put(host, Triple(p, transport, key)) == null
        if (isNew) io.execute { post(host, p, transport, key); writeStatus() }
    }

    // ---- status for the screen ----

    @Synchronized
    private fun writeStatus() {
        try {
            val now = System.currentTimeMillis()
            val nearby = bleSeen.filterValues { now - it < BLE_FRESH_MS }.size
            val o = JSONObject()
                .put("running", running)
                .put("ble", when {
                    bleAdvertising && bleScanning -> "on"
                    bleScanning -> "scanning only"
                    else -> errors.lastOrNull { it.startsWith("ble") }?.removePrefix("ble: ") ?: "off"
                })
                .put("ble_nearby", nearby)
                .put("ble_met", metPosted)
                .put("ble_enc", JSONObject()
                    .put("state", encState)
                    .put("advertising", encAdvertising)
                    .put("heard", encSeen.filterValues { now - it < ENC_FRESH_MS }.size)
                    .put("reported", encReported))
                .put("ble_intro", JSONObject()
                    .put("attempts", introAttempts)
                    .put("connected", introConnected)
                    .put("read_ok", introReadOk)
                    .put("posted", metPosted)
                    .put("served", introServed)
                    .put("served_empty", introServedEmpty)
                    .put("refused", introRefused)
                    .put("last", introLast ?: JSONObject.NULL))
                .put("wifi_aware", awareState)
                .put("missing_permissions", JSONArray(missing().toList()))
                .put("peers", JSONArray().apply {
                    handedIn.forEach { (k, v) -> put(JSONObject().put("peer", k).put("state", v)) }
                })
                .put("errors", JSONArray(synchronized(errors) { errors.takeLast(5) }))
            val f = statusFile(context)
            val tmp = File(f.path + ".tmp")
            tmp.writeText(o.toString())
            tmp.renameTo(f)
        } catch (_: Exception) {
        }
    }

    private fun missing(): List<String> = permissions().filter {
        context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
    }

    private fun safe(what: String, block: () -> Unit) {
        try { block() } catch (t: Throwable) { err("$what: ${t.message}") }
    }

    private fun err(msg: String) {
        synchronized(errors) {
            errors.add(msg)
            while (errors.size > 20) errors.removeAt(0)
        }
    }

    // ---- BLE ----

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) { bleAdvertising = true; writeStatus() }
        override fun onStartFailure(errorCode: Int) { bleAdvertising = false; err("ble: advertise failed ($errorCode)") }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult?) = seen(result)
        override fun onBatchScanResults(results: MutableList<ScanResult>?) { results?.forEach { seen(it) } }
        override fun onScanFailed(errorCode: Int) { bleScanning = false; err("ble: scan failed ($errorCode)") }
    }

    private fun seen(r: ScanResult?) {
        val enc = r?.scanRecord?.getServiceData(ENC_SERVICE_UUID)
        if (enc != null) { heardEncounter(enc); return }
        val data = r?.scanRecord?.getServiceData(SERVICE_UUID) ?: return
        if (data.size != RPA_FRAME_BYTES || data[0] != RPA_FRAME_VERSION) return      // legacy key-prefix frames: ignored
        val hex = data.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        if (hex == rpaData) return
        val isNew = bleSeen.put(hex, System.currentTimeMillis()) == null
        r.device?.let { bleDevices[hex] = it }
        if (isNew) io.execute { postBleNearby() }
    }

    private fun startBle() {
        val need = if (Build.VERSION.SDK_INT >= 31)
            listOf("android.permission.BLUETOOTH_SCAN", "android.permission.BLUETOOTH_ADVERTISE")
        else listOf("android.permission.ACCESS_FINE_LOCATION")
        if (need.any { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
            err("ble: needs Nearby devices permission"); return
        }
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null || !adapter.isEnabled) { err("ble: Bluetooth is off"); return }
        advertiser = adapter.bluetoothLeAdvertiser
        if (advertiser == null) err("ble: advertising not supported on this phone")
        io.execute { refreshRpaAdvert() }       // 0xFFA0 carries only the daemon's rotating token
        scanner = adapter.bluetoothLeScanner
        scanner?.let {
            it.startScan(listOf(ScanFilter.Builder().setServiceUuid(SERVICE_UUID).build(),
                ScanFilter.Builder().setServiceUuid(ENC_SERVICE_UUID).build()),
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build(), scanCallback)
            bleScanning = true
        }
        safe("ble gatt") { startGattServer() }
    }

    private fun stopBle() {
        try { advertiser?.stopAdvertising(advertiseCallback) } catch (_: Throwable) {}
        try { advertiser?.stopAdvertising(encAdvertiseCallback) } catch (_: Throwable) {}
        rpaData = ""; rpaYield = false; bleSeen.clear(); bleDevices.clear()
        encAdvertising = false; encData = ""; encOn = false; encSeen.clear()
        try { scanner?.stopScan(scanCallback) } catch (_: Throwable) {}
        closeActiveGatt()
        try { gattServer?.close() } catch (_: Throwable) {}
        gattServer = null
        advertiser = null; scanner = null; bleAdvertising = false; bleScanning = false
    }

    // ---- BLE introductions (GATT): serve our signed blob, read the peer's ----

    private fun hasConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            context.checkSelfPermission("android.permission.BLUETOOTH_CONNECT") == PackageManager.PERMISSION_GRANTED

    /** One handshake step through the daemon (omni_node_entry.ble_intro_json). Never throws. */
    private fun introStep(step: JSONObject): JSONObject = try {
        JSONObject(entry().callAttr("ble_intro_json", context.filesDir.absolutePath, step.toString()).toString())
    } catch (t: Throwable) {
        JSONObject().put("close", true).put("reason", t.javaClass.simpleName)
    }

    private fun hexOf(b: ByteArray) = b.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    private fun bytesOf(h: String) = ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun endpointsJson(): JSONArray {
        val out = JSONArray()
        val src = localEndpoints()
        for (i in 0 until src.length()) {
            val e = src.optJSONObject(i) ?: continue
            out.put(JSONObject().put("host", e.optString("h")).put("port", e.optInt("p", port)))
        }
        return out
    }

    /** A device may start a few handshakes per window; past that it is disconnected (memory only). */
    private fun serveAllowed(device: BluetoothDevice): Boolean {
        val now = System.currentTimeMillis()
        val list = serveTries.getOrPut(device) { ArrayList() }
        synchronized(list) {
            list.removeAll { now - it > SERVE_WINDOW_MS }
            if (list.size >= SERVE_MAX_PER_DEVICE) return false
            list.add(now)
        }
        if (serveTries.size > 256) serveTries.keys.take(serveTries.size - 256).forEach { serveTries.remove(it) }
        return true
    }

    private fun dropServing(device: BluetoothDevice, refused: Boolean) {
        serving.remove(device)
        if (refused) {
            introRefused++
            introNote("refused", "a peer did not prove a pairing")
            try { gattServer?.cancelConnection(device) } catch (_: Throwable) {}
        }
    }

    /** A complete message written by a connected device: hand it to the daemon, keep its answer for
     *  the device's next read. Returns false when the device must get nothing and be dropped. */
    private fun serveMessage(device: BluetoothDevice, msg: ByteArray): Boolean {
        var st = serving[device]
        if (st == null || st.sid.isEmpty()) {
            if (!serveAllowed(device)) return false
            st = Serving(); serving[device] = st
        }
        val step = JSONObject().put("role", "server").put("msg", hexOf(msg))
        if (st.sid.isNotEmpty()) step.put("sid", st.sid)
        else step.put("endpoints", endpointsJson())
        val r = introStep(step)
        if (r.optBoolean("close")) return false
        st.sid = r.optString("sid")
        st.reply = bytesOf(r.optString("msg"))
        if (r.optBoolean("done")) {
            serving.remove(device)
            if (r.optBoolean("met")) { metPosted++; introNote("posted", "peer introduced itself (server side)"); writeStatus() }
        }
        return true
    }

    private val gattServerCallback = object : BluetoothGattServerCallback() {
        override fun onCharacteristicWriteRequest(device: BluetoothDevice, requestId: Int,
                                                  characteristic: BluetoothGattCharacteristic, preparedWrite: Boolean,
                                                  responseNeeded: Boolean, offset: Int, value: ByteArray?) {
            val v = value ?: ByteArray(0)
            var ok = characteristic.uuid == INTRO_CHAR_UUID
            if (ok && preparedWrite) {
                val st = serving.getOrPut(device) { Serving() }
                ok = offset == st.buf.size() && st.buf.size() + v.size <= SERVE_MAX_BYTES
                if (ok) st.buf.write(v)
            } else if (ok) {
                ok = offset == 0 && v.size <= SERVE_MAX_BYTES && serveMessage(device, v)
            }
            if (responseNeeded) {
                try {
                    gattServer?.sendResponse(device, requestId,
                        if (ok) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE, offset, if (ok) v else null)
                } catch (_: Throwable) {}
            }
            if (!ok) dropServing(device, true)
        }

        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) {
            val st = serving[device]
            val msg = st?.buf?.toByteArray() ?: ByteArray(0)
            st?.buf?.reset()
            val ok = !execute || (msg.isNotEmpty() && serveMessage(device, msg))
            try { gattServer?.sendResponse(device, requestId,
                if (ok) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE, 0, null) } catch (_: Throwable) {}
            if (!ok) dropServing(device, true)
        }

        override fun onCharacteristicReadRequest(device: BluetoothDevice, requestId: Int, offset: Int,
                                                 characteristic: BluetoothGattCharacteristic) {
            // Only the answer to this device's own last write; nothing before it has written a hello.
            val reply = serving[device]?.reply
            if (reply == null || reply.isEmpty() || characteristic.uuid != INTRO_CHAR_UUID) {
                introServedEmpty++
                try { gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null) } catch (_: Throwable) {}
                return
            }
            if (offset == 0) introServed++
            val slice = if (offset >= reply.size) ByteArray(0) else reply.copyOfRange(offset, reply.size)
            try { gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice) } catch (_: Throwable) {}
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_DISCONNECTED) serving.remove(device)
        }
    }

    private fun startGattServer() {
        if (!hasConnectPermission()) { err("ble: introductions need the Nearby devices (connect) permission"); return }
        val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        if (mgr == null) { introNoteOnce("gatt_server_unavailable", "no BluetoothManager"); return }
        val server = mgr.openGattServer(context, gattServerCallback)
        if (server == null) { introNoteOnce("gatt_server_unavailable", "openGattServer returned null"); return }
        val ch = BluetoothGattCharacteristic(INTRO_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE)
        val svc = BluetoothGattService(INTRO_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        svc.addCharacteristic(ch)
        server.addService(svc)
        gattServer = server
    }

    /** This phone's current private IPv4 addresses with the P2P port: where a node that just
     *  met us over BLE can dial us once an IP path exists (same LAN, hotspot, venue network). */
    private fun localEndpoints(): JSONArray {
        val out = JSONArray()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return out
            for (iface in ifaces.toList()) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses.toList()) {
                    val h = addr.hostAddress ?: continue
                    if (addr.isLoopbackAddress || !addr.isSiteLocalAddress || h.contains(":")) continue
                    out.put(JSONObject().put("h", h).put("p", port))
                    if (out.length() >= 3) return out
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    /** One handshake per newly seen paired peer (retried at most every INTRO_RETRY_MS): connect, then
     *  write/read through the daemon until both proofs and introductions are done. Serialized - one
     *  exchange at a time, with a watchdog so a stuck connection never blocks the next peer for long. */
    private fun maybeIntro(device: BluetoothDevice?, token: String) {
        if (device == null || !running || activeGatt != null) return
        if (!hasConnectPermission()) {
            introNoteOnce("no_connect_permission", "BLUETOOTH_CONNECT not granted; introductions cannot start")
            return
        }
        val now = System.currentTimeMillis()
        val last = introTried[token]
        if (last != null && now - last < INTRO_RETRY_MS) return
        introTried[token] = now
        introAttempts++
        clientSid = ""
        clientToken = token
        try {
            val gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            if (gatt == null) { introNote("connect_failed", "connectGatt returned null"); return }
            activeGatt = gatt
            main.postDelayed({ if (activeGatt === gatt) closeActiveGatt() }, GATT_TIMEOUT_MS)
        } catch (t: Throwable) {
            introNote("connect_failed", "connectGatt threw ${t.javaClass.simpleName}")
            err("ble gatt: ${t.message}")
        }
    }

    private fun closeActiveGatt() {
        val g = activeGatt ?: return
        activeGatt = null
        clientSid = ""; clientToken = ""
        try { g.disconnect() } catch (_: Throwable) {}
        try { g.close() } catch (_: Throwable) {}
    }

    @Suppress("DEPRECATION")
    private fun clientWrite(gatt: BluetoothGatt, msgHex: String) {
        val ch = gatt.getService(INTRO_SERVICE_UUID)?.getCharacteristic(INTRO_CHAR_UUID)
        if (ch == null) { gatt.disconnect(); return }
        ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT     // long writes become prepared writes
        ch.value = bytesOf(msgHex)
        if (!gatt.writeCharacteristic(ch)) { introNote("write_failed", "write could not start"); gatt.disconnect() }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (gatt !== activeGatt) { try { gatt.close() } catch (_: Throwable) {}; return }
            if (status != BluetoothGatt.GATT_SUCCESS) {
                introNote("connect_failed", "gatt status $status")
                err("ble intro: connect failed (gatt status $status)")
            }
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    introConnected++
                    if (!gatt.requestMtu(256)) gatt.discoverServices()
                }
                BluetoothProfile.STATE_DISCONNECTED -> closeActiveGatt()
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (gatt === activeGatt) gatt.discoverServices()
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (gatt !== activeGatt) return
            val ch = gatt.getService(INTRO_SERVICE_UUID)?.getCharacteristic(INTRO_CHAR_UUID)
            if (ch == null) {
                introNote("service_missing", "discovery status $status")
                err("ble intro: peer has no introduction service (discovery status $status)")
                gatt.disconnect()
                return
            }
            val tok = clientToken
            io.execute {
                val r = introStep(JSONObject().put("role", "client").put("token", tok).put("endpoints", endpointsJson()))
                main.post {
                    if (gatt !== activeGatt) return@post
                    if (r.optBoolean("close")) { introNote("client_refused", r.optString("reason")); gatt.disconnect() }
                    else { clientSid = r.optString("sid"); clientWrite(gatt, r.optString("msg")) }
                }
            }
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (gatt !== activeGatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                introNote("write_failed", "gatt status $status"); gatt.disconnect(); return
            }
            if (clientSid.isEmpty()) { gatt.disconnect(); return }        // the last message (M5) went out
            if (!gatt.readCharacteristic(characteristic)) { introNote("read_failed", "read could not start"); gatt.disconnect() }
        }

        @Deprecated("Legacy callback - the value arrives via the characteristic pre-API 33")
        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (gatt !== activeGatt) return
            @Suppress("DEPRECATION") val v = characteristic.value
            if (status != BluetoothGatt.GATT_SUCCESS || v == null || v.isEmpty()) {
                introNote("read_failed", "gatt status $status"); gatt.disconnect(); return
            }
            introReadOk++
            val sid = clientSid
            io.execute {
                val r = introStep(JSONObject().put("role", "client").put("sid", sid).put("msg", hexOf(v)))
                main.post {
                    if (gatt !== activeGatt) return@post
                    if (r.optBoolean("close")) {
                        introNote("client_refused", r.optString("reason")); gatt.disconnect(); return@post
                    }
                    if (r.optBoolean("done")) {
                        clientSid = ""
                        if (r.optBoolean("met")) { metPosted++; introNote("posted", "daemon accepted the introduction") }
                        writeStatus()
                    }
                    clientWrite(gatt, r.optString("msg"))
                }
            }
        }
    }

    // ---- BLE discovery (0xFFA0): advertise the daemon's rotating resolvable token, never key bytes ----

    /** Asks omni_node_entry for this period's 0xFFA0 token (off with no pairing, an older daemon, or while
     *  yielding to 0xFFA3) and restarts the advertisement whenever it changes, so the Bluetooth random
     *  address rotates in step with the token. Runs on the io thread; radio calls go to the main thread. */
    private fun refreshRpaAdvert() {
        if (!running || advertiser == null) return
        val a = try { JSONObject(entry().callAttr("ble_advert_json", context.filesDir.absolutePath).toString()) }
            catch (_: Throwable) { return }
        val want = if (a.optBoolean("on") && !rpaYield) a.optString("data_hex") else ""
        if (want != rpaData) main.post { applyRpaAdvert(want) }
        val next = a.optLong("check_in_ms", REFRESH_MS)
        if (want.isNotEmpty() && next < REFRESH_MS) main.postDelayed({ if (running) io.execute { refreshRpaAdvert() } }, next)
    }

    private fun applyRpaAdvert(hex: String) {
        val adv = advertiser
        try { adv?.stopAdvertising(advertiseCallback) } catch (_: Throwable) {}
        bleAdvertising = false
        rpaData = hex
        if (hex.isEmpty() || adv == null) { if (adv == null) rpaData = ""; writeStatus(); return }
        if (Build.VERSION.SDK_INT >= 31 &&
            context.checkSelfPermission("android.permission.BLUETOOTH_ADVERTISE") != PackageManager.PERMISSION_GRANTED) {
            rpaData = ""; return
        }
        val bytes = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        safe("ble adv") {
            adv.startAdvertising(
                AdvertiseSettings.Builder()
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
                    .setConnectable(true).build(),
                AdvertiseData.Builder().setIncludeDeviceName(false).setIncludeTxPowerLevel(false)
                    .addServiceUuid(SERVICE_UUID).addServiceData(SERVICE_UUID, bytes).build(),
                advertiseCallback
            )
        }
    }

    // ---- BLE encounters (0xFFA3): advertise the rotating id while encounters are on, report what we hear ----

    private fun entry() = Python.getInstance().getModule("omni_node_entry")

    private val encAdvertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) { encAdvertising = true; encState = "on"; writeStatus() }
        override fun onStartFailure(errorCode: Int) {
            val wanted = encData
            encAdvertising = false; encData = ""
            encState = "advertise failed ($errorCode)"     // e.g. 2 = this phone can't run a second advertisement
            if (errorCode == AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS && !rpaYield && rpaData.isNotEmpty() && wanted.isNotEmpty()) {
                rpaYield = true                                 // one-advert phone: encounters (0xFFA3) win
                main.post { applyRpaAdvert(""); applyEncounterAdvert(wanted) }
            }
        }
    }

    private fun heardEncounter(raw: ByteArray) {
        if (!encOn) return                                      // encounters off here: don't collect ids
        val hex = raw.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        if (hex == encData) return
        val isNew = encSeen.put(hex, System.currentTimeMillis()) == null
        if (isNew) io.execute { reportEncounters() }
    }

    /** Asks omni_node_entry what to advertise (the daemon's id, or nothing while encounters are off) and
     *  restarts the 0xFFA3 advertisement whenever it changes, so the Bluetooth random address rotates
     *  with the id. Runs on the io thread; the radio calls go to the main thread. */
    private fun refreshEncounterAdvert() {
        if (!running) return
        val a = try { JSONObject(entry().callAttr("ble_enc_advert_json", context.filesDir.absolutePath).toString()) }
            catch (t: Throwable) { encState = "check failed (${t.javaClass.simpleName})"; return }
        val want = if (a.optBoolean("on")) a.optString("data_hex") else ""
        encOn = want.isNotEmpty()
        if (!encOn) {
            encState = a.optString("reason").ifEmpty { "off" }; encSeen.clear()
            if (rpaYield) { rpaYield = false; refreshRpaAdvert() }  // encounters off: 0xFFA0 may come back
        }
        if (want != encData) main.post { applyEncounterAdvert(want) }
        val next = a.optLong("check_in_ms", REFRESH_MS)
        if (want.isNotEmpty() && next < REFRESH_MS) main.postDelayed({ if (running) io.execute { refreshEncounterAdvert() } }, next)
    }

    private fun applyEncounterAdvert(hex: String) {
        val adv = advertiser
        try { adv?.stopAdvertising(encAdvertiseCallback) } catch (_: Throwable) {}
        encAdvertising = false
        encData = hex
        if (hex.isEmpty()) { encSeen.clear(); writeStatus(); return }
        if (adv == null) { encState = "no advertiser"; encData = ""; return }
        if (Build.VERSION.SDK_INT >= 31 &&
            context.checkSelfPermission("android.permission.BLUETOOTH_ADVERTISE") != PackageManager.PERMISSION_GRANTED) {
            encState = "needs Nearby devices permission"; encData = ""; return
        }
        val bytes = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        safe("ble enc") {
            adv.startAdvertising(
                AdvertiseSettings.Builder()
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
                    .setConnectable(false).build(),
                AdvertiseData.Builder().setIncludeDeviceName(false).setIncludeTxPowerLevel(false)
                    .addServiceUuid(ENC_SERVICE_UUID).addServiceData(ENC_SERVICE_UUID, bytes).build(),
                encAdvertiseCallback
            )
        }
    }

    /** Hands the fresh 0xFFA3 values to the daemon through omni_node_entry (it parses, de-duplicates and
     *  posts them; the daemon refuses them while encounters are off). */
    private fun reportEncounters() {
        val now = System.currentTimeMillis()
        encSeen.entries.removeIf { now - it.value >= ENC_FRESH_MS }
        val fresh = encSeen.keys.toList()
        if (fresh.isEmpty()) return
        try {
            val r = JSONObject(entry().callAttr("ble_enc_report_json", context.filesDir.absolutePath,
                JSONArray(fresh).toString()).toString())
            encReported += r.optInt("sent")
            if (r.optBoolean("off")) encSeen.clear()
        } catch (_: Throwable) {
        }
    }

    // ---- Wi-Fi Aware ----

    @Volatile private var awareToken = ""                         // our current Aware token ("" = don't publish)

    /** A resolved Aware peer: its token, port, the token of ours it saw ("e"), and the per-pairing passphrase. */
    private class AwarePeer(val token: String, val port: Int?, val echo: String, var psk: String = "")

    /** {"r": token, "p": port[, "e": the peer's token we saw]}: rotating tokens only paired peers resolve,
     *  never the node key. "e" lets both sides bind the data-path passphrase to the same two tokens. */
    private fun localInfo(echo: String = ""): ByteArray {
        val o = JSONObject().put("r", awareToken).put("p", port)
        if (echo.isNotEmpty()) o.put("e", echo)
        return o.toString().toByteArray()
    }

    /** Our info as sent to one peer: exactly the own token the passphrase was bound to, plus its token. */
    private fun localInfoAs(own: String, echo: String): ByteArray =
        JSONObject().put("r", own).put("p", port).put("e", echo).toString().toByteArray()

    private fun isToken(t: String) = t.length == RPA_FRAME_BYTES * 2 && t.all { it in "0123456789abcdef" }

    /** A peer's info; anything without a well-formed token (e.g. an old {"h": key} publish) is ignored -
     *  old peers fail closed. */
    private fun parseInfo(b: ByteArray?): AwarePeer? = try {
        val o = JSONObject(String(b ?: return null))
        val r = o.optString("r", "").lowercase()
        val e = o.optString("e", "").lowercase()
        if (!isToken(r)) null
        else AwarePeer(r, if (o.has("p")) o.optInt("p") else null, if (isToken(e)) e else "")
    } catch (_: Exception) { null }

    /** The per-pairing, per-session data-path passphrase from the daemon (loopback + local token), bound to
     *  both tokens; "" for a stranger or an old daemon - then no data path at all (no shared fallback).
     *  Never logged. */
    private fun awarePsk(peerToken: String, ownToken: String): String = try {
        if (ownToken.isEmpty()) "" else {
            val r = JSONObject(entry().callAttr("aware_psk_json", context.filesDir.absolutePath, peerToken, ownToken).toString())
            if (r.optBoolean("ok")) r.optString("passphrase", "") else ""
        }
    } catch (_: Throwable) { "" }

    /** Asks the daemon whether it is a paired peer (omni_node_entry.aware_resolve_json). */
    private fun awarePaired(token: String): Boolean = try {
        val r = JSONObject(entry().callAttr("aware_resolve_json", context.filesDir.absolutePath,
            JSONArray(listOf(token)).toString()).toString())
        r.optJSONArray("resolved")?.let { (0 until it.length()).any { i -> it.optString(i) == token } } ?: false
    } catch (_: Throwable) { false }

    /** Keeps the publish in step with the daemon's token: off with no pairing, updated on rotation. */
    private fun refreshAwarePublish() {
        if (!running) return
        val a = try { JSONObject(entry().callAttr("aware_token_json", context.filesDir.absolutePath).toString()) }
            catch (_: Throwable) { return }
        val want = if (a.optBoolean("on")) a.optString("token") else ""
        if (want == awareToken) return
        main.post {
            awareToken = want
            val ps = publishSession
            val session = awareSession
            if (want.isEmpty()) { try { ps?.close() } catch (_: Throwable) {}; publishSession = null }
            else if (ps != null) safe("wifi_aware update") {
                ps.updatePublish(PublishConfig.Builder().setServiceName(AWARE_SERVICE).setServiceSpecificInfo(localInfo()).build())
            } else if (session != null) safe("wifi_aware publish") { publish(session) }
        }
    }

    private fun startAware() {
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE)) {
            awareState = "not on this phone"; return
        }
        val perm = if (Build.VERSION.SDK_INT >= 33) "android.permission.NEARBY_WIFI_DEVICES"
        else "android.permission.ACCESS_FINE_LOCATION"
        if (context.checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) {
            awareState = "needs Nearby devices permission"; return
        }
        val mgr = context.getSystemService(Context.WIFI_AWARE_SERVICE) as? WifiAwareManager
        if (mgr == null || !mgr.isAvailable) { awareState = "unavailable (Wi-Fi off?)"; return }
        awareState = "starting"
        mgr.attach(object : AttachCallback() {
            override fun onAttached(session: WifiAwareSession) {
                if (!running) { session.close(); return }
                awareSession = session
                if (awareToken.isNotEmpty()) safe("wifi_aware publish") { publish(session) }
                safe("wifi_aware subscribe") { subscribe(session) }
                io.execute { refreshAwarePublish() }
            }
            override fun onAttachFailed() { awareState = "attach failed" }
        }, main)
    }

    private fun publish(session: WifiAwareSession) {
        session.publish(PublishConfig.Builder().setServiceName(AWARE_SERVICE).setServiceSpecificInfo(localInfo()).build(),
            object : DiscoverySessionCallback() {
                override fun onPublishStarted(s: PublishDiscoverySession) { publishSession = s; awareState = "on" }
                override fun onMessageReceived(peer: PeerHandle, message: ByteArray) {
                    val i = parseInfo(message) ?: return
                    val mine = if (i.echo.isNotEmpty()) i.echo else awareToken  // our token as this peer saw it
                    io.execute {
                        if (!awarePaired(i.token)) return@execute         // strangers: no data path
                        i.psk = awarePsk(i.token, mine)
                        if (i.psk.isEmpty()) return@execute               // no passphrase: no data path
                        main.post { peerInfo[peer] = i; publishSession?.let { dataPath(it, peer) } }
                    }
                }
                override fun onSessionTerminated() { publishSession = null }
            }, main)
    }

    private fun subscribe(session: WifiAwareSession) {
        session.subscribe(SubscribeConfig.Builder().setServiceName(AWARE_SERVICE).build(),
            object : DiscoverySessionCallback() {
                override fun onSubscribeStarted(s: SubscribeDiscoverySession) { subscribeSession = s; awareState = "on" }
                override fun onServiceDiscovered(peer: PeerHandle, info: ByteArray?, mf: MutableList<ByteArray>?) {
                    val i = parseInfo(info) ?: return
                    if (i.token == awareToken) return
                    val mine = awareToken
                    if (mine.isEmpty()) return                           // nothing to bind a passphrase to
                    io.execute {
                        if (!awarePaired(i.token)) return@execute         // strangers: nothing sent back
                        i.psk = awarePsk(i.token, mine)
                        if (i.psk.isEmpty()) return@execute               // no passphrase: no data path
                        main.post {
                            peerInfo[peer] = i
                            val s = subscribeSession ?: return@post
                            safe("wifi_aware sendMessage") { s.sendMessage(peer, messageId++, localInfoAs(mine, i.token)) }
                            dataPath(s, peer)
                        }
                    }
                }
                override fun onSessionTerminated() { subscribeSession = null }
            }, main)
    }

    @SuppressLint("NewApi")
    private fun dataPath(session: DiscoverySession, peer: PeerHandle) {
        val psk = peerInfo[peer]?.psk ?: ""
        if (Build.VERSION.SDK_INT < 29 || psk.isEmpty() || !requestedPeers.add(peer)) return
        try {
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI_AWARE)
                .setNetworkSpecifier(WifiAwareNetworkSpecifier.Builder(session, peer).setPskPassphrase(psk).build())
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    val info = caps.transportInfo as? WifiAwareNetworkInfo ?: return
                    val addr = info.peerIpv6Addr ?: return
                    val known = peerInfo[peer] ?: return
                    val p = if (info.port > 0) info.port else (known.port ?: 5005)
                    addAddressed(addr.hostAddress ?: return, p, "wifi_aware", known.token)
                }
                override fun onUnavailable() { requestedPeers.remove(peer); err("wifi_aware: data path unavailable") }
                override fun onLost(network: Network) { requestedPeers.remove(peer) }
            }
            networkCallbacks.add(cb)
            (context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).requestNetwork(req, cb)
        } catch (t: Throwable) {
            requestedPeers.remove(peer); err("wifi_aware data path: ${t.message}")
        }
    }

    private fun stopAware() {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        networkCallbacks.forEach { try { cm?.unregisterNetworkCallback(it) } catch (_: Throwable) {} }
        networkCallbacks.clear(); requestedPeers.clear(); peerInfo.clear()
        try { publishSession?.close() } catch (_: Throwable) {}
        try { subscribeSession?.close() } catch (_: Throwable) {}
        try { awareSession?.close() } catch (_: Throwable) {}
        publishSession = null; subscribeSession = null; awareSession = null; awareState = "off"
    }
}
