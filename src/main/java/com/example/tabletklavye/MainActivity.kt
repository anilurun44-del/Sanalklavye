package com.example.tabletklavye

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import android.content.pm.PackageManager
import android.os.IBinder
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper

const val NET_PORT = 47474

/** Alıcının PIN'i. Gönderici her pakete bu PIN'i ekler. */
object Pin {
    fun get(ctx: Context): String {
        val p = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)
        var v = p.getString("pin", "") ?: ""
        if (v.isEmpty()) {
            v = (1000 + java.util.Random().nextInt(9000)).toString()
            p.edit().putString("pin", v).apply()
        }
        return v
    }
    fun renew(ctx: Context): String {
        ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE).edit().remove("pin").apply()
        return get(ctx)
    }
}

/** Wi-Fi'nin güç tasarrufuna girip gecikme yapmasını engeller. */
@Suppress("DEPRECATION")
fun wifiLock(ctx: Context): WifiManager.WifiLock? {
    return try {
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        val l = wm.createWifiLock(mode, "tabletklavye")
        l.setReferenceCounted(false)
        l.acquire()
        l
    } catch (e: Exception) {
        null
    }
}


/** HID kullanım kodunu Android tuş koduna çevirir. */
fun androidKey(hid: Int): Int = when (hid) {
    in 0x04..0x1D -> KeyEvent.KEYCODE_A + (hid - 0x04)
    in 0x1E..0x26 -> KeyEvent.KEYCODE_1 + (hid - 0x1E)
    0x27 -> KeyEvent.KEYCODE_0
    0x28 -> KeyEvent.KEYCODE_ENTER
    0x29 -> KeyEvent.KEYCODE_ESCAPE
    0x2A -> KeyEvent.KEYCODE_DEL
    0x2B -> KeyEvent.KEYCODE_TAB
    0x2C -> KeyEvent.KEYCODE_SPACE
    0x2D -> KeyEvent.KEYCODE_MINUS
    0x2E -> KeyEvent.KEYCODE_EQUALS
    0x2F -> KeyEvent.KEYCODE_LEFT_BRACKET
    0x30 -> KeyEvent.KEYCODE_RIGHT_BRACKET
    0x31 -> KeyEvent.KEYCODE_BACKSLASH
    0x33 -> KeyEvent.KEYCODE_SEMICOLON
    0x34 -> KeyEvent.KEYCODE_APOSTROPHE
    0x35 -> KeyEvent.KEYCODE_GRAVE
    0x36 -> KeyEvent.KEYCODE_COMMA
    0x37 -> KeyEvent.KEYCODE_PERIOD
    0x38 -> KeyEvent.KEYCODE_SLASH
    0x39 -> KeyEvent.KEYCODE_CAPS_LOCK
    in 0x3A..0x45 -> KeyEvent.KEYCODE_F1 + (hid - 0x3A)
    0x4C -> KeyEvent.KEYCODE_FORWARD_DEL
    0x4F -> KeyEvent.KEYCODE_DPAD_RIGHT
    0x50 -> KeyEvent.KEYCODE_DPAD_LEFT
    0x51 -> KeyEvent.KEYCODE_DPAD_DOWN
    0x52 -> KeyEvent.KEYCODE_DPAD_UP
    else -> 0
}

/** Değiştirici tuş bitini (Ctrl=0, Shift=1, Alt=2, Win=3, ...) Android tuş koduna çevirir. */
fun modKeyCode(bit: Int): Int = when (bit) {
    0 -> KeyEvent.KEYCODE_CTRL_LEFT
    1 -> KeyEvent.KEYCODE_SHIFT_LEFT
    2 -> KeyEvent.KEYCODE_ALT_LEFT
    3 -> KeyEvent.KEYCODE_META_LEFT
    4 -> KeyEvent.KEYCODE_CTRL_RIGHT
    5 -> KeyEvent.KEYCODE_SHIFT_RIGHT
    6 -> KeyEvent.KEYCODE_ALT_RIGHT
    else -> 0
}

/** Shizuku (shell yetkisi) ile gerçek fare / klavye olayı üretir. */
object Inj {
    @Volatile var ready = false
    @Volatile var err = ""
    private var im: Any? = null
    private var meth: java.lang.reflect.Method? = null
    private var extra = false
    private var meta = 0
    private var state = 0
    private var downT = 0L
    private var scrollAcc = 0f
    private var relAccX = 0f
    private var relAccY = 0f
    private const val SRC_REL = 0x00020004

    @Synchronized
    fun init(): Boolean {
        ready = false
        try {
            if (!Shizuku.pingBinder()) { err = "Shizuku çalışmıyor"; return false }
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) { err = "Shizuku izni yok"; return false }
            try { HiddenApiBypass.addHiddenApiExemptions("") } catch (t: Throwable) { }
            val b = SystemServiceHelper.getSystemService("input")
            if (b == null) { err = "input servisi yok"; return false }
            val stub = Class.forName("android.hardware.input.IInputManager\$Stub")
            val asI = stub.getMethod("asInterface", IBinder::class.java)
            im = asI.invoke(null, ShizukuBinderWrapper(b))
            val iface = Class.forName("android.hardware.input.IInputManager")
            var m: java.lang.reflect.Method? = null
            for (c in iface.methods) {
                if (c.name == "injectInputEvent" && c.parameterTypes.size == 2) { m = c; extra = false }
            }
            if (m == null) {
                for (c in iface.methods) {
                    if (c.name == "injectInputEvent" && c.parameterTypes.size == 3) { m = c; extra = true }
                }
            }
            if (m == null) { err = "injectInputEvent bulunamadı"; return false }
            meth = m
            downT = SystemClock.uptimeMillis()
            ready = true
            err = ""
            return true
        } catch (t: Throwable) {
            err = t.javaClass.simpleName + ": " + (t.message ?: "")
            return false
        }
    }

    private fun inject(ev: InputEvent): Boolean {
        val m = meth ?: return false
        return try {
            val r = if (extra) m.invoke(im, ev, 0, -1) else m.invoke(im, ev, 0)
            val ok = if (r is Boolean) r else true
            if (!ok) err = "olay reddedildi"
            ok
        } catch (t: Throwable) {
            ready = false
            err = "enjeksiyon hatası: " + t.javaClass.simpleName
            false
        }
    }

    /** Oyun kolu tuşu (SOURCE_GAMEPAD) gönderir. */
    @Synchronized
    fun padKey(code: Int, down: Boolean) {
        val now = SystemClock.uptimeMillis()
        val ev = KeyEvent(
            now, now, if (down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP,
            code, 0, meta, -1, 0, 0, InputDevice.SOURCE_GAMEPAD
        )
        inject(ev)
    }

    private fun metaFor(code: Int): Int = when (code) {
        KeyEvent.KEYCODE_SHIFT_LEFT -> KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        KeyEvent.KEYCODE_SHIFT_RIGHT -> KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_RIGHT_ON
        KeyEvent.KEYCODE_CTRL_LEFT -> KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        KeyEvent.KEYCODE_CTRL_RIGHT -> KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_RIGHT_ON
        KeyEvent.KEYCODE_ALT_LEFT -> KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        KeyEvent.KEYCODE_ALT_RIGHT -> KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON
        KeyEvent.KEYCODE_META_LEFT -> KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON
        KeyEvent.KEYCODE_META_RIGHT -> KeyEvent.META_META_ON or KeyEvent.META_META_RIGHT_ON
        else -> 0
    }

    @Synchronized
    fun key(code: Int, down: Boolean) {
        if (code == 0) return
        val mf = metaFor(code)
        meta = if (down) meta or mf else meta and mf.inv()
        val now = SystemClock.uptimeMillis()
        val ev = KeyEvent(
            now, now, if (down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP,
            code, 0, meta, -1, 0, 0, InputDevice.SOURCE_KEYBOARD
        )
        inject(ev)
    }

    private fun motion(
        action: Int, src: Int, x: Float, y: Float, rx: Float, ry: Float,
        scroll: Float, buttons: Int, actionBtn: Int
    ) {
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) downT = now
        val pp = MotionEvent.PointerProperties()
        pp.id = 0
        pp.toolType = MotionEvent.TOOL_TYPE_MOUSE
        val pc = MotionEvent.PointerCoords()
        pc.x = x
        pc.y = y
        pc.pressure = if (buttons != 0) 1f else 0f
        pc.size = 1f
        if (src == SRC_REL) {
            pc.setAxisValue(MotionEvent.AXIS_RELATIVE_X, rx)
            pc.setAxisValue(MotionEvent.AXIS_RELATIVE_Y, ry)
        }
        if (scroll != 0f) pc.setAxisValue(MotionEvent.AXIS_VSCROLL, scroll)
        val ev = MotionEvent.obtain(
            downT, now, action, 1, arrayOf(pp), arrayOf(pc),
            meta, buttons, 1f, 1f, 0, 0, src, 0
        )
        if (actionBtn != 0) {
            try {
                MotionEvent::class.java.getMethod("setActionButton", Int::class.javaPrimitiveType).invoke(ev, actionBtn)
            } catch (t: Throwable) { }
        }
        try { inject(ev) } finally { ev.recycle() }
    }

    /** Göreli fare hareketi (oyun modu). Birimler piksel. */
    @Synchronized
    fun relMove(dx: Float, dy: Float) {
        relAccX += dx
        relAccY += dy
        val ix = relAccX.toInt()
        val iy = relAccY.toInt()
        if (ix == 0 && iy == 0) return
        relAccX -= ix
        relAccY -= iy
        motion(MotionEvent.ACTION_MOVE, SRC_REL, ix.toFloat(), iy.toFloat(), ix.toFloat(), iy.toFloat(), 0f, state, 0)
    }

    /** Mutlak imleç konumu (masaüstü modu). */
    @Synchronized
    fun absMove(x: Float, y: Float) {
        val act = if (state != 0) MotionEvent.ACTION_MOVE else MotionEvent.ACTION_HOVER_MOVE
        motion(act, InputDevice.SOURCE_MOUSE, x, y, 0f, 0f, 0f, state, 0)
    }

    @Synchronized
    fun button(mask: Int, down: Boolean, x: Float, y: Float, rel: Boolean) {
        val src = if (rel) SRC_REL else InputDevice.SOURCE_MOUSE
        val px = if (rel) 0f else x
        val py = if (rel) 0f else y
        if (down) {
            val first = state == 0
            state = state or mask
            if (first) motion(MotionEvent.ACTION_DOWN, src, px, py, 0f, 0f, 0f, state, 0)
            motion(MotionEvent.ACTION_BUTTON_PRESS, src, px, py, 0f, 0f, 0f, state, mask)
        } else {
            if ((state and mask) == 0) return
            state = state and mask.inv()
            motion(MotionEvent.ACTION_BUTTON_RELEASE, src, px, py, 0f, 0f, 0f, state, mask)
            if (state == 0) motion(MotionEvent.ACTION_UP, src, px, py, 0f, 0f, 0f, 0, 0)
        }
    }

    @Synchronized
    fun scroll(v: Float, x: Float, y: Float, rel: Boolean) {
        scrollAcc += v
        if (abs(scrollAcc) < 0.3f) return
        val s = scrollAcc.coerceIn(-5f, 5f)
        scrollAcc = 0f
        val src = if (rel) SRC_REL else InputDevice.SOURCE_MOUSE
        motion(MotionEvent.ACTION_SCROLL, src, if (rel) 0f else x, if (rel) 0f else y, 0f, 0f, s, state, 0)
    }

    fun test(): String {
        if (!init()) return "Başarısız: " + err
        val now = SystemClock.uptimeMillis()
        val a = inject(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, 0, 0, -1, 0, 0, InputDevice.SOURCE_KEYBOARD))
        val b = inject(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SHIFT_LEFT, 0, 0, -1, 0, 0, InputDevice.SOURCE_KEYBOARD))
        return if (a && b) "Tamam: olaylar enjekte edildi" else "Başarısız: " + err
    }
}

// ====================================================================
//  GÖNDERİCİ TARAFI: UDP ile alıcıya komut yollar
// ====================================================================
class Net(private val onStatus: (String) -> Unit) {
    private val thread = HandlerThread("net-send", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val h = Handler(thread.looper)
    private val lock = Any()
    @Volatile private var sock: DatagramSocket? = null
    @Volatile private var addr: InetAddress? = null
    @Volatile private var pin = ""
    @Volatile private var lastAck = 0L
    @Volatile private var alive = true
    private var lastShown = ""
    private var seq = (System.nanoTime() and 0xFFFFFFL).toInt()
    private var mx = 0f
    private var my = 0f
    private var ms = 0f
    private var movePending = false
    @Volatile private var lastMoveAt = 0L
    private val GAP = 8L   // hareket paketleri arası en az ms (8 = saniyede ~125 paket)

    private val flush = Runnable { flushMove() }

    private val hb = object : Runnable {
        override fun run() {
            if (!alive) return
            rawSend("H")
            val ok = SystemClock.uptimeMillis() - lastAck < 3500
            val text = if (addr == null) "IP gir" else if (ok) "Bağlı" else "Alıcı yok / PIN?"
            if (text != lastShown) { lastShown = text; onStatus(text) }
            h.postDelayed(this, 1000)
        }
    }

    init {
        Thread {
            try {
                val s = DatagramSocket()
                sock = s
                val buf = ByteArray(64)
                val p = DatagramPacket(buf, buf.size)
                while (alive) {
                    p.length = buf.size
                    s.receive(p)
                    if (p.length >= 1 && buf[0].toInt() == 65) lastAck = SystemClock.uptimeMillis()
                }
            } catch (e: Exception) { }
        }.apply { isDaemon = true; start() }
        h.post(hb)
    }

    fun setTarget(ip: String, p: String) {
        pin = p
        h.post {
            addr = try { InetAddress.getByName(ip.trim()) } catch (e: Exception) { null }
            lastAck = 0L
            rawSend("H")
        }
    }

    // Sadece ağ iş parçacığında çağrılır
    private fun rawSend(payload: String) {
        val a = addr
        val s = sock
        if (a == null || s == null) return
        try {
            val b = (pin + "|" + payload).toByteArray(Charsets.UTF_8)
            s.send(DatagramPacket(b, b.size, a, NET_PORT))
        } catch (e: Exception) { }
    }

    private fun flushMove() {
        var ix = 0
        var iy = 0
        var iss = 0
        synchronized(lock) {
            movePending = false
            ix = (mx * 10f).roundToInt()
            iy = (my * 10f).roundToInt()
            iss = (ms * 10f).roundToInt()
            mx -= ix / 10f
            my -= iy / 10f
            ms -= iss / 10f
        }
        lastMoveAt = SystemClock.uptimeMillis()
        if (ix != 0 || iy != 0) rawSend("M $ix $iy")
        if (iss != 0) rawSend("S $iss")
    }

    private fun schedule() {
        synchronized(lock) {
            if (movePending) return
            movePending = true
        }
        val now = SystemClock.uptimeMillis()
        h.postAtTime(flush, maxOf(now, lastMoveAt + GAP))
    }

    fun move(dx: Float, dy: Float) { synchronized(lock) { mx += dx; my += dy }; schedule() }
    fun scroll(d: Float) { synchronized(lock) { ms += d }; schedule() }

    /** Önemli paket (tık, yazı, tuş): iki kez yollanır, alıcı tekrarını eler. */
    fun critical(body: String) {
        val q = synchronized(lock) { "#" + (seq++) + " " + body }
        h.post { flushMove(); rawSend(q) }
        h.postDelayed({ rawSend(q) }, 12)
    }

    fun key(code: Int, down: Boolean) = critical("K $code ${if (down) 1 else 0}")

    fun padKey(code: Int, down: Boolean) = critical("G $code ${if (down) 1 else 0}")

    fun mouse(mask: Int, down: Boolean) = critical("B $mask ${if (down) 1 else 0}")

    fun click(mask: Int) {
        mouse(mask, true)
        h.postDelayed({ mouse(mask, false) }, 30)
    }

    fun stop() {
        alive = false
        h.removeCallbacksAndMessages(null)
        try { sock?.close() } catch (e: Exception) { }
        thread.quitSafely()
    }
}

class TouchPad(c: Context, private val net: Net) : View(c) {
    var sens = 2.0f
    var tapClick = true
    var accel = true
    private val SCROLL_GAIN = 1.5f    // kaydırma yönü ters gelirse eksi yap: -1.5f
    private val ACCEL_K = 1.0f        // hızlanma şiddeti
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
                if (tapClick && now - lastTapUp < 200) { drag = true; net.mouse(1, true) }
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
                    net.scroll(dy * SCROLL_GAIN)
                } else if (e.pointerCount == 1) {
                    val speed = sp / dt
                    val g = if (accel) sens * (1f + (speed * ACCEL_K).coerceAtMost(1.5f)) else sens * 1.6f
                    net.move(dx * g, dy * g)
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
                    net.mouse(1, false); drag = false; lastTapUp = 0L
                } else if (tapClick && now - downT < 220 && moved < 8f) {
                    if (maxPtr >= 2) net.click(2) else { net.click(1); lastTapUp = now }
                }
            }
            MotionEvent.ACTION_CANCEL -> if (drag) { net.mouse(1, false); drag = false }
        }
        return true
    }
}

class K(val label: String, val code: Int, val w: Float = 1f, val mod: Boolean = false, val tr: String? = null)

// ====================================================================
//  ALICI TARAFI: imleci çizer, dokunma/kaydırma/yazı uygular
// ====================================================================
class CursorView(c: Context) : View(c) {
    @Volatile var cx = 0f
    @Volatile var cy = 0f
    private var placed = false

    // 0 = Windows, 1 = macOS, 2 = Linux
    @Volatile var style = 0
    @Volatile var scale = 1f
    @Volatile var hidden = false
    @Volatile var locked = false

    private val dens = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val winPath = Path()
    private val macPath = Path()
    private val linuxPath = Path()
    private var pressAt = 0L
    private var press = 0

    private val pressAnim = object : Runnable {
        override fun run() {
            val t = (SystemClock.uptimeMillis() - pressAt) / 280f
            if (t >= 1f) { press = 0; invalidate(); return }
            invalidate()
            postOnAnimation(this)
        }
    }

    init {
        val d = dens
        winPath.moveTo(0f, 0f)
        winPath.lineTo(0f, 24f * d)
        winPath.lineTo(6f * d, 18.5f * d)
        winPath.lineTo(11f * d, 29f * d)
        winPath.lineTo(15f * d, 27f * d)
        winPath.lineTo(10f * d, 17f * d)
        winPath.lineTo(18f * d, 17f * d)
        winPath.close()

        macPath.moveTo(0f, 0f)
        macPath.lineTo(0f, 25f * d)
        macPath.lineTo(5.8f * d, 19.5f * d)
        macPath.lineTo(10.6f * d, 30f * d)
        macPath.lineTo(14.8f * d, 28f * d)
        macPath.lineTo(10f * d, 17.8f * d)
        macPath.lineTo(18.5f * d, 17.8f * d)
        macPath.close()

        linuxPath.moveTo(0f, 0f)
        linuxPath.lineTo(0f, 26f * d)
        linuxPath.lineTo(5.5f * d, 21f * d)
        linuxPath.lineTo(9.5f * d, 31f * d)
        linuxPath.lineTo(13f * d, 29.5f * d)
        linuxPath.lineTo(9f * d, 19.5f * d)
        linuxPath.lineTo(16.5f * d, 19.5f * d)
        linuxPath.close()
    }

    /** Tıklama animasyonunu başlatır. */
    fun press() {
        pressAt = SystemClock.uptimeMillis()
        press = 1
        removeCallbacks(pressAnim)
        postOnAnimation(pressAnim)
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        if (!placed) { cx = w / 2f; cy = h / 2f; placed = true }
        cx = cx.coerceIn(0f, maxOf(0f, w - 1f))
        cy = cy.coerceIn(0f, maxOf(0f, h - 1f))
    }

    override fun onDraw(cv: Canvas) {
        val path = when (style) {
            1 -> macPath
            2 -> linuxPath
            else -> winPath
        }
        val s = scale.coerceIn(0.5f, 2.5f)
        val pressT = if (press > 0 && pressAt > 0L)
            ((SystemClock.uptimeMillis() - pressAt) / 280f).coerceIn(0f, 1f) else 1f
        val shrink = if (pressT < 1f) 1f - 0.18f * kotlin.math.sin(pressT * 3.1415927f) else 1f

        cv.save()
        cv.translate(cx, cy)
        cv.scale(s * shrink, s * shrink)
        if (style == 0) {
            fill.color = Color.WHITE
            edge.color = Color.BLACK
            edge.strokeWidth = 2.2f * dens / s
        } else {
            fill.color = Color.BLACK
            edge.color = Color.WHITE
            edge.strokeWidth = (if (style == 1) 2.4f else 2.0f) * dens / s
        }
        cv.drawPath(path, fill)
        cv.drawPath(path, edge)
        cv.restore()

        if (pressT < 1f) {
            val r = (8f + 24f * pressT) * dens * s
            ring.strokeWidth = 2.5f * dens
            ring.color = Color.argb((170 * (1f - pressT)).toInt(), 255, 255, 255)
            cv.drawCircle(cx, cy, r, ring)
            ring.color = Color.argb((130 * (1f - pressT)).toInt(), 61, 220, 132)
            cv.drawCircle(cx, cy, r * 0.62f, ring)
        }
    }
}

class AliciService : AccessibilityService() {
    companion object {
        @Volatile var running = false
        private val ACK = byteArrayOf(65)
    }

    private val main = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private lateinit var cursor: CursorView
    @Volatile private var sock: DatagramSocket? = null
    @Volatile private var alive = false
    private var wifi: WifiManager.WifiLock? = null
    private val recent = IntArray(32)
    private var recentI = 0
    private var scrollAcc = 0f
    private var scrollQueued = false
    private var scrollBusy = false
    private var downX = 0f
    private var downY = 0f
    private var downT = 0L

    private val dens: Float get() = resources.displayMetrics.density

    @Volatile private var injPref = false
    @Volatile private var relMode = false
    @Volatile private var lockPref = false
    @Volatile private var hidePref = false

    private fun useInj(): Boolean = injPref && Inj.ready

    private fun refreshCfg() {
        val sp = getSharedPreferences("cfg", Context.MODE_PRIVATE)
        injPref = sp.getBoolean("inj", false)
        relMode = sp.getBoolean("rel", false)
        lockPref = sp.getBoolean("clock", false)
        hidePref = sp.getBoolean("chide", false)
        val cstyle = sp.getInt("cstyle", 0)
        val csize = sp.getFloat("csize", 1f)
        if (injPref && !Inj.ready) Inj.init()
        val injOk = injPref && Inj.ready
        // İmleç sadece "gizle" veya "oyun kilidi" açıkken kaybolur.
        // Normal göreli modda imleç görünür kalır.
        val hide = hidePref || (injOk && lockPref)
        main.post {
            if (::cursor.isInitialized) {
                cursor.style = cstyle
                cursor.scale = csize
                cursor.hidden = hidePref
                cursor.locked = lockPref
                cursor.visibility = if (hide) View.INVISIBLE else View.VISIBLE
                cursor.invalidate()
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        running = true
        Pin.get(this)
        wifi = wifiLock(this)
        cursor = CursorView(this)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        // 1 = SHORT_EDGES (API 28), 3 = ALWAYS (API 30): çentik olsa da koordinatlar ekranla aynı kalsın
        if (Build.VERSION.SDK_INT >= 28) lp.layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30) 3 else 1
        try {
            val w = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm = w
            w.addView(cursor, lp)
        } catch (e: Exception) { }
        refreshCfg()
        startListener()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) { }
    override fun onInterrupt() { }

    override fun onUnbind(intent: Intent?): Boolean {
        stopAll()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        stopAll()
        super.onDestroy()
    }

    private fun stopAll() {
        alive = false
        running = false
        try { sock?.close() } catch (e: Exception) { }
        try { if (::cursor.isInitialized) wm?.removeView(cursor) } catch (e: Exception) { }
        wifi?.let { if (it.isHeld) it.release() }
        wifi = null
        main.removeCallbacksAndMessages(null)
    }

    private fun startListener() {
        alive = true
        Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            try {
                val s = DatagramSocket(null)
                s.reuseAddress = true
                s.bind(InetSocketAddress(NET_PORT))
                sock = s
                val buf = ByteArray(1024)
                val pkt = DatagramPacket(buf, buf.size)
                while (alive) {
                    pkt.length = buf.size
                    s.receive(pkt)
                    try { handle(String(buf, 0, pkt.length, Charsets.UTF_8), pkt) } catch (e: Exception) { }
                }
            } catch (e: Exception) { }
        }.apply { isDaemon = true; start() }
    }

    private fun handle(msg: String, pkt: DatagramPacket) {
        val bar = msg.indexOf('|')
        if (bar < 0 || msg.substring(0, bar) != Pin.get(this)) return
        var body = msg.substring(bar + 1)
        if (body.isEmpty()) return
        if (body[0] == '#') {
            val sp = body.indexOf(' ')
            if (sp < 0) return
            val id = body.substring(1, sp).toIntOrNull() ?: return
            for (r in recent) if (r == id) return
            recent[recentI] = id
            recentI = (recentI + 1) % recent.size
            body = body.substring(sp + 1)
            if (body.isEmpty()) return
        }
        when (body[0]) {
            'H' -> {
                val s = sock
                if (s != null) s.send(DatagramPacket(ACK, ACK.size, pkt.address, pkt.port))
                refreshCfg()
            }
            'M' -> {
                val p = body.split(' ')
                if (p.size >= 3) {
                    val dx = p[1].toInt() / 10f
                    val dy = p[2].toInt() / 10f
                    if (useInj() && lockPref) {
                        // Oyun kilidi: imleç gizli, sınırsız göreli hareket.
                        Inj.relMove(dx * dens, dy * dens)
                    } else if (useInj() && relMode) {
                        // Göreli mod: giriş göreli gider, ekrandaki imleç de hareket eder.
                        moveBy(dx, dy)
                        Inj.relMove(dx * dens, dy * dens)
                    } else {
                        moveBy(dx, dy)
                        if (useInj()) Inj.absMove(cursor.cx, cursor.cy)
                    }
                }
            }
            'S' -> {
                val p = body.split(' ')
                if (p.size >= 2) {
                    val v = p[1].toInt() / 10f
                    if (useInj()) {
                        Inj.scroll(v / 25f, cursor.cx, cursor.cy, lockPref)
                    } else {
                        val px = v * dens
                        main.post { bumpScroll(px) }
                    }
                }
            }
            'B' -> {
                val p = body.split(' ')
                if (p.size >= 3) {
                    val mask = p[1].toInt()
                    val down = p[2] == "1"
                    if (useInj()) {
                        Inj.button(mask, down, cursor.cx, cursor.cy, lockPref)
                        if (down) main.post { if (::cursor.isInitialized) cursor.press() }
                    } else {
                        main.post {
                            button(mask, down)
                            if (down) cursor.press()
                        }
                    }
                }
            }
            'K' -> {
                val p = body.split(' ')
                if (p.size >= 3 && useInj()) Inj.key(p[1].toInt(), p[2] == "1")
            }
            'G' -> {
                val p = body.split(' ')
                if (p.size >= 3 && useInj()) Inj.padKey(p[1].toInt(), p[2] == "1")
            }
            'T' -> {
                if (body.length >= 3 && !useInj()) {
                    val t = body.substring(2)
                    main.post { insertText(t) }
                }
            }
            'C' -> {
                if (body.length >= 3 && !useInj()) {
                    val c = body.substring(2)
                    main.post { command(c) }
                }
            }
        }
    }

    // ---------- İmleç ----------
    private fun sw(): Float = if (cursor.width > 0) cursor.width.toFloat() else resources.displayMetrics.widthPixels.toFloat()
    private fun sh(): Float = if (cursor.height > 0) cursor.height.toFloat() else resources.displayMetrics.heightPixels.toFloat()

    private fun moveBy(dx: Float, dy: Float) {
        val c = cursor
        c.cx = (c.cx + dx * dens).coerceIn(0f, maxOf(0f, sw() - 1f))
        c.cy = (c.cy + dy * dens).coerceIn(0f, maxOf(0f, sh() - 1f))
        c.postInvalidateOnAnimation()
    }

    // ---------- Dokunma / kaydırma ----------
    private fun gesture(p: Path, dur: Long): Boolean {
        return try {
            val g = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(p, 0L, dur.coerceAtLeast(1L)))
                .build()
            dispatchGesture(g, null, null)
        } catch (e: Exception) {
            false
        }
    }

    private fun tap(x: Float, y: Float, dur: Long) {
        val p = Path()
        p.moveTo(x, y)
        gesture(p, dur)
    }

    private fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, dur: Long) {
        val p = Path()
        p.moveTo(x1, y1)
        p.lineTo(x2, y2)
        gesture(p, dur)
    }

    private fun button(mask: Int, down: Boolean) {
        val c = cursor
        when (mask) {
            1 -> if (down) {
                downX = c.cx; downY = c.cy; downT = SystemClock.uptimeMillis()
            } else {
                val dur = SystemClock.uptimeMillis() - downT
                if (hypot(c.cx - downX, c.cy - downY) > 24f * dens) swipe(downX, downY, c.cx, c.cy, dur.coerceIn(120L, 1500L))
                else if (dur > 450L) tap(downX, downY, 700L)
                else tap(downX, downY, 45L)
            }
            2 -> if (down) tap(c.cx, c.cy, 700L)
            4 -> if (down) performGlobalAction(GLOBAL_ACTION_RECENTS)
        }
    }

    private val scrollFlush = object : Runnable {
        override fun run() {
            scrollQueued = false
            if (scrollBusy) {
                scrollQueued = true
                main.postDelayed(this, 30)
                return
            }
            val a = scrollAcc.coerceIn(-1200f, 1200f)
            scrollAcc = 0f
            if (abs(a) < 6f) return
            val c = cursor
            val hgt = sh()
            val half = minOf(abs(a), hgt * 0.6f) / 2f
            val sign = if (a > 0f) 1f else -1f
            val y0 = c.cy.coerceIn(half + 2f, maxOf(half + 2f, hgt - half - 2f))
            val p = Path()
            p.moveTo(c.cx, y0 - sign * half)
            p.lineTo(c.cx, y0 + sign * half)
            scrollBusy = true
            val ok = try {
                dispatchGesture(
                    GestureDescription.Builder()
                        .addStroke(GestureDescription.StrokeDescription(p, 0L, 90L))
                        .build(),
                    object : GestureResultCallback() {
                        override fun onCompleted(g: GestureDescription?) { scrollDone() }
                        override fun onCancelled(g: GestureDescription?) { scrollDone() }
                    },
                    null
                )
            } catch (e: Exception) {
                false
            }
            if (!ok) scrollBusy = false
        }
    }

    private fun scrollDone() {
        scrollBusy = false
        if (abs(scrollAcc) >= 6f && !scrollQueued) {
            scrollQueued = true
            main.postDelayed(scrollFlush, 10)
        }
    }

    private fun bumpScroll(px: Float) {
        scrollAcc += px
        if (!scrollQueued) {
            scrollQueued = true
            main.postDelayed(scrollFlush, 20)
        }
    }

    // ---------- Yazı ----------
    private fun focusedEditable(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val n = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return null
        return if (n.isEditable) n else null
    }

    private fun currentText(n: AccessibilityNodeInfo): String {
        if (Build.VERSION.SDK_INT >= 26 && n.isShowingHintText) return ""
        return n.text?.toString() ?: ""
    }

    private fun setSel(n: AccessibilityNodeInfo, a: Int, b: Int) {
        val args = Bundle()
        args.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, a)
        args.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, b)
        n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args)
    }

    private fun putText(n: AccessibilityNodeInfo, text: String, caret: Int) {
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        setSel(n, caret, caret)
    }

    private fun edit(change: (String, Int, Int) -> Pair<String, Int>?) {
        val n = focusedEditable() ?: return
        val t = currentText(n)
        var s = n.textSelectionStart
        var e = n.textSelectionEnd
        if (s < 0 || e < 0) { s = t.length; e = t.length }
        if (s > e) { val x = s; s = e; e = x }
        s = s.coerceIn(0, t.length)
        e = e.coerceIn(0, t.length)
        val r = change(t, s, e) ?: return
        putText(n, r.first, r.second)
    }

    private fun insertText(str: String) = edit { t, s, e ->
        Pair(t.substring(0, s) + str + t.substring(e), s + str.length)
    }

    private fun backspace() = edit { t, s, e ->
        if (s != e) Pair(t.substring(0, s) + t.substring(e), s)
        else if (s > 0) Pair(t.substring(0, s - 1) + t.substring(s), s - 1)
        else null
    }

    private fun deleteForward() = edit { t, s, e ->
        if (s != e) Pair(t.substring(0, s) + t.substring(e), s)
        else if (s < t.length) Pair(t.substring(0, s) + t.substring(s + 1), s)
        else null
    }

    private fun moveCaret(d: Int) {
        val n = focusedEditable() ?: return
        val len = currentText(n).length
        var s = n.textSelectionStart
        var e = n.textSelectionEnd
        if (s < 0 || e < 0) { s = len; e = len }
        val lo = minOf(s, e)
        val hi = maxOf(s, e)
        val p = if (d < 0) (if (lo != hi) lo else lo - 1) else (if (lo != hi) hi else hi + 1)
        val q = p.coerceIn(0, len)
        setSel(n, q, q)
    }

    private fun enter() {
        val n = focusedEditable() ?: return
        if (Build.VERSION.SDK_INT >= 30) {
            val ok = n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            if (!ok) insertText("\n")
        } else {
            insertText("\n")
        }
    }

    private fun command(c: String) {
        when (c) {
            "BACK" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "HOME" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "BS" -> backspace()
            "DEL" -> deleteForward()
            "ENTER" -> enter()
            "TAB" -> insertText("\t")
            "LEFT" -> moveCaret(-1)
            "RIGHT" -> moveCaret(1)
            "UP" -> bumpScroll(180f * dens)
            "DOWN" -> bumpScroll(-180f * dens)
            "CTRL_A" -> {
                val n = focusedEditable()
                if (n != null) setSel(n, 0, currentText(n).length)
            }
            "CTRL_C" -> focusedEditable()?.performAction(AccessibilityNodeInfo.ACTION_COPY)
            "CTRL_V" -> focusedEditable()?.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            "CTRL_X" -> focusedEditable()?.performAction(AccessibilityNodeInfo.ACTION_CUT)
        }
    }
}

// ====================================================================
//  ANA EKRAN
// ====================================================================
class MainActivity : Activity() {
    private lateinit var prefs: SharedPreferences
    private lateinit var kb: LinearLayout
    private lateinit var pad: TouchPad
    private var net: Net? = null
    private var wl: WifiManager.WifiLock? = null
    private var statusView: TextView? = null
    private var screen = 0
    private val ui = Handler(Looper.getMainLooper())

    private val views = HashMap<K, Button>()
    private val latched = HashSet<K>()
    private val downAt = HashMap<K, Long>()
    private var mods = 0
    private var caps = false
    private var trLabels = false
    private var repeatKey: K? = null
    private var game = false
    private var gEdit = false
    private var arrowRunning = false
    private var arrowDx = 0
    private var arrowDy = 0

    private val NORMAL = 0xFF2B3440.toInt()
    private val ACTIVE = 0xFF3DDC84.toInt()
    private val MP = ViewGroup.LayoutParams.MATCH_PARENT
    private val WC = ViewGroup.LayoutParams.WRAP_CONTENT
    private val TR = Locale("tr")

    private val US_SHIFT = mapOf(
        "`" to "~", "1" to "!", "2" to "@", "3" to "#", "4" to "$", "5" to "%", "6" to "^", "7" to "&",
        "8" to "*", "9" to "(", "0" to ")", "-" to "_", "=" to "+", "[" to "{", "]" to "}", "\\" to "|",
        ";" to ":", "'" to "\"", "," to "<", "." to ">", "/" to "?"
    )
    private val TR_SHIFT = mapOf(
        "`" to "é", "1" to "!", "2" to "'", "3" to "^", "4" to "+", "5" to "%", "6" to "&", "7" to "/",
        "8" to "(", "9" to ")", "0" to "=", "-" to "?", "=" to "_", "\\" to ";", "/" to ":"
    )
    private val TR_ALTGR = mapOf(
        "q" to "@", "e" to "€", "t" to "₺", "3" to "#", "4" to "$", "7" to "{", "8" to "[", "9" to "]",
        "0" to "}", "-" to "\\", "=" to "|", "]" to "~"
    )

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

    private fun setMod(bit: Int, on: Boolean) {
        val was = (mods and (1 shl bit)) != 0
        mods = if (on) mods or (1 shl bit) else mods and (1 shl bit).inv()
        if (was != on) {
            val kc = modKeyCode(bit)
            if (kc != 0) net?.key(kc, on)
        }
    }

    // ---------- Tuş -> yazı dönüşümü ----------
    private fun charFor(k: K, shift: Boolean, altgr: Boolean): String? {
        val lbl = k.label
        if (trLabels) {
            if (altgr) TR_ALTGR[lbl]?.let { return it }
            val base = k.tr ?: lbl
            if (base.length == 1 && base[0].isLetter()) {
                return if (shift != caps) base.uppercase(TR) else base
            }
            if (shift) TR_SHIFT[lbl]?.let { return it }
            return base
        }
        if (lbl[0].isLetter()) {
            return if (shift != caps) lbl.uppercase() else lbl
        }
        if (shift) US_SHIFT[lbl]?.let { return it }
        return lbl
    }

    private fun sendKey(k: K) {
        val n = net ?: return
        val shift = (mods and ((1 shl 1) or (1 shl 5))) != 0
        val ctrl = (mods and ((1 shl 0) or (1 shl 4))) != 0
        val altgr = (mods and (1 shl 6)) != 0
        when (k.code) {
            0x29 -> { n.critical("C BACK"); return }
            0x2A -> { n.critical("C BS"); return }
            0x4C -> { n.critical("C DEL"); return }
            0x28 -> { n.critical("C ENTER"); return }
            0x2B -> { n.critical("C TAB"); return }
            0x50 -> { n.critical("C LEFT"); return }
            0x4F -> { n.critical("C RIGHT"); return }
            0x52 -> { n.critical("C UP"); return }
            0x51 -> { n.critical("C DOWN"); return }
            0x2C -> { n.critical("T  "); return }
        }
        if (k.label.length != 1) return
        if (ctrl) {
            when (k.label) {
                "a" -> n.critical("C CTRL_A")
                "c" -> n.critical("C CTRL_C")
                "v" -> n.critical("C CTRL_V")
                "x" -> n.critical("C CTRL_X")
            }
            return
        }
        val s = charFor(k, shift, altgr) ?: return
        n.critical("T $s")
    }

    private val repeater = object : Runnable {
        override fun run() {
            val k = repeatKey ?: return
            sendKey(k)
            ui.postDelayed(this, 45)
        }
    }
    private fun startRepeat(k: K) {
        ui.removeCallbacks(repeater)
        repeatKey = k
        ui.postDelayed(repeater, 450)
    }
    private fun stopRepeat(k: K) {
        if (repeatKey === k) { repeatKey = null; ui.removeCallbacks(repeater) }
    }

    private fun onKey(k: K, down: Boolean) {
        if (k.mod) {
            if (k.code == 3) {            // Win = ana ekran
                if (down) { paint(k, true); net?.critical("C HOME") } else paint(k, false)
                net?.key(KeyEvent.KEYCODE_META_LEFT, down)
                return
            }
            if (game) {                   // Oyun modu: normal basılı tutma
                setMod(k.code, down); paint(k, down)
                return
            }
            if (down) {
                downAt[k] = SystemClock.uptimeMillis()
                if (k in latched) {
                    latched.remove(k); setMod(k.code, false); paint(k, false); downAt.remove(k)
                } else { setMod(k.code, true); paint(k, true) }
            } else {
                val t = downAt.remove(k) ?: return
                if (SystemClock.uptimeMillis() - t < 350) latched.add(k)
                else { setMod(k.code, false); paint(k, false) }
            }
        } else if (k.code == 0x39) {      // Caps Lock
            if (down) { caps = !caps; paint(k, caps) }
            net?.key(KeyEvent.KEYCODE_CAPS_LOCK, down)
        } else {
            val ak = androidKey(k.code)
            if (down) {
                paint(k, true)
                sendKey(k)
                if (ak != 0) net?.key(ak, true)
                startRepeat(k)
            } else {
                paint(k, false)
                stopRepeat(k)
                if (ak != 0) net?.key(ak, false)
                if (latched.isNotEmpty()) {
                    for (x in latched) { setMod(x.code, false); paint(x, false) }
                    latched.clear()
                }
            }
        }
    }

    private fun relabel() {
        for ((k, b) in views) b.text = if (trLabels) (k.tr ?: k.label) else k.label
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun makeKey(k: K): Button {
        val b = Button(this)
        b.text = k.label; b.textSize = 16f; b.isAllCaps = false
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

    private fun bigBtn(t: String, f: () -> Unit): Button {
        val b = Button(this)
        b.text = t; b.isAllCaps = false; b.textSize = 16f
        b.setOnClickListener { f() }
        return b
    }

    private fun leaveScreen() {
        arrowRunning = false
        ui.removeCallbacksAndMessages(null)
        net?.stop()
        net = null
        wl?.let { if (it.isHeld) it.release() }
        wl = null
        views.clear(); latched.clear(); downAt.clear()
        mods = 0; repeatKey = null; statusView = null
    }

    // ---------- Gamepad tuş eşleme ----------
    private val GP_DEF = mapOf(
        "UP" to "G:19", "DOWN" to "G:20", "LEFT" to "G:21", "RIGHT" to "G:22",
        "A" to "G:96", "B" to "G:97", "X" to "G:99", "Y" to "G:100",
        "L1" to "G:102", "R1" to "G:103", "L2" to "G:104", "R2" to "G:105",
        "SELECT" to "G:109", "START" to "G:108"
    )

    private fun gpCode(id: String): String =
        prefs.getString("gm_$id", GP_DEF[id] ?: "G:96") ?: "G:96"

    private fun gpLabel(m: String): String {
        val p = m.split(":")
        val type = p.getOrNull(0) ?: "G"
        val code = p.getOrNull(1)?.toIntOrNull() ?: 0
        if (type == "G") return when (code) {
            96 -> "A"; 97 -> "B"; 99 -> "X"; 100 -> "Y"
            102 -> "L1"; 103 -> "R1"; 104 -> "L2"; 105 -> "R2"
            108 -> "START"; 109 -> "SELECT"
            19 -> "↑"; 20 -> "↓"; 21 -> "←"; 22 -> "→"
            else -> "G$code"
        }
        return when (code) {
            62 -> "SPACE"; 66 -> "ENTER"; 111 -> "ESC"; 59 -> "SHIFT"; 113 -> "CTRL"
            57 -> "ALT"; 61 -> "TAB"; 67 -> "BS"
            19 -> "↑K"; 20 -> "↓K"; 21 -> "←K"; 22 -> "→K"
            else -> if (code in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z)
                ('a' + (code - KeyEvent.KEYCODE_A)).uppercaseChar().toString()
            else if (code in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9)
                (code - KeyEvent.KEYCODE_0).toString()
            else "K$code"
        }
    }

    private fun gpSend(id: String, down: Boolean) {
        val p = gpCode(id).split(":")
        val type = p.getOrNull(0) ?: return
        val code = p.getOrNull(1)?.toIntOrNull() ?: return
        if (type == "G") net?.padKey(code, down) else net?.key(code, down)
    }

    private fun parseGp(s: String): String? {
        val t = s.trim()
        if (t.isEmpty()) return null
        val up = t.uppercase(Locale.US)
        val pad = mapOf(
            "A" to 96, "B" to 97, "X" to 99, "Y" to 100,
            "L1" to 102, "R1" to 103, "L2" to 104, "R2" to 105,
            "START" to 108, "SELECT" to 109,
            "UP" to 19, "DOWN" to 20, "LEFT" to 21, "RIGHT" to 22
        )
        pad[up]?.let { return "G:$it" }
        val kb = mapOf(
            "SPACE" to 62, "ENTER" to 66, "ESC" to 111, "ESCAPE" to 111,
            "SHIFT" to 59, "CTRL" to 113, "ALT" to 57, "TAB" to 61, "BACKSPACE" to 67,
            "UP_ARROW" to 19, "DOWN_ARROW" to 20, "LEFT_ARROW" to 21, "RIGHT_ARROW" to 22
        )
        kb[up]?.let { return "K:$it" }
        if (t.length == 1) {
            val c = t[0].lowercaseChar()
            if (c in 'a'..'z') return "K:" + (KeyEvent.KEYCODE_A + (c - 'a'))
            if (c in '0'..'9') return "K:" + (KeyEvent.KEYCODE_0 + (c - '0'))
        }
        val parts = up.split(":")
        if (parts.size == 2 && (parts[0] == "G" || parts[0] == "K")) {
            val n = parts[1].toIntOrNull() ?: return null
            if (n > 0) return parts[0] + ":" + n
        }
        return null
    }

    private fun gpEditDialog(id: String) {
        val e = EditText(this).apply {
            hint = "A/B/X/Y/L1/R1/L2/R2/START/SELECT/UP veya w,a,s,d,space,enter"
            setText(gpCode(id))
        }
        val box = LinearLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(e)
        }
        AlertDialog.Builder(this).setTitle("Tuş: $id").setView(box)
            .setPositiveButton("Kaydet") { _, _ ->
                val m = parseGp(e.text.toString())
                if (m == null) Toast.makeText(this, "Geçersiz tuş. Örnek: A, L1, w, space", Toast.LENGTH_LONG).show()
                else { prefs.edit().putString("gm_$id", m).apply(); showGamepad() }
            }
            .setNegativeButton("İptal", null)
            .setNeutralButton("Sıfırla") { _, _ ->
                prefs.edit().remove("gm_$id").apply()
                showGamepad()
            }
            .show()
    }

    private fun gpButton(id: String): Button {
        val b = Button(this)
        b.text = if (gEdit) "$id\n" + gpLabel(gpCode(id)) else gpLabel(gpCode(id))
        b.textSize = if (gEdit) 12f else 20f
        b.isAllCaps = false
        b.setPadding(0, 0, 0, 0)
        b.minWidth = 0; b.minHeight = 0; b.minimumWidth = 0; b.minimumHeight = 0
        b.setTextColor(Color.WHITE); b.setBackgroundColor(NORMAL)
        b.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (gEdit) gpEditDialog(id)
                    else {
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        b.setBackgroundColor(ACTIVE)
                        gpSend(id, true)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!gEdit) { b.setBackgroundColor(NORMAL); gpSend(id, false) }
                }
            }
            true
        }
        return b
    }

    // ---------- Klavye: 8 yönlü imleç tuşları ----------
    private val arrowTick = object : Runnable {
        override fun run() {
            if (!arrowRunning) return
            net?.move(arrowDx * 16f, arrowDy * 16f)
            ui.postDelayed(this, 20)
        }
    }

    private fun startArrow(dx: Int, dy: Int) {
        arrowDx = dx; arrowDy = dy
        if (!arrowRunning) {
            arrowRunning = true
            ui.removeCallbacks(arrowTick)
            ui.post(arrowTick)
        }
    }

    private fun stopArrow() {
        arrowRunning = false
        ui.removeCallbacks(arrowTick)
    }

    private fun arrowBtn(label: String, dx: Int, dy: Int): Button {
        val b = Button(this)
        b.text = label; b.textSize = 28f; b.isAllCaps = false
        b.setPadding(0, 0, 0, 0)
        b.minWidth = 0; b.minHeight = 0; b.minimumWidth = 0; b.minimumHeight = 0
        b.setTextColor(Color.WHITE); b.setBackgroundColor(NORMAL)
        b.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    v.setBackgroundColor(ACTIVE)
                    startArrow(dx, dy)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.setBackgroundColor(NORMAL)
                    stopArrow()
                }
            }
            true
        }
        return b
    }

    private fun buildArrowKeys() {
        val grid = listOf(
            Triple("↖", -1, -1), Triple("↑", 0, -1), Triple("↗", 1, -1),
            Triple("←", -1, 0), Triple("", 0, 0), Triple("→", 1, 0),
            Triple("↙", -1, 1), Triple("↓", 0, 1), Triple("↘", 1, 1)
        )
        for (row in grid.chunked(3)) {
            val r = LinearLayout(this)
            for ((lbl, dx, dy) in row) {
                val v: View = if (lbl.isEmpty()) TextView(this).apply {
                    text = "YÖN"; gravity = Gravity.CENTER; setTextColor(0xFFAAAAAA.toInt()); textSize = 14f
                } else arrowBtn(lbl, dx, dy)
                r.addView(v, LinearLayout.LayoutParams(0, MP, 1f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) })
            }
            kb.addView(r, LinearLayout.LayoutParams(MP, 0, 1f))
        }
    }

    // ---------- Mod seçimi ----------
    private fun showModeScreen() {
        leaveScreen()
        screen = 0
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xFF0F1318.toInt())
            setPadding(dp(24), dp(16), dp(24), dp(16))
        }
        root.addView(TextView(this).apply {
            text = "Tablet Klavye (Wi-Fi)"; setTextColor(Color.WHITE); textSize = 20f; gravity = Gravity.CENTER
        })
        val lp = LinearLayout.LayoutParams(MP, WC).apply { setMargins(0, dp(12), 0, 0) }
        root.addView(bigBtn("GÖNDERİCİ - KLAVYE\nKlavye + touchpad bu cihazda") {
            prefs.edit().putInt("send", 0).apply()
            showSender()
        }, lp)
        root.addView(bigBtn("GÖNDERİCİ - GAMEPAD\nOyun kolu + touchpad bu cihazda") {
            prefs.edit().putInt("send", 1).apply()
            showSender()
        }, lp)
        root.addView(bigBtn("ALICI\nBu cihaz kontrol edilecek") {
            showReceiver()
        }, lp)
        setContentView(root)
    }

    // ---------- Alıcı ekranı ----------
    private fun localIps(): List<String> {
        val out = ArrayList<String>()
        try {
            val list = NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()
            for (ni in list) {
                if (!ni.isUp || ni.isLoopback) continue
                val name = ni.name ?: ""
                if (name.contains("rmnet") || name.contains("ccmni") || name.contains("dummy") || name.contains("tun")) continue
                for (a in ni.inetAddresses.toList()) {
                    if (a is Inet4Address && !a.isLoopbackAddress) out.add(name + ": " + (a.hostAddress ?: ""))
                }
            }
        } catch (e: Exception) { }
        return out
    }

    private fun shizukuState(): String = try {
        if (!Shizuku.pingBinder()) "Çalışmıyor (Shizuku uygulamasını başlat)"
        else if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) "Çalışıyor, izin verilmedi"
        else "Hazır ✔"
    } catch (e: Throwable) {
        "Bulunamadı"
    }

    private fun showReceiver() {
        leaveScreen()
        screen = 2
        prefs.edit().putInt("mode", 2).apply()
        val pin = Pin.get(this)
        val ips = localIps()
        val on = AliciService.running

        val root = ScrollView(this).apply { setBackgroundColor(0xFF0F1318.toInt()) }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        fun tv(t: String, size: Float = 14f, color: Int = Color.WHITE) {
            col.addView(TextView(this).apply {
                text = t; textSize = size; setTextColor(color)
                setPadding(0, dp(4), 0, dp(4))
            })
        }
        fun btn(t: String, f: () -> Unit) {
            col.addView(bigBtn(t, f), LinearLayout.LayoutParams(MP, WC).apply { setMargins(0, dp(6), 0, 0) })
        }
        tv("ALICI MODU", 20f)
        tv("Göndericide \"IP / PIN\" tuşuna basıp şunları gir:", 14f, 0xFFAAAAAA.toInt())
        tv("IP: " + (if (ips.isEmpty()) "Wi-Fi'ye bağlı değil" else ips.joinToString("\n    ")), 18f, ACTIVE)
        tv("PIN: $pin", 22f, ACTIVE)
        tv(
            if (on) "Alıcı servisi: AÇIK ✔  (ekranda imleç görünür)"
            else "Alıcı servisi: KAPALI ✘\nErişilebilirlik ayarlarından \"Tablet Klavye Alıcı\"yı aç.",
            15f, if (on) ACTIVE else 0xFFFFB74D.toInt()
        )
        tv(
            "Açılmıyorsa (gri): Uygulama bilgisi → sağ üst ⋮ → \"Kısıtlanmış ayarlara izin ver\", sonra tekrar dene. " +
                    "Pil ayarında bu uygulamaya \"Kısıtlama yok\" ver.", 12f, 0xFFAAAAAA.toInt()
        )
        val inj = prefs.getBoolean("inj", false)
        val rel = prefs.getBoolean("rel", false)
        tv("Shizuku: " + shizukuState(), 15f, ACTIVE)
        tv(
            "Gerçek giriş: " + (if (inj) "AÇIK" else "KAPALI") +
                    (if (inj && !Inj.ready) "  (hazır değil: " + Inj.err + ")" else "") +
                    "\nFare modu: " + (if (rel) "Göreli (oyun)" else "Mutlak (masaüstü)"),
            15f, Color.WHITE
        )
        btn("1) Shizuku izni iste") {
            try {
                Shizuku.requestPermission(1001)
            } catch (e: Throwable) {
                Toast.makeText(this, "Shizuku çalışmıyor", Toast.LENGTH_SHORT).show()
            }
        }
        btn("2) Gerçek giriş aç/kapat") {
            prefs.edit().putBoolean("inj", !inj).apply()
            if (!inj) Inj.init()
            showReceiver()
        }
        btn("3) Fare modu değiştir") {
            prefs.edit().putBoolean("rel", !rel).apply()
            showReceiver()
        }
        tv("İMLEC AYARLARI", 16f, 0xFFAAAAAA.toInt())
        val cstyle = prefs.getInt("cstyle", 0)
        val styleRow = LinearLayout(this)
        fun styleBtn(t: String, idx: Int) {
            val bt = bigBtn(t) {
                prefs.edit().putInt("cstyle", idx).apply()
                showReceiver()
            }
            bt.setTextColor(if (cstyle == idx) ACTIVE else Color.WHITE)
            bt.setBackgroundColor(if (cstyle == idx) 0xFF1F4D33.toInt() else NORMAL)
            styleRow.addView(bt, LinearLayout.LayoutParams(0, WC, 1f).apply { setMargins(dp(3), 0, dp(3), 0) })
        }
        styleBtn("Windows", 0)
        styleBtn("Mac", 1)
        styleBtn("Linux", 2)
        col.addView(styleRow, LinearLayout.LayoutParams(MP, WC).apply { setMargins(0, dp(4), 0, 0) })
        tv("İmleç stili: " + when (cstyle) { 1 -> "Mac OS"; 2 -> "Linux"; else -> "Windows" }, 13f, 0xFFAAAAAA.toInt())
        val chide = prefs.getBoolean("chide", false)
        val clock = prefs.getBoolean("clock", false)
        tv(String.format(Locale.US, "İmleç boyutu: %.2f×", prefs.getFloat("csize", 1f)), 13f, 0xFFAAAAAA.toInt())
        btn("İmleç gizle: " + (if (chide) "AÇIK (gizli)" else "KAPALI (görünür)")) {
            prefs.edit().putBoolean("chide", !chide).apply()
            showReceiver()
        }
        btn("İmleç kilidi (oyun): " + (if (clock) "AÇIK" else "KAPALI")) {
            prefs.edit().putBoolean("clock", !clock).apply()
            showReceiver()
        }
        tv(
            "İmleç kilidi açıkken imleç ekrandan kaybolur ve sınırsız hareket eder (oyun kamerası). " +
                    "Bu özellik Shizuku gerçek giriş ile çalışır.",
            12f, 0xFFAAAAAA.toInt()
        )
        val sizeRow = LinearLayout(this)
        fun sizeBtn(t: String, d: Float) {
            val bt = bigBtn(t) {
                val cur = prefs.getFloat("csize", 1f)
                prefs.edit().putFloat("csize", (cur + d).coerceIn(0.5f, 2.5f)).apply()
                showReceiver()
            }
            sizeRow.addView(bt, LinearLayout.LayoutParams(0, WC, 1f).apply { setMargins(dp(3), 0, dp(3), 0) })
        }
        sizeBtn("İmleci Küçült −", -0.15f)
        sizeBtn("İmleci Büyüt +", 0.15f)
        col.addView(sizeRow, LinearLayout.LayoutParams(MP, WC).apply { setMargins(0, dp(6), 0, 0) })
        btn("Enjeksiyon testi") {
            Toast.makeText(this, Inj.test(), Toast.LENGTH_LONG).show()
            showReceiver()
        }
        btn("Shizuku uygulamasını aç") {
            val i = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
            if (i != null) startActivity(i) else Toast.makeText(this, "Shizuku kurulu değil", Toast.LENGTH_SHORT).show()
        }
        btn("Erişilebilirlik ayarlarını aç") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        btn("Uygulama bilgisi (kısıtlı ayar izni)") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
        btn("PIN yenile") { Pin.renew(this); showReceiver() }
        btn("Yenile") { showReceiver() }
        btn("Mod seç") { prefs.edit().putInt("mode", 0).apply(); showModeScreen() }
        root.addView(col)
        setContentView(root)
    }

    // ---------- Gönderici ekranı ----------
    private fun askTarget() {
        val ip = EditText(this).apply {
            hint = "Alıcı IP (örn 192.168.1.23)"
            setText(prefs.getString("ip", ""))
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val pin = EditText(this).apply {
            hint = "Alıcıdaki PIN"
            setText(prefs.getString("spin", ""))
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(ip)
            addView(pin)
        }
        AlertDialog.Builder(this).setTitle("Alıcıya bağlan").setView(box)
            .setPositiveButton("Bağlan") { _, _ ->
                val a = ip.text.toString().trim()
                val p = pin.text.toString().trim()
                prefs.edit().putString("ip", a).putString("spin", p).apply()
                net?.setTarget(a, p)
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showSender() {
        if (prefs.getInt("send", 0) == 1) { showGamepad(); return }
        leaveScreen()
        screen = 1
        prefs.edit().putInt("mode", 1).apply()
        trLabels = prefs.getBoolean("tr", false)
        game = prefs.getBoolean("game", false)
        wl = wifiLock(this)

        val st = TextView(this).apply {
            setTextColor(0xFFAAAAAA.toInt()); textSize = 12f; gravity = Gravity.CENTER; text = "IP gir"
        }
        statusView = st
        val n = Net { s -> runOnUiThread { statusView?.text = s } }
        net = n
        val savedIp = prefs.getString("ip", "") ?: ""
        if (savedIp.isNotEmpty()) n.setTarget(savedIp, prefs.getString("spin", "") ?: "")

        pad = TouchPad(this, n).apply { sens = prefs.getFloat("sens", 2.0f); tapClick = !game; accel = !game }

        // Klavye
        val arrowLayout = prefs.getInt("kblayout", 0) == 1
        kb = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (arrowLayout) {
            buildArrowKeys()
        } else {
            for ((rw, rowKeys) in layout()) {
                val row = LinearLayout(this)
                for (key in rowKeys) {
                    val v = makeKey(key)
                    views[key] = v
                    row.addView(v, LinearLayout.LayoutParams(0, MP, key.w).apply { setMargins(dp(1), dp(1), dp(1), dp(1)) })
                }
                kb.addView(row, LinearLayout.LayoutParams(MP, 0, rw))
            }
            relabel()
        }

        // Sağ taraf: Sol / Orta / Sağ tık üstte, touchpad altta
        val padCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val btnRow = LinearLayout(this)
        fun mb(t: String, mask: Int, w: Float) {
            val bt = Button(this)
            bt.text = t; bt.isAllCaps = false; bt.setTextColor(Color.WHITE); bt.setBackgroundColor(NORMAL)
            bt.setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP); n.mouse(mask, true); bt.setBackgroundColor(ACTIVE) }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { n.mouse(mask, false); bt.setBackgroundColor(NORMAL) }
                }
                true
            }
            btnRow.addView(bt, LinearLayout.LayoutParams(0, MP, w).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) })
        }
        mb("SOL", 1, 2f); mb("Orta", 4, 0.8f); mb("SAĞ", 2, 2f)
        padCol.addView(btnRow, LinearLayout.LayoutParams(MP, dp(96)))
        padCol.addView(pad, LinearLayout.LayoutParams(MP, 0, 1f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) })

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
        tb("IP / PIN") { askTarget() }
        tb("Tam pad") { bt ->
            val hide = kb.visibility == View.VISIBLE
            kb.visibility = if (hide) View.GONE else View.VISIBLE
            bt.text = if (hide) "Klavye" else "Tam pad"
        }
        tb(if (arrowLayout) "Klavye" else "Oklar") {
            prefs.edit().putInt("kblayout", if (arrowLayout) 0 else 1).apply()
            showSender()
        }
        tb("Gamepad") {
            prefs.edit().putInt("send", 1).apply()
            showGamepad()
        }
        tb("Hız −") { setSens(pad.sens - 0.25f) }
        tb("Hız +") { setSens(pad.sens + 0.25f) }
        tb("TR") {
            trLabels = !trLabels
            prefs.edit().putBoolean("tr", trLabels).apply()
            relabel()
        }
        tb(if (game) "Oyun: Açık" else "Oyun: Kapalı") { bt ->
            game = !game
            prefs.edit().putBoolean("game", game).apply()
            bt.text = if (game) "Oyun: Açık" else "Oyun: Kapalı"
            pad.tapClick = !game
            pad.accel = !game
        }
        tb("Mod") { prefs.edit().putInt("mode", 0).apply(); showModeScreen() }
        bar.addView(st, LinearLayout.LayoutParams(0, WC, 1f))

        val main = LinearLayout(this)
        main.addView(kb, LinearLayout.LayoutParams(0, MP, if (arrowLayout) 2.4f else 2.7f))
        main.addView(padCol, LinearLayout.LayoutParams(0, MP, if (arrowLayout) 0.6f else 1f))

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(0xFF0F1318.toInt()) }
        root.addView(bar, LinearLayout.LayoutParams(MP, WC))
        root.addView(main, LinearLayout.LayoutParams(MP, 0, 1f))
        setContentView(root)
    }

    // ---------- Gamepad gönderici ekranı ----------
    @SuppressLint("ClickableViewAccessibility")
    private fun showGamepad() {
        leaveScreen()
        screen = 1
        prefs.edit().putInt("mode", 1).putInt("send", 1).apply()
        gEdit = prefs.getBoolean("gedit", false)
        wl = wifiLock(this)

        val st = TextView(this).apply {
            setTextColor(0xFFAAAAAA.toInt()); textSize = 12f; gravity = Gravity.CENTER; text = "IP gir"
        }
        statusView = st
        val n = Net { s -> runOnUiThread { statusView?.text = s } }
        net = n
        val savedIp = prefs.getString("ip", "") ?: ""
        if (savedIp.isNotEmpty()) n.setTarget(savedIp, prefs.getString("spin", "") ?: "")

        pad = TouchPad(this, n).apply { sens = prefs.getFloat("sens", 2f); tapClick = true; accel = false }

        fun rowOf(vararg vs: View): LinearLayout {
            val r = LinearLayout(this)
            for (v in vs) r.addView(v, LinearLayout.LayoutParams(0, MP, 1f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) })
            return r
        }
        fun centerTxt(t: String): TextView = TextView(this).apply {
            text = t; gravity = Gravity.CENTER; setTextColor(0xFFAAAAAA.toInt()); textSize = 12f
        }

        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        left.addView(rowOf(gpButton("L2"), gpButton("L1")), LinearLayout.LayoutParams(MP, 0, 0.8f))
        left.addView(rowOf(View(this), gpButton("UP"), View(this)), LinearLayout.LayoutParams(MP, 0, 1f))
        left.addView(rowOf(gpButton("LEFT"), centerTxt("YÖN"), gpButton("RIGHT")), LinearLayout.LayoutParams(MP, 0, 1f))
        left.addView(rowOf(View(this), gpButton("DOWN"), View(this)), LinearLayout.LayoutParams(MP, 0, 1f))

        val mid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        mid.addView(rowOf(gpButton("SELECT"), gpButton("START")), LinearLayout.LayoutParams(MP, 0, 0.8f))
        mid.addView(pad, LinearLayout.LayoutParams(MP, 0, 2.2f).apply { setMargins(dp(8), dp(8), dp(8), dp(8)) })
        mid.addView(centerTxt("Touchpad\nGamepad için Shizuku gerçek giriş açık olmalı"), LinearLayout.LayoutParams(MP, WC))

        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        right.addView(rowOf(gpButton("R1"), gpButton("R2")), LinearLayout.LayoutParams(MP, 0, 0.8f))
        right.addView(rowOf(View(this), gpButton("Y"), View(this)), LinearLayout.LayoutParams(MP, 0, 1f))
        right.addView(rowOf(gpButton("X"), centerTxt(""), gpButton("B")), LinearLayout.LayoutParams(MP, 0, 1f))
        right.addView(rowOf(View(this), gpButton("A"), View(this)), LinearLayout.LayoutParams(MP, 0, 1f))

        val main = LinearLayout(this)
        main.addView(left, LinearLayout.LayoutParams(0, MP, 1.1f))
        main.addView(mid, LinearLayout.LayoutParams(0, MP, 1.5f))
        main.addView(right, LinearLayout.LayoutParams(0, MP, 1.1f))

        val bar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(0xFF0F1318.toInt()) }
        fun tb(t: String, f: () -> Unit): Button {
            val bt = Button(this)
            bt.text = t; bt.textSize = 11f; bt.isAllCaps = false
            bt.minHeight = 0; bt.minimumHeight = 0; bt.minWidth = 0; bt.minimumWidth = 0
            bt.setOnClickListener { f() }
            bar.addView(bt)
            return bt
        }
        tb("IP / PIN") { askTarget() }
        tb(if (gEdit) "Oynat" else "Düzenle") {
            prefs.edit().putBoolean("gedit", !gEdit).apply()
            showGamepad()
        }
        tb("Klavye") {
            prefs.edit().putInt("send", 0).apply()
            showSender()
        }
        tb("Mod") {
            prefs.edit().putInt("mode", 0).apply()
            showModeScreen()
        }
        bar.addView(st, LinearLayout.LayoutParams(0, WC, 1f))

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(0xFF0F1318.toInt()) }
        root.addView(bar, LinearLayout.LayoutParams(MP, WC))
        root.addView(main, LinearLayout.LayoutParams(MP, 0, 1f))
        setContentView(root)
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = getSharedPreferences("cfg", Context.MODE_PRIVATE)
        when (prefs.getInt("mode", 0)) {
            1 -> showSender()
            2 -> showReceiver()
            else -> showModeScreen()
        }
    }

    @Suppress("DEPRECATION")
    override fun onResume() {
        super.onResume()
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        if (screen == 2) showReceiver()
    }

    override fun onPause() {
        stopArrow()
        ui.removeCallbacks(repeater)
        repeatKey = null
        super.onPause()
    }

    override fun onDestroy() {
        leaveScreen()
        super.onDestroy()
    }
}
