package com.example.tabletklavye

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot

/** Telefon/tableti Bluetooth klavye + fare olarak tanıtır. Rapor 1: klavye, Rapor 2: fare (16 bit X/Y) */
@SuppressLint("MissingPermission")
class Hid(private val ctx: Context, private val log: (String) -> Unit) {

    // ===== AYARLAR =====
    private val MOUSE_GAP = 12L   // fare paketleri arası en az ms (düşük = hızlı ama kuyruk riski, yüksek = biraz kesik)
    // ===================

    private val adapter: BluetoothAdapter =
        (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    @Volatile private var hid: BluetoothHidDevice? = null
    @Volatile private var host: BluetoothDevice? = null

    private val thread = HandlerThread("hid-send", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)
    private val lock = Any()

    private var mods = 0
    private val keys = ArrayList<Int>()
    private var btns = 0
    private var lastBtns = 0
    private var fx = 0f
    private var fy = 0f
    private var fw = 0f
    private var mousePending = false
    @Volatile private var lastMouseAt = 0L

    private val descriptor = intArrayOf(
        // Klavye (ID 1)
        0x05, 0x01, 0x09, 0x06, 0xA1, 0x01, 0x85, 0x01,
        0x05, 0x07, 0x19, 0xE0, 0x29, 0xE7, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x08, 0x81, 0x02,
        0x95, 0x01, 0x75, 0x08, 0x81, 0x01,
        0x95, 0x06, 0x75, 0x08, 0x15, 0x00, 0x25, 0x65, 0x05, 0x07, 0x19, 0x00, 0x29, 0x65, 0x81, 0x00,
        0xC0,
        // Fare (ID 2): 3 tuş, X/Y 16 bit (-2047..2047), tekerlek 8 bit
        0x05, 0x01, 0x09, 0x02, 0xA1, 0x01, 0x85, 0x02, 0x09, 0x01, 0xA1, 0x00,
        0x05, 0x09, 0x19, 0x01, 0x29, 0x03, 0x15, 0x00, 0x25, 0x01, 0x95, 0x03, 0x75, 0x01, 0x81, 0x02,
        0x95, 0x01, 0x75, 0x05, 0x81, 0x03,
        0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x16, 0x01, 0xF8, 0x26, 0xFF, 0x07, 0x75, 0x10, 0x95, 0x02, 0x81, 0x06,
        0x09, 0x38, 0x15, 0x81, 0x25, 0x7F, 0x75, 0x08, 0x95, 0x01, 0x81, 0x06,
        0xC0, 0xC0
    ).map { it.toByte() }.toByteArray()

    private val cb = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(d: BluetoothDevice?, registered: Boolean) {
            log(if (registered) "Hazır: karşı cihazdan eşleştir veya Bağlan'a bas" else "Kayıt yok")
        }
        override fun onConnectionStateChanged(d: BluetoothDevice, state: Int) {
            if (state == BluetoothProfile.STATE_CONNECTED) { host = d; log("Bağlı: ${d.name ?: d.address}") }
            else if (state == BluetoothProfile.STATE_DISCONNECTED) { host = null; log("Bağlantı yok") }
        }
        override fun onGetReport(device: BluetoothDevice?, type: Byte, id: Byte, bufferSize: Int) {
            val h = hid
            val d = device
            if (h == null || d == null) return
            when (id.toInt()) {
                1 -> h.replyReport(d, type, id, ByteArray(8))
                2 -> h.replyReport(d, type, id, ByteArray(6))
                else -> h.reportError(d, BluetoothHidDevice.ERROR_RSP_UNSUPPORTED_REQ)
            }
        }
    }

    private val listener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            val h = proxy as BluetoothHidDevice
            hid = h
            val sdp = BluetoothHidDeviceAppSdpSettings(
                "Tablet Klavye", "Klavye + Touchpad", "TabletKlavye",
                BluetoothHidDevice.SUBCLASS1_COMBO, descriptor
            )
            h.registerApp(sdp, null, null, Executors.newSingleThreadExecutor(), cb)
        }
        override fun onServiceDisconnected(profile: Int) { hid = null }
    }

    fun start() {
        if (!adapter.getProfileProxy(ctx, listener, BluetoothProfile.HID_DEVICE))
            log("Bu cihaz Bluetooth HID desteklemiyor")
    }
    fun stop() {
        handler.removeCallbacksAndMessages(null)
        thread.quitSafely()
        hid?.let { it.unregisterApp(); adapter.closeProfileProxy(BluetoothProfile.HID_DEVICE, it) }
    }
    fun bonded(): List<BluetoothDevice> = adapter.bondedDevices.toList()
    fun connect(d: BluetoothDevice) { hid?.connect(d) }
    fun rename(n: String) { adapter.name = n }

    // ---------- Klavye ----------
    private fun sendKb() {
        handler.post {
            val d = host
            val h = hid
            if (d != null && h != null) {
                val rep = ByteArray(8)
                synchronized(lock) {
                    rep[0] = mods.toByte()
                    for (i in 0 until minOf(6, keys.size)) rep[2 + i] = keys[i].toByte()
                }
                h.sendReport(d, 1, rep)
            }
        }
    }
    fun key(usage: Int, down: Boolean) {
        synchronized(lock) {
            if (down) {
                if (!keys.contains(usage)) keys.add(usage)
            } else {
                keys.removeAll { it == usage }
            }
            Unit
        }
        sendKb()
    }
    fun mod(bit: Int, down: Boolean) {
        synchronized(lock) { mods = if (down) mods or (1 shl bit) else mods and (1 shl bit).inv() }
        sendKb()
    }
    fun releaseAll() {
        synchronized(lock) { mods = 0; keys.clear(); btns = 0 }
        sendKb()
        scheduleMouse(true)
    }

    // ---------- Fare ----------
    private val mouseFlush = Runnable {
        val d = host
        val h = hid
        var ix = 0
        var iy = 0
        var iw = 0
        var b = 0
        var more = false
        synchronized(lock) {
            mousePending = false
            ix = fx.toInt().coerceIn(-2047, 2047)
            iy = fy.toInt().coerceIn(-2047, 2047)
            iw = fw.toInt().coerceIn(-127, 127)
            fx -= ix; fy -= iy; fw -= iw
            b = btns
            more = abs(fx) >= 1f || abs(fy) >= 1f || abs(fw) >= 1f
        }
        lastMouseAt = SystemClock.uptimeMillis()
        if (d != null && h != null && (ix != 0 || iy != 0 || iw != 0 || b != lastBtns)) {
            h.sendReport(
                d, 2,
                byteArrayOf(
                    b.toByte(),
                    (ix and 0xFF).toByte(), ((ix shr 8) and 0xFF).toByte(),
                    (iy and 0xFF).toByte(), ((iy shr 8) and 0xFF).toByte(),
                    iw.toByte()
                )
            )
            lastBtns = b
        }
        if (more) scheduleMouse(false)
    }

    private fun scheduleMouse(edge: Boolean) {
        synchronized(lock) {
            if (mousePending) {
                if (!edge) return
                handler.removeCallbacks(mouseFlush)
            }
            mousePending = true
        }
        val now = SystemClock.uptimeMillis()
        val at = if (edge) now else maxOf(now, lastMouseAt + MOUSE_GAP)
        handler.postAtTime(mouseFlush, at)
    }

    fun move(dx: Float, dy: Float) { synchronized(lock) { fx += dx; fy += dy }; scheduleMouse(false) }
    fun scroll(w: Float) { synchronized(lock) { fw += w }; scheduleMouse(false) }
    fun mouseButton(mask: Int, down: Boolean) {
        synchronized(lock) { btns = if (down) btns or mask else btns and mask.inv() }
        scheduleMouse(true)
    }
    fun click(mask: Int) {
        mouseButton(mask, true)
        handler.postDelayed({ mouseButton(mask, false) }, 30)
    }
}

class TouchPad(c: Context, private val hid: Hid) : View(c) {
    var sens = 2.0f
    var tapClick = true      // dokununca tık (oyun modunda kapalı)
    var accel = true         // imleç hızlanması (oyun modunda kapalı)
    private val SCROLL_GAIN = 0.08f   // kaydırma yönü ters gelirse eksi yap: -0.08f
    private val ACCEL_K = 1.0f        // hızlanma şiddeti (yüksek = hızlı harekette daha çok hızlanır)
    private val dens = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private var lx = 0f
    private var ly = 0f
    private var lastT = 0L
    private var downT = 0L
    private var moved = 0f
    private var maxPtr = 0
    private var lastTapUp = 0L
    private var drag = false

    override fun onDraw(cv: Canvas) {
        p.style = Paint.Style.FILL
        p.color = 0xFF1B222B.toInt()
        cv.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), 24f, 24f, p)
        p.color = 0xFF3A4654.toInt()
        p.textSize = 16f * dens
        p.textAlign = Paint.Align.CENTER
        cv.drawText("Touchpad", width / 2f, height / 2f, p)
    }

    private fun cx(e: MotionEvent): Float { var s = 0f; for (i in 0 until e.pointerCount) s += e.getX(i); return s / e.pointerCount }
    private fun cy(e: MotionEvent): Float { var s = 0f; for (i in 0 until e.pointerCount) s += e.getY(i); return s / e.pointerCount }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val now = SystemClock.uptimeMillis()
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                requestUnbufferedDispatch(e)
                downT = now; moved = 0f; maxPtr = 1; lx = e.x; ly = e.y; lastT = e.eventTime
                if (tapClick && now - lastTapUp < 200) { drag = true; hid.mouseButton(1, true) }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                maxPtr = maxOf(maxPtr, e.pointerCount)
                lx = cx(e); ly = cy(e); lastT = e.eventTime
            }
            MotionEvent.ACTION_MOVE -> {
                val nx = cx(e)
                val ny = cy(e)
                val dx = (nx - lx) / dens
                val dy = (ny - ly) / dens
                val dt = (e.eventTime - lastT).coerceAtLeast(1L).toFloat()
                lx = nx; ly = ny; lastT = e.eventTime
                val sp = hypot(dx, dy)
                moved += sp
                if (e.pointerCount == 2) {
                    hid.scroll(dy * SCROLL_GAIN)
                } else if (e.pointerCount == 1) {
                    val speed = sp / dt   // dp / ms
                    val g = if (accel) sens * (1f + (speed * ACCEL_K).coerceAtMost(1.5f)) else sens * 1.6f
                    hid.move(dx * g, dy * g)
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                var sx = 0f
                var sy = 0f
                var n = 0
                for (i in 0 until e.pointerCount) if (i != e.actionIndex) { sx += e.getX(i); sy += e.getY(i); n++ }
                if (n > 0) { lx = sx / n; ly = sy / n }
                lastT = e.eventTime
            }
            MotionEvent.ACTION_UP -> {
                if (drag) {
                    hid.mouseButton(1, false); drag = false; lastTapUp = 0L
                } else if (tapClick && now - downT < 220 && moved < 8f) {
                    if (maxPtr >= 2) hid.click(2) else { hid.click(1); lastTapUp = now }
                }
            }
            MotionEvent.ACTION_CANCEL -> if (drag) { hid.mouseButton(1, false); drag = false }
        }
        return true
    }
}

class K(val label: String, val code: Int, val w: Float = 1f, val mod: Boolean = false, val tr: String? = null)

class MainActivity : Activity() {
    private lateinit var hid: Hid
    private lateinit var pad: TouchPad
    private lateinit var status: TextView
    private lateinit var kb: LinearLayout
    private lateinit var prefs: SharedPreferences
    private var gameBtn: Button? = null
    private val views = HashMap<K, Button>()
    private val latched = HashSet<K>()
    private val downAt = HashMap<K, Long>()
    private val NORMAL = 0xFF2B3440.toInt()
    private val ACTIVE = 0xFF3DDC84.toInt()
    private var trLabels = false
    private var game = false
    private val MP = ViewGroup.LayoutParams.MATCH_PARENT
    private val WC = ViewGroup.LayoutParams.WRAP_CONTENT

    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()

    private fun k(l: String, c: Int, w: Float = 1f, tr: String? = null) = K(l, c, w, false, tr)
    private fun m(l: String, bit: Int, w: Float = 1f) = K(l, bit, w, true)
    private fun letters(s: String) = s.map { k(it.toString(), 0x04 + (it - 'a'), 1f, if (it == 'i') "ı" else null) }
    private fun nums() = "1234567890".map { k(it.toString(), if (it == '0') 0x27 else 0x1E + (it - '1')) }

    private fun layout(): List<Pair<Float, List<K>>> = listOf(
        0.7f to (listOf(k("Esc", 0x29, 1.5f)) + (1..12).map { k("F$it", 0x3A + it - 1) } + listOf(k("Del", 0x4C, 1.5f))),
        1f to (listOf(k("`", 0x35, 1f, "\"")) + nums() + listOf(k("-", 0x2D, 1f, "*"), k("=", 0x2E, 1f, "-"), k("⌫", 0x2A, 2f))),
        1f to (listOf(k("Tab", 0x2B, 1.5f)) + letters("qwertyuiop") +
                listOf(k("[", 0x2F, 1f, "ğ"), k("]", 0x30, 1f, "ü"), k("\\", 0x31, 1.5f, ","))),
        1f to (listOf(k("Caps", 0x39, 1.8f)) + letters("asdfghjkl") +
                listOf(k(";", 0x33, 1f, "ş"), k("'", 0x34, 1f, "i"), k("Enter", 0x28, 2.2f))),
        1f to (listOf(m("Shift", 1, 2.5f)) + letters("zxcvbnm") +
                listOf(k(",", 0x36, 1f, "ö"), k(".", 0x37, 1f, "ç"), k("/", 0x38, 1f, "."), m("Shift", 5, 2.5f))),
        1f to listOf(m("Ctrl", 0, 1.3f), m("Win", 3, 1.3f), m("Alt", 2, 1.3f), k("Space", 0x2C, 4.5f),
                m("AltGr", 6, 1.3f), m("Ctrl", 4, 1.3f), k("←", 0x50), k("↑", 0x52), k("↓", 0x51), k("→", 0x4F))
    )

    private fun paint(k: K, on: Boolean) { views[k]?.setBackgroundColor(if (on) ACTIVE else NORMAL) }

    private fun onKey(k: K, down: Boolean) {
        if (k.mod) {
            if (game) {
                // Oyun modu: normal basılı tutma
                hid.mod(k.code, down); paint(k, down)
                return
            }
            if (down) {
                downAt[k] = SystemClock.uptimeMillis()
                if (k in latched) {
                    latched.remove(k); hid.mod(k.code, false); paint(k, false); downAt.remove(k)
                } else { hid.mod(k.code, true); paint(k, true) }
            } else {
                val t = downAt.remove(k) ?: return
                if (SystemClock.uptimeMillis() - t < 350) latched.add(k)
                else { hid.mod(k.code, false); paint(k, false) }
            }
        } else {
            if (down) { hid.key(k.code, true); paint(k, true) }
            else {
                hid.key(k.code, false); paint(k, false)
                if (latched.isNotEmpty()) {
                    for (x in latched) { hid.mod(x.code, false); paint(x, false) }
                    latched.clear()
                }
            }
        }
    }

    private fun applyGame() {
        pad.tapClick = !game
        pad.accel = !game
        if (game) {
            for (x in latched) { hid.mod(x.code, false); paint(x, false) }
            latched.clear()
        }
        gameBtn?.text = if (game) "Oyun: Açık" else "Oyun: Kapalı"
        gameBtn?.setTextColor(if (game) ACTIVE else Color.BLACK)
    }

    private fun relabel() {
        for ((k, b) in views) b.text = if (trLabels) (k.tr ?: k.label) else k.label
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun makeKey(k: K): Button {
        val b = Button(this)
        b.text = k.label; b.textSize = 13f; b.isAllCaps = false
        b.setPadding(0, 0, 0, 0)
        b.minWidth = 0; b.minHeight = 0; b.minimumWidth = 0; b.minimumHeight = 0
        b.setTextColor(Color.WHITE); b.setBackgroundColor(NORMAL)
        b.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP); onKey(k, true) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> onKey(k, false)
            }
            true
        }
        return b
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = getSharedPreferences("cfg", Context.MODE_PRIVATE)
        trLabels = prefs.getBoolean("tr", false)
        game = prefs.getBoolean("game", false)

        status = TextView(this).apply { setTextColor(0xFFAAAAAA.toInt()); textSize = 12f; gravity = Gravity.CENTER }
        hid = Hid(this) { s -> runOnUiThread { status.text = s } }
        pad = TouchPad(this, hid).apply { sens = prefs.getFloat("sens", 2.0f) }

        // Klavye
        kb = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for ((rw, rowKeys) in layout()) {
            val row = LinearLayout(this)
            for (key in rowKeys) {
                val v = makeKey(key)
                views[key] = v
                row.addView(v, LinearLayout.LayoutParams(0, MP, key.w).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
            }
            kb.addView(row, LinearLayout.LayoutParams(MP, 0, rw))
        }
        relabel()

        // Sağ taraf: touchpad + büyük Sol / küçük Orta / büyük Sağ tık
        val padCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        padCol.addView(pad, LinearLayout.LayoutParams(MP, 0, 1f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) })
        val btnRow = LinearLayout(this)
        fun mb(t: String, mask: Int, w: Float) {
            val bt = Button(this)
            bt.text = t; bt.isAllCaps = false; bt.setTextColor(Color.WHITE); bt.setBackgroundColor(NORMAL)
            bt.setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP); hid.mouseButton(mask, true); bt.setBackgroundColor(ACTIVE) }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { hid.mouseButton(mask, false); bt.setBackgroundColor(NORMAL) }
                }
                true
            }
            btnRow.addView(bt, LinearLayout.LayoutParams(0, MP, w).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) })
        }
        mb("SOL", 1, 2f); mb("Orta", 4, 0.8f); mb("SAĞ", 2, 2f)
        padCol.addView(btnRow, LinearLayout.LayoutParams(MP, dp(96)))

        // Üst çubuk
        val bar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(0xFF0F1318.toInt()) }
        fun tb(t: String, f: (Button) -> Unit): Button {
            val bt = Button(this)
            bt.text = t; bt.textSize = 11f; bt.isAllCaps = false
            bt.minHeight = 0; bt.minimumHeight = 0; bt.minWidth = 0; bt.minimumWidth = 0
            bt.setOnClickListener { f(bt) }
            bar.addView(bt)
            return bt
        }
        fun setSens(v: Float) {
            pad.sens = v.coerceIn(0.5f, 6f)
            prefs.edit().putFloat("sens", pad.sens).apply()
            Toast.makeText(this, "Hız: ${"%.2f".format(pad.sens)}", Toast.LENGTH_SHORT).show()
        }
        tb("Bağlan") { pick() }
        gameBtn = tb("Oyun: Kapalı") {
            game = !game
            prefs.edit().putBoolean("game", game).apply()
            applyGame()
        }
        tb("Tam pad") { bt ->
            val hide = kb.visibility == View.VISIBLE
            kb.visibility = if (hide) View.GONE else View.VISIBLE
            bt.text = if (hide) "Klavye" else "Tam pad"
        }
        tb("Hız −") { setSens(pad.sens - 0.25f) }
        tb("Hız +") { setSens(pad.sens + 0.25f) }
        tb("TR") {
            trLabels = !trLabels
            prefs.edit().putBoolean("tr", trLabels).apply()
            relabel()
        }
        bar.addView(status, LinearLayout.LayoutParams(0, WC, 1f))

        val main = LinearLayout(this)
        main.addView(kb, LinearLayout.LayoutParams(0, MP, 1.8f))
        main.addView(padCol, LinearLayout.LayoutParams(0, MP, 1f))

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(0xFF0F1318.toInt()) }
        root.addView(bar, LinearLayout.LayoutParams(MP, WC))
        root.addView(main, LinearLayout.LayoutParams(MP, 0, 1f))
        setContentView(root)

        applyGame()

        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE), 1)
        } else hid.start()
    }

    override fun onRequestPermissionsResult(rc: Int, p: Array<out String>, g: IntArray) {
        if (g.isNotEmpty() && g.all { it == PackageManager.PERMISSION_GRANTED }) hid.start()
        else status.text = "Bluetooth izni gerekli"
    }

    private fun pick() {
        val d = hid.bonded()
        AlertDialog.Builder(this).setTitle("Eşleşmiş cihaza bağlan")
            .setItems(d.map { it.name ?: it.address }.toTypedArray()) { _, i -> hid.connect(d[i]) }
            .setPositiveButton("Görünür yap") { _, _ ->
                startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                    .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300))
            }
            .setNeutralButton("Adı: Tablet Klavye") { _, _ -> hid.rename("Tablet Klavye") }
            .show()
    }

    @Suppress("DEPRECATION")
    override fun onResume() {
        super.onResume()
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
    }

    override fun onPause() {
        hid.releaseAll()
        for (x in latched) paint(x, false)
        latched.clear()
        super.onPause()
    }

    override fun onDestroy() { hid.stop(); super.onDestroy() }
}
