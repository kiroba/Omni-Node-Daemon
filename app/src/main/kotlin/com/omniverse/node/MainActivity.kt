package com.omniverse.node

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.biometrics.BiometricPrompt
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.journeyapps.barcodescanner.ScanOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * The Omni Node screen: a thin Android shell around the shared core (omni_node_core through
 * Chaquopy, see NodeCore). It renders NodeCore.state() every 3 s and sends every tap to NodeCore.act().
 * No status logic and no words live here: every string on screen comes from the core's ui_state()
 * (CI's parity check fails if a .kt file spells out Node words). What stays is Android: views, dialogs,
 * the screen lock before the token, permissions, the battery prompt, the clipboard and starting or
 * stopping OmniDaemonService when the core says so.
 */
class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private val reads = Executors.newSingleThreadExecutor()     // ui_state refreshes
    private val acts = Executors.newSingleThreadExecutor()      // actions (pairing can take 45 s)
    private val updates = Executors.newSingleThreadExecutor()   // update check + APK download
    private var state = JSONObject()
    private var words = JSONObject()
    private var built = false
    private var painting = false
    private var reading = false
    private var pad = 0

    private lateinit var root: LinearLayout
    private lateinit var master: Switch
    private lateinit var statusDot: TextView
    private lateinit var statusLine: TextView
    private lateinit var statusDetail: TextView
    private lateinit var nodeLine: TextView
    private lateinit var versionLine: TextView
    private lateinit var connectHint: TextView
    private lateinit var radioTitle: TextView
    private lateinit var radioLine: TextView
    private lateinit var wanLine: TextView
    private lateinit var internetSwitch: Switch
    private lateinit var relaySwitch: Switch
    private lateinit var relayHint: TextView
    private lateinit var relayLine: TextView
    private lateinit var peersHint: TextView
    private lateinit var peerBox: LinearLayout
    private lateinit var quietLine: TextView
    private lateinit var offerCard: LinearLayout
    private lateinit var offerCode: TextView
    private lateinit var offerExpiry: TextView
    private lateinit var offerText: TextView
    private lateinit var offerQr: ImageView
    private var qrDrawn: String? = null
    private lateinit var pairedBox: LinearLayout
    private lateinit var encTitle: TextView
    private lateinit var encHint: TextView
    private lateinit var encSwitch: Switch
    private lateinit var encRow: LinearLayout
    private lateinit var encLine: TextView
    private lateinit var encBox: LinearLayout
    private lateinit var encForgetAll: Button
    private lateinit var updateLine: TextView
    private lateinit var updateGet: Button
    private lateinit var updateBadge: TextView
    private var updateBusy = false
    @Volatile private var downloadCancelled = false
    private var pendingApk: File? = null                        // waiting for "Allow from this source"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pad = (24 * resources.displayMetrics.density).toInt()
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad * 2, pad, pad * 2)
        }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.BLACK)
            isFillViewport = true
            addView(root)
        })
        load(refresh = false)
        submit(updates) { AppUpdate.clearCache(this) }          // an earlier download is installed or unwanted
        quietUpdateCheck()
    }

    override fun onResume() {
        super.onResume()
        ui.post(refresh)
    }

    override fun onPause() {
        ui.removeCallbacks(refresh)
        super.onPause()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)   // results of work still running must not reach a dead screen
        reads.shutdownNow()
        acts.shutdownNow()
        downloadCancelled = true
        updates.shutdownNow()
        super.onDestroy()
    }

    private val gone get() = isFinishing || isDestroyed

    /** Run off the main thread. After onDestroy the executors are shut down: a late callback from the
     *  old screen (a 45 s pair answer after the scanner or a rotation recreated it) is dropped, not a crash. */
    private fun submit(ex: ExecutorService, task: () -> Unit): Boolean {
        if (gone || ex.isShutdown) return false
        return try { ex.execute(task); true } catch (_: RejectedExecutionException) { false }
    }

    private val refresh = object : Runnable {
        override fun run() {
            load(refresh = true)
            ui.postDelayed(this, 3_000L)
        }
    }

    /** Off the main thread: ask the core for the screen, then paint it. */
    private fun load(refresh: Boolean) {
        if (reading || gone) return
        reading = true
        val queued = submit(reads) {
            val s = try { NodeCore.state(this, refresh) } catch (t: Throwable) { JSONObject().put("error", t.toString()) }
            ui.post {
                reading = false
                if (gone) return@post
                if (s.has("error")) showError(s.optString("error")) else render(s)
            }
        }
        if (!queued) reading = false
    }

    private fun showError(text: String) {
        if (built) { Toast.makeText(this, text, Toast.LENGTH_LONG).show(); return }
        root.removeAllViews()
        root.addView(TextView(this).apply { this.text = text; setTextColor(Color.WHITE) })
    }

    private fun w(key: String) = words.optString(key)
    private fun color(hex: String?) = try { Color.parseColor(hex) } catch (_: Exception) { Color.WHITE }
    private fun c(key: String) = color(state.optJSONObject("colors")?.optString(key))

    // ---- building the views once, from the first state ----

    private fun build(s: JSONObject) {
        state = s
        words = s.getJSONObject("words")
        root.removeAllViews()
        (root.parent as? View)?.setBackgroundColor(c("bg"))
        root.addView(text(s.optString("title"), 26f, c("text"), bold = true))
        root.addView(text(s.optString("subtitle"), 15f, c("text_2")).apply {
            gravity = Gravity.CENTER
            setPadding(0, pad / 2, 0, pad * 2)
        })
        master = Switch(this).apply {
            text = s.getJSONObject("network").optString("label")
            textSize = 20f
            setTextColor(c("text"))
            setOnCheckedChangeListener { _, on -> if (!painting) act("network", JSONObject().put("on", on)) }
        }
        root.addView(master, full())
        // Status card: a coloured dot + the one status line + detail, node key, versions.
        val card = card()
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        statusDot = TextView(this).apply { text = "\u25CF"; textSize = 22f; setPadding(0, 0, pad / 2, 0) }
        statusLine = text("", 18f, c("text"), bold = true)
        row.addView(statusDot)
        row.addView(statusLine)
        card.addView(row)
        statusDetail = text("", 14f, c("text_2")).apply { setPadding(0, pad / 4, 0, 0) }
        card.addView(statusDetail)
        versionLine = text("", 12f, c("text_3"))
        card.addView(versionLine)
        root.addView(card, full().apply { topMargin = pad; bottomMargin = pad / 2 })
        nodeLine = text("", 13f, c("text_3")).apply { setOnClickListener { act("copy_node_key") } }
        root.addView(nodeLine, full())
        root.addView(button(s.getJSONObject("connect").optString("button")) { connectApps() },
            full().apply { topMargin = pad })
        connectHint = text("", 13f, c("text_3")).apply { gravity = Gravity.CENTER; setPadding(0, pad / 3, 0, 0) }
        root.addView(connectHint, full())
        // Nearby radios (phones)
        radioTitle = section(w("RADIOS_TITLE"))
        root.addView(radioTitle)
        radioLine = text("", 14f, c("text_2")).apply { setOnClickListener { askRadioPermissionsIfNeeded() } }
        root.addView(radioLine, full())
        // Internet
        val inet = s.getJSONObject("internet")
        root.addView(section(inet.optString("title")))
        wanLine = text("", 14f, c("text_2")).apply { setOnLongClickListener { act("copy_address"); true } }
        root.addView(wanLine, full())
        internetSwitch = switch(inet.optString("switch")) { on -> act("internet", JSONObject().put("on", on)) }
        root.addView(internetSwitch, full())
        root.addView(text(inet.optString("hint"), 13f, c("text_3")), full())
        // Relay calls
        val relay = s.getJSONObject("relay")
        root.addView(section(relay.optString("section")))
        relaySwitch = switch(relay.optString("title")) { on -> act("relay", JSONObject().put("on", on)) }
        root.addView(relaySwitch, full())
        relayHint = text("", 13f, c("text_3"))
        root.addView(relayHint, full())
        relayLine = text("", 14f, c("text_2")).apply {
            setPadding(0, pad / 4, 0, 0)
            setOnClickListener { relayCapDialog() }
        }
        root.addView(relayLine, full())
        // Peers
        val peers = s.getJSONObject("peers")
        root.addView(section(peers.optString("title")))
        peersHint = text("", 13f, c("text_3"))
        root.addView(peersHint, full())
        peerBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(peerBox, full())
        root.addView(button(peers.optString("button")) { addPeerDialog() }, full().apply { topMargin = pad / 3 })
        // Pair a device
        val pr = s.getJSONObject("pairing")
        root.addView(section(pr.optString("title")))
        root.addView(text(pr.optString("hint"), 13f, c("text_3")), full())
        quietLine = text("", 14f, c("text_3")).apply { setPadding(0, pad / 4, 0, 0) }
        root.addView(quietLine, full())
        val pairButtons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        pairButtons.addView(button(w("PAIR_SHOW")) { act("pair_offer") }, weight())
        pairButtons.addView(button(w("PAIR_ENTER")) { enterPairCodeDialog() }, weight())
        if (w("PAIR_SCAN").isNotEmpty()) pairButtons.addView(button(w("PAIR_SCAN")) { scanPairCode() }, weight())
        root.addView(pairButtons, full().apply { topMargin = pad / 3 })
        offerCard = card().apply { visibility = View.GONE }
        offerCode = text("", 34f, c("text"), bold = true).apply { typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD) }
        offerExpiry = text("", 13f, c("text_2"))
        offerText = text("", 11f, c("text_3")).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(0, pad / 3, 0, 0)
        }
        offerCard.addView(offerCode)
        offerCard.addView(offerExpiry)
        offerQr = ImageView(this).apply { setPadding(0, pad / 3, 0, 0); visibility = View.GONE }
        offerCard.addView(offerQr, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        offerCard.addView(text(w("PAIR_CODE_HOWTO"), 13f, c("text_2")).apply { setPadding(0, pad / 4, 0, 0) })
        offerCard.addView(offerText)
        offerCard.addView(text(w("PAIR_TEXT_WARNING"), 12f, c("text_3")))
        val offerButtons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        offerButtons.addView(button(w("PAIR_COPY")) { act("copy_pair_text") }, weight())
        offerButtons.addView(button(w("PAIR_STOP")) { act("pair_cancel") }, weight())
        offerCard.addView(offerButtons)
        root.addView(offerCard, full().apply { topMargin = pad / 3 })
        pairedBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(pairedBox, full())
        // People you met (encounters, daemon v8.29.0+): the core decides every word; hidden on an older core.
        encTitle = section(w("ENC_TITLE"))
        root.addView(encTitle)
        encHint = text(w("ENC_HINT"), 13f, c("text_3"))
        root.addView(encHint, full())
        encSwitch = switch(w("ENC_SWITCH")) { on -> toggleEncounters(on) }
        root.addView(encSwitch, full())
        encLine = text("", 14f, c("text_3")).apply { setPadding(0, pad / 4, 0, 0) }
        root.addView(encLine, full())
        encRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        encRow.addView(button(w("ENC_NAME")) { encounterNameDialog(null) }, weight())
        encForgetAll = button(w("ENC_FORGET_ALL")) {
            confirm(w("ENC_FORGET_ALL"), w("ENC_FORGET_ALL_CONFIRM"), w("ENC_FORGET")) { act("encounters_forget_all") }
        }
        encRow.addView(encForgetAll, weight())
        root.addView(encRow, full().apply { topMargin = pad / 3 })
        encBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(encBox, full())
        // Updates: the check, the words and the banner are the core's; download + install are Android's (AppUpdate).
        val upd = s.getJSONObject("update")
        val utitle = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        utitle.addView(section(upd.optString("title")).apply { layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT) })
        updateBadge = TextView(this).apply {
            text = "\u25CF"                                    // small dot: a newer Omni Node is out
            textSize = 12f
            setPadding(pad / 3, pad, 0, pad / 4)
            visibility = View.GONE
        }
        utitle.addView(updateBadge)
        root.addView(utitle, full())
        val urow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        urow.addView(button(upd.optString("button")) { checkForUpdate(installNow = false) }, weight())
        updateGet = button(upd.optString("get")) { checkForUpdate(installNow = true) }
        urow.addView(updateGet, weight())
        root.addView(urow, full())
        updateLine = text("", 14f, c("text_2"))
        root.addView(updateLine, full())
        built = true
    }

    private fun full() = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
    private fun weight() = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)

    private fun text(t: String, size: Float, col: Int, bold: Boolean = false) = TextView(this).apply {
        text = t
        textSize = size
        setTextColor(col)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun section(title: String) = text(title, 17f, c("text"), bold = true).apply {
        setPadding(0, pad, 0, pad / 4)
        layoutParams = full()
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 15f
        setOnClickListener { onClick() }
    }

    private fun switch(label: String, onChange: (Boolean) -> Unit) = Switch(this).apply {
        text = label
        textSize = 16f
        setTextColor(c("text"))
        setOnCheckedChangeListener { _, on -> if (!painting) onChange(on) }
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(pad, pad * 2 / 3, pad, pad * 2 / 3)
        background = GradientDrawable().apply {
            cornerRadius = 16 * resources.displayMetrics.density
            setColor(c("card"))
            setStroke((1 * resources.displayMetrics.density).toInt(), c("card_edge"))
        }
    }

    // ---- painting every state ----

    private fun render(s: JSONObject) {
        if (!built) build(s)
        state = s
        words = s.optJSONObject("words") ?: words
        painting = true
        try {
            master.isChecked = s.getJSONObject("network").optBoolean("on")
            val st = s.getJSONObject("status")
            statusLine.text = st.optString("line")
            statusDot.setTextColor(color(st.optString("color")))
            statusDetail.text = st.optString("detail")
            nodeLine.text = st.optString("node_line")
            versionLine.text = s.optString("version_line")
            connectHint.text = s.getJSONObject("connect").optString("hint")
            val radios = s.optJSONObject("radios")
            radioTitle.visibility = if (radios == null) View.GONE else View.VISIBLE
            radioLine.visibility = radioTitle.visibility
            if (radios != null) {
                radioLine.text = radios.optString("line")
                radioLine.setTextColor(color(radios.optString("color")))
            }
            val inet = s.getJSONObject("internet")
            wanLine.text = inet.optString("line")
            wanLine.setTextColor(color(inet.optString("color")))
            internetSwitch.isChecked = inet.optBoolean("on")
            val relay = s.getJSONObject("relay")
            relaySwitch.isChecked = relay.optBoolean("on")
            relayHint.text = relay.optString("hint")
            relayLine.text = relay.optString("line")
            relayLine.setTextColor(color(relay.optString("color")))
            val peers = s.getJSONObject("peers")
            peersHint.text = peers.optString("hint")
            paintPeers(peers.optJSONArray("items") ?: JSONArray())
            paintPairing(s.getJSONObject("pairing"))
            paintEncounters(s.optJSONObject("encounters"))
            val upd = s.getJSONObject("update")
            updateLine.text = upd.optString("line")
            updateLine.setTextColor(color(upd.optString("color")))
            updateGet.visibility = if (upd.optString("url").isEmpty()) View.GONE else View.VISIBLE
            updateBadge.visibility = if (upd.optBoolean("newer")) View.VISIBLE else View.GONE
            updateBadge.setTextColor(color(upd.optString("color")))
            if (updateBusy && !upd.optBoolean("newer")) updateLine.text = w("UPDATE_CHECKING")
        } finally {
            painting = false
        }
        val toasts = s.optJSONArray("toasts") ?: JSONArray()
        for (i in 0 until toasts.length()) toast(toasts.optString(i))
    }

    private fun paintPeers(items: JSONArray) {
        peerBox.removeAllViews()
        for (i in 0 until items.length()) {
            val p = items.getJSONObject(i)
            peerBox.addView(text(p.optString("label"), 15f, color(p.optString("color"))).apply {
                setPadding(0, 12, 0, 12)
                setOnClickListener { removePeer(p) }
            })
        }
    }

    private fun paintPairing(pr: JSONObject) {
        quietLine.text = pr.optString("quiet_line")
        quietLine.setTextColor(color(pr.optString("quiet_color")))
        val o = pr.optJSONObject("offer")
        if (o != null) {
            offerCode.text = o.optString("code")
            offerExpiry.text = o.optString("expiry")
            val payload = o.optString("payload")
            offerText.text = payload
            if (qrDrawn != payload) {
                qrDrawn = payload
                val bmp = qrBitmap(payload)
                offerQr.setImageBitmap(bmp)
                offerQr.visibility = if (bmp == null) View.GONE else View.VISIBLE
            }
            // The code card carries the mesh key: keep it out of screenshots, recents and casting.
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            offerCard.visibility = View.VISIBLE
        } else {
            offerCard.visibility = View.GONE
            offerQr.setImageBitmap(null)
            qrDrawn = null
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        pairedBox.removeAllViews()
        val paired = pr.optJSONArray("paired") ?: JSONArray()
        if (paired.length() == 0) {
            pairedBox.addView(text(pr.optString("none"), 15f, c("text_3")).apply { setPadding(0, 12, 0, 12) })
        }
        for (i in 0 until paired.length()) {
            val p = paired.getJSONObject(i)
            pairedBox.addView(text(p.optString("line"), 15f, color(p.optString("color"))).apply {
                setPadding(0, 12, 0, 12)
                setOnClickListener { removePaired(p) }
            })
        }
    }

    private fun paintEncounters(en: JSONObject?) {
        val vis = if (en == null) View.GONE else View.VISIBLE
        for (v in listOf(encTitle, encHint, encSwitch, encLine, encRow, encBox)) v.visibility = vis
        if (en == null) return
        encTitle.text = en.optString("title")
        encHint.text = en.optString("hint")
        encSwitch.text = en.optString("switch")
        encSwitch.isChecked = en.optBoolean("on")
        encSwitch.isEnabled = en.optBoolean("available")
        encLine.text = en.optString("line")
        encLine.setTextColor(color(en.optString("color")))
        encRow.visibility = if (en.optBoolean("available")) View.VISIBLE else View.GONE
        encForgetAll.visibility = if (en.optString("forget_all").isEmpty()) View.GONE else View.VISIBLE
        encBox.removeAllViews()
        if (!en.optBoolean("available")) return
        val items = en.optJSONArray("items") ?: JSONArray()
        if (items.length() == 0) {
            encBox.addView(text(en.optString("none"), 15f, c("text_3")).apply { setPadding(0, 12, 0, 12) })
        }
        for (i in 0 until items.length()) {
            val e = items.getJSONObject(i)
            encBox.addView(text(e.optString("line"), 15f, color(e.optString("color"))).apply {
                setPadding(0, 12, 0, 12)
                setOnClickListener {
                    confirm(w("ENC_FORGET"), e.optString("confirm"), w("ENC_FORGET")) {
                        act("encounter_forget", JSONObject().put("id", e.optString("id")))
                    }
                }
            })
        }
    }

    /** Turning on with no saved name asks for one first (the core answers ask_name). Once it is on, a phone
     *  whose daemon does Bluetooth encounters asks for the Nearby devices permission now, if it's missing:
     *  this is the moment the person chose to be found nearby, not app start. */
    private fun toggleEncounters(on: Boolean) {
        act("encounters", JSONObject().put("on", on)) { r ->
            if (on && r.optBoolean("ask_name")) encounterNameDialog(turnOn = true)
            else if (on && r.optBoolean("ok")) askEncounterRadioPermissions()
        }
    }

    private fun askEncounterRadioPermissions() {
        if (Build.VERSION.SDK_INT < 31) return              // older Android: BLE needs no runtime grant beyond start
        val bt = listOf("android.permission.BLUETOOTH_SCAN", "android.permission.BLUETOOTH_ADVERTISE",
            "android.permission.BLUETOOTH_CONNECT").filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (bt.isNotEmpty()) requestPermissions(bt.toTypedArray(), REQ_ENC_RADIOS)
    }

    private fun encounterNameDialog(turnOn: Boolean?) {
        val cur = state.optJSONObject("encounters")?.optString("name") ?: ""
        inputDialog(w("ENC_NAME"), w("ENC_NAME_HOWTO"), w("ENC_NAME_EXAMPLE"), w("OK"),
            type = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PERSON_NAME, initial = cur) { name ->
            if (name.isBlank()) return@inputDialog
            if (turnOn == true) act("encounters", JSONObject().put("on", true).put("name", name.trim())) { r ->
                if (r.optBoolean("ok")) askEncounterRadioPermissions()
            }
            else act("encounter_name", JSONObject().put("name", name.trim()))
        }
    }

    // ---- actions: the core decides; this applies the Android effects ----

    private fun act(action: String, args: JSONObject = JSONObject(), after: ((JSONObject) -> Unit)? = null) {
        submit(acts) {
            val r = try { NodeCore.act(this, action, args) } catch (t: Throwable) { JSONObject().put("toast", t.toString()) }
            ui.post {
                if (gone) return@post
                applyResult(r)
                after?.invoke(r)
                load(refresh = false)
            }
        }
    }

    private fun applyResult(r: JSONObject) {
        val effects = r.optJSONArray("effects") ?: JSONArray()
        for (i in 0 until effects.length()) {
            when (effects.optString(i)) {
                "start_node" -> askPermissionsThen { OmniDaemonService.start(this); askBatteryOnce() }
                "stop_node" -> OmniDaemonService.stop(this)
                "settings_changed" -> OmniDaemonService.kick(this)
            }
        }
        val copy = r.optString("copy")
        if (copy.isNotEmpty()) copyText(copy, r.optBoolean("sensitive"))
        val url = r.optString("url")
        if (url.isNotEmpty() && r.optString("toast").isNotEmpty()) updateGet.visibility = View.VISIBLE
        toast(r.optString("toast"))
    }

    private fun toast(msg: String) {
        if (msg.isNotEmpty()) Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    private fun copyText(text: String, sensitive: Boolean) {
        val clip = ClipData.newPlainText(w("TITLE"), text)
        // Keeps the token and pairing text out of the keyboard's clipboard preview on Android 13+.
        if (sensitive) clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
    }

    private fun openUrl(url: String) {
        if (url.isEmpty()) return
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) {}
    }

    private fun inputDialog(title: String, message: String, hint: String, ok: String,
                            type: Int = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
                            initial: String = "", onOk: (String) -> Unit) {
        val input = EditText(this).apply {
            this.hint = hint
            inputType = type
            isSingleLine = true
            setText(initial)
        }
        val p = (16 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply { setPadding(p, p / 2, p, 0); addView(input, full()) }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setView(box)
            .setNegativeButton(w("CANCEL"), null)
            .setPositiveButton(ok) { _, _ -> onOk(input.text.toString()) }
            .show()
    }

    private fun confirm(title: String, message: String, ok: String, onOk: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton(w("KEEP"), null)
            .setPositiveButton(ok) { _, _ -> onOk() }
            .show()
    }

    private fun addPeerDialog() = inputDialog(w("ADD_PEER"), w("ADD_PEER_HOWTO"), w("ADD_PEER_EXAMPLE"), w("ADD")) {
        act("add_peer", JSONObject().put("text", it))
    }

    private fun removePeer(p: JSONObject) = confirm(p.optString("remove_title"), p.optString("remove_body"), w("PAIR_REMOVE")) {
        act("remove_peer", JSONObject().put("key", p.optString("key")))
    }

    private fun enterPairCodeDialog() {
        if (!state.getJSONObject("network").optBoolean("on")) { toast(w("NETWORK_FIRST")); return }
        inputDialog(w("PAIR_ENTER"), w("PAIR_ENTER_HOWTO"), w("PAIR_EXAMPLE"), w("PAIR")) {
            toast(w("PAIR_LOOKING"))
            act("pair_accept", JSONObject().put("text", it))
        }
    }

    /** The pairing text as a QR bitmap (ZXing core). Never logged. */
    private fun qrBitmap(text: String): Bitmap? {
        if (text.isEmpty()) return null
        return try {
            val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 2))
            val cell = maxOf(3, (220 * resources.displayMetrics.density).toInt() / m.width)
            val size = m.width * cell
            val px = IntArray(size * size)
            for (y in 0 until size) for (x in 0 until size)
                px[y * size + x] = if (m.get(x / cell, y / cell)) Color.BLACK else Color.WHITE
            Bitmap.createBitmap(px, size, size, Bitmap.Config.RGB_565)
        } catch (_: Exception) {
            null
        }
    }

    /** Scan a code: the camera is asked for only here. Denied -> Enter a code. */
    private fun scanPairCode() {
        if (!state.getJSONObject("network").optBoolean("on")) { toast(w("NETWORK_FIRST")); return }
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startScanner()
        else requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
    }

    private fun startScanner() {
        val opts = ScanOptions()
            .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            .setPrompt(w("PAIR_SCAN_PROMPT"))
            .setBeepEnabled(false)
            .setOrientationLocked(false)
        try {
            startActivityForResult(opts.createScanIntent(this), REQ_SCAN)
        } catch (_: Exception) {
            enterPairCodeDialog()
        }
    }

    private fun scanned(text: String?) {
        if (text.isNullOrEmpty()) return                       // backed out of the camera
        if (!text.startsWith(PAIR_SCHEME)) { toast(w("PAIR_SCAN_NOT_OMNI")); return }
        toast(w("PAIR_LOOKING"))
        act("pair_accept", JSONObject().put("text", text))
    }

    private fun removePaired(p: JSONObject) = confirm(w("PAIR_REMOVE"), p.optString("confirm"), w("PAIR_REMOVE")) {
        act("pair_remove", JSONObject().put("pubkey", p.optString("pubkey")))
    }

    private fun relayCapDialog() {
        val relay = state.optJSONObject("relay") ?: return
        val caps = relay.optJSONArray("caps") ?: return
        val labels = Array(caps.length()) { caps.getJSONObject(it).optString("label") }
        val mbs = IntArray(caps.length()) { caps.getJSONObject(it).optInt("mb") }
        val current = mbs.indexOf(relay.optInt("cap_mb")).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle(relay.optString("cap_title"))
            .setSingleChoiceItems(labels, current) { d, which ->
                d.dismiss()
                act("relay_cap", JSONObject().put("mb", mbs[which]))
            }
            .setNegativeButton(w("CANCEL"), null)
            .show()
    }

    // ---- Updates: check, download into the cache, Android's installer (never installs on its own) ----

    /** On launch, at most once a day: only a toast + the badge when something newer is out; errors stay quiet. */
    private fun quietUpdateCheck() {
        if (!NodePrefs.updateCheckDue(this)) return
        NodePrefs.setUpdateChecked(this)
        submit(updates) {
            val r = AppUpdate.check(this)
            ui.post {
                if (r.optBoolean("ok") && r.optBoolean("newer")) toast(r.optString("line"))
                if (r.optBoolean("ok")) load(refresh = false)
            }
        }
    }

    /** "Check for updates" (installNow = false) asks first; "Get it" (installNow = true) goes straight to the download. */
    private fun checkForUpdate(installNow: Boolean) {
        if (updateBusy) return
        updateBusy = true
        if (built) updateLine.text = w("UPDATE_CHECKING")
        submit(updates) {
            val r = AppUpdate.check(this)
            ui.post {
                updateBusy = false
                load(refresh = false)
                if (isFinishing || isDestroyed) return@post
                when {
                    !r.optBoolean("ok") || !r.optBoolean("newer") -> toast(r.optString("line"))
                    r.optString("apk_url").isEmpty() -> openUrl(r.optString("page_url"))
                    installNow -> downloadUpdate(r)
                    else -> offerUpdate(r)
                }
            }
        }
    }

    private fun mb(bytes: Long) = String.format(java.util.Locale.US, "%.1f", bytes / 1_048_576.0)

    private fun offerUpdate(r: JSONObject) {
        val size = r.optLong("size")
        AlertDialog.Builder(this)
            .setTitle(r.optString("line"))
            .setMessage(if (size > 0) getString(R.string.update_offer_body_size, mb(size)) else getString(R.string.update_offer_body))
            .setNegativeButton(w("NOT_NOW"), null)
            .setPositiveButton(getString(R.string.update_action)) { _, _ -> downloadUpdate(r) }
            .show()
    }

    private fun downloadUpdate(r: JSONObject) {
        if (updateBusy) return
        updateBusy = true
        downloadCancelled = false
        val latest = r.optString("latest")
        val p = (16 * resources.displayMetrics.density).toInt()
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { isIndeterminate = true; max = 1000 }
        val label = TextView(this).apply { textSize = 13f; setPadding(0, p / 2, 0, 0) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(p, p / 2, p, 0)
            addView(bar, full())
            addView(label, full())
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle(getString(R.string.update_downloading, latest))
            .setView(box)
            .setCancelable(false)
            .setNegativeButton(w("CANCEL")) { _, _ -> downloadCancelled = true }
            .show()
        fun close() { try { if (!isFinishing && !isDestroyed) dlg.dismiss() } catch (_: Exception) {} }
        submit(updates) {
            try {
                val apk = AppUpdate.download(this, r.optString("apk_url"), latest, r.optLong("size"), { downloadCancelled }) { done, total ->
                    ui.post {
                        if (total > 0) { bar.isIndeterminate = false; bar.progress = (done * 1000 / total).toInt() }
                        label.text = if (total > 0) getString(R.string.update_progress, mb(done), mb(total)) else getString(R.string.update_progress_unknown, mb(done))
                    }
                }
                val verdict = AppUpdate.verify(this, apk)
                ui.post {
                    updateBusy = false
                    close()
                    when (verdict) {
                        AppUpdate.Verdict.OK -> install(apk)
                        AppUpdate.Verdict.OTHER_KEY -> otherKeyDialog(r)
                        AppUpdate.Verdict.NOT_NEWER -> { AppUpdate.clearCache(this); toast(getString(R.string.update_not_newer)) }
                        AppUpdate.Verdict.NOT_OMNI_NODE -> { AppUpdate.clearCache(this); toast(getString(R.string.update_bad_file)) }
                    }
                }
            } catch (t: Throwable) {
                ui.post {
                    updateBusy = false
                    close()
                    if (!downloadCancelled) toast(getString(R.string.update_download_failed, t.message ?: t.javaClass.simpleName))
                }
            }
        }
    }

    /** Android 8+ asks once per app before it may install updates: explain, then open that switch. */
    private fun install(apk: File) {
        if (AppUpdate.canInstall(this)) { launchInstaller(apk); return }
        pendingApk = apk
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.update_allow_title))
            .setMessage(getString(R.string.update_allow_body))
            .setNegativeButton(w("NOT_NOW")) { _, _ -> pendingApk = null }
            .setPositiveButton(getString(R.string.update_allow_open)) { _, _ ->
                try {
                    startActivityForResult(AppUpdate.allowInstallsIntent(this), REQ_ALLOW_INSTALL)
                } catch (e: Exception) {
                    pendingApk = null
                    toast(getString(R.string.update_install_failed, e.javaClass.simpleName))
                }
            }
            .show()
    }

    private fun launchInstaller(apk: File) {
        try {
            startActivity(AppUpdate.installIntent(this, apk))
        } catch (e: Exception) {
            toast(getString(R.string.update_install_failed, e.message ?: e.javaClass.simpleName))
        }
    }

    /** The phone has a build signed with another (older, per-build debug) key: Android can't update over it. */
    private fun otherKeyDialog(r: JSONObject) {
        AppUpdate.clearCache(this)
        val b = AlertDialog.Builder(this)
            .setTitle(getString(R.string.update_key_title))
            .setMessage(getString(R.string.update_key_body))
            .setNegativeButton(w("CLOSE"), null)
        val page = r.optString("page_url")
        if (page.isNotEmpty()) b.setPositiveButton(getString(R.string.update_release_page)) { _, _ -> openUrl(page) }
        b.show()
    }

    // ---- Connect apps: the token, only after the phone's own lock (fingerprint, face, PIN) ----

    private fun connectApps() = act("token") { r -> if (r.optBoolean("ok")) unlockThenShow(r) }

    private fun unlockThenShow(r: JSONObject) {
        val km = getSystemService(KeyguardManager::class.java)
        if (!km.isDeviceSecure) {
            AlertDialog.Builder(this)
                .setTitle(w("NO_LOCK_TITLE"))
                .setMessage(w("NO_LOCK_BODY"))
                .setNegativeButton(w("CANCEL"), null)
                .setPositiveButton(w("SHOW")) { _, _ -> showToken(r) }
                .show()
            return
        }
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                BiometricPrompt.Builder(this)
                    .setTitle(r.optString("unlock_title"))
                    .setSubtitle(r.optString("unlock_subtitle"))
                    .setAllowedAuthenticators(
                        android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_WEAK or
                            android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
                    )
                    .build()
                    .authenticate(CancellationSignal(), mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                            showToken(r)
                        }
                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                            // Cancelled or locked out: stay on the screen, never crash.
                        }
                    })
            } catch (e: Exception) {
                unlockWithScreenLock(km, r)
            }
        } else {
            unlockWithScreenLock(km, r)
        }
    }

    private var pendingToken: JSONObject? = null

    /** Fallback: the phone's own PIN/pattern screen. If even that is unavailable, show after the warning above. */
    private fun unlockWithScreenLock(km: KeyguardManager, r: JSONObject) {
        try {
            @Suppress("DEPRECATION")
            val i = km.createConfirmDeviceCredentialIntent(r.optString("unlock_title"), r.optString("unlock_subtitle"))
            if (i == null) showToken(r) else { pendingToken = r; startActivityForResult(i, REQ_UNLOCK) }
        } catch (e: Exception) {
            showToken(r)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_ALLOW_INSTALL) {
            // Some phones report RESULT_CANCELED even after the switch was turned on: ask the system instead.
            val apk = pendingApk
            pendingApk = null
            if (apk == null || !apk.exists()) return
            if (AppUpdate.canInstall(this)) launchInstaller(apk) else toast(getString(R.string.update_not_allowed))
            return
        }
        if (requestCode == REQ_UNLOCK && resultCode == RESULT_OK) pendingToken?.let { showToken(it) }
        if (requestCode == REQ_SCAN) {
            scanned(if (resultCode == RESULT_OK) data?.getStringExtra("SCAN_RESULT") else null)
            return
        }
        pendingToken = null
    }

    private fun showToken(r: JSONObject) {
        val p = (16 * resources.displayMetrics.density).toInt()
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(p, p / 2, p, 0) }
        body.addView(TextView(this).apply { text = r.optString("howto"); textSize = 14f })
        body.addView(TextView(this).apply {
            text = r.optString("token")
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(0, p, 0, 0)
        })
        AlertDialog.Builder(this)
            .setTitle(r.optString("title"))
            .setView(body)
            .setNegativeButton(w("CLOSE"), null)
            .setPositiveButton(r.optString("copy_label")) { _, _ -> act("copy_token") }
            .show()
    }

    // ---- Android permissions and battery ----

    private var afterPermissions: (() -> Unit)? = null

    private fun askPermissionsThen(next: () -> Unit) {
        val ask = ArrayList(NodeEnv.missingRadioPermissions(this))
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) ask += Manifest.permission.POST_NOTIFICATIONS
        if (ask.isNotEmpty()) {
            afterPermissions = next
            requestPermissions(ask.toTypedArray(), REQ_START)
        } else {
            next()
        }
    }

    private fun askRadioPermissionsIfNeeded() {
        if (state.optJSONObject("radios")?.optBoolean("ask_permission") != true) return
        val missing = NodeEnv.missingRadioPermissions(this)
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), REQ_RADIOS)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // The node runs either way; without the permission the status just isn't in the shade.
        if (requestCode == REQ_RADIOS) { OmniDaemonService.radiosChanged(this); return }
        if (requestCode == REQ_ENC_RADIOS) {
            OmniDaemonService.radiosChanged(this)
            if (grantResults.any { it != PackageManager.PERMISSION_GRANTED }) toast(getString(R.string.enc_ble_permission_off))
            return
        }
        if (requestCode == REQ_CAMERA) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startScanner()
            else {
                // "Don't ask again" (no rationale left): say why the camera won't open, then the typed path.
                if (!shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) toast(w("PAIR_CAMERA_OFF"))
                enterPairCodeDialog()
            }
            return
        }
        afterPermissions?.invoke()
        afterPermissions = null
    }

    /** Asked once, in plain words, and only after the person turned the node on. */
    private fun askBatteryOnce() {
        if (NodePrefs.askedBattery(this)) return
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) return
        NodePrefs.setAskedBattery(this)
        AlertDialog.Builder(this)
            .setTitle(w("BATTERY_TITLE"))
            .setMessage(w("BATTERY_BODY"))
            .setNegativeButton(w("NOT_NOW"), null)
            .setPositiveButton(w("ALLOW")) { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                } catch (_: Exception) {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            }
            .show()
    }

    companion object {
        private const val REQ_START = 1
        private const val REQ_UNLOCK = 7
        private const val REQ_RADIOS = 8
        private const val REQ_ALLOW_INSTALL = 9
        private const val REQ_CAMERA = 10
        private const val REQ_SCAN = 11
        private const val REQ_ENC_RADIOS = 12
        private const val PAIR_SCHEME = "omni://pair?"
    }
}
