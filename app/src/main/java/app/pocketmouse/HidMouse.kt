package app.pocketmouse

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppQosSettings
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

/**
 * Turns the phone into a Bluetooth HID mouse + keyboard + media remote.
 * The computer needs no software: it sees a normal Bluetooth input device.
 *
 * One instance per app process ([get]), owned by [MouseService] so the connection survives
 * the screen turning off or leaving the app. All report state lives on one background
 * thread ([io]); public methods just post to it, so callers never block on Bluetooth.
 */
@SuppressLint("MissingPermission")
class HidMouse private constructor(context: Context) {

    enum class State { UNSUPPORTED, STARTING, READY, CONNECTING, CONNECTED }

    interface Listener {
        fun onHidState(state: State, device: BluetoothDevice?)
    }

    private val ctx = context.applicationContext
    val adapter: BluetoothAdapter? = ctx.getSystemService(BluetoothManager::class.java)?.adapter
    private val prefs = ctx.getSharedPreferences("pocketmouse", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("pocketmouse-hid").apply { start() }
    private val io = Handler(thread.looper)
    private val listeners = CopyOnWriteArraySet<Listener>()

    private var hid: BluetoothHidDevice? = null
    private var proxyRequested = false
    private var registerTries = 0
    @Volatile var stopped = false
        private set
    @Volatile var host: BluetoothDevice? = null
        private set
    @Volatile var state = State.STARTING
        private set
    @Volatile var stateDevice: BluetoothDevice? = null
        private set

    // auto-reconnect
    private var userDisconnected = false
    private var reconnectDelay = RECONNECT_MIN_MS

    // ---- report state (io thread only) ----
    private var mx = 0f
    private var my = 0f
    private var wheel = 0f
    private var pan = 0f
    private var buttons = 0
    private var lastMouseSend = 0L
    private var mouseDirty = false          // a button report failed to send: resend current state
    private var tickPending = false
    private var absX = 0
    private var absY = 0
    private var absPending = false
    private var lastAbsSend = 0L
    private val keyQueue = ArrayDeque<Pair<Int, ByteArray>>()
    private var keyTries = 0
    private var keyPumpPending = false

    private val callback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            if (registered) {
                registerTries = 0
                if (host == null) setState(State.READY, null)
                val target = pluggedDevice ?: lastHost()
                if (target != null && host == null && !userDisconnected) connect(target)
            } else {
                host = null
                setState(State.STARTING, null)
            }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, st: Int) {
            when (st) {
                BluetoothProfile.STATE_CONNECTED -> {
                    host = device
                    reconnectDelay = RECONNECT_MIN_MS
                    main.removeCallbacks(reconnect)
                    prefs.edit().putString("host", device.address).apply()
                    setState(State.CONNECTED, device)
                }
                BluetoothProfile.STATE_CONNECTING -> if (host == null) setState(State.CONNECTING, device)
                BluetoothProfile.STATE_DISCONNECTED -> if (host == null || host == device) {
                    host = null
                    io.post { buttons = 0; keyQueue.clear() }
                    setState(State.READY, null)
                    scheduleReconnect()
                }
            }
        }

        override fun onGetReport(device: BluetoothDevice, type: Byte, id: Byte, bufferSize: Int) {
            val size = when (id.toInt()) { ID_MOUSE -> 7; ID_KEYBOARD -> 8; ID_CONSUMER -> 2; ID_POINTER -> 5; else -> 0 }
            if (size > 0) hid?.replyReport(device, type, id, ByteArray(size))
            else hid?.reportError(device, BluetoothHidDevice.ERROR_RSP_INVALID_RPT_ID)
        }

        override fun onSetReport(device: BluetoothDevice, type: Byte, id: Byte, data: ByteArray) {
            hid?.reportError(device, BluetoothHidDevice.ERROR_RSP_SUCCESS)
        }
    }

    /** Flushes leftover motion; scheduled only while there is something to send (no idle wake-ups). */
    private val tick = Runnable {
        tickPending = false
        flushMotion()
        if (absPending) flushAbs()
    }

    private val reconnect = Runnable {
        if (stopped || userDisconnected || host != null) return@Runnable
        if (state != State.READY) return@Runnable
        lastHost()?.let { connect(it, auto = true) }
        reconnectDelay = (reconnectDelay * 2).coerceAtMost(RECONNECT_MAX_MS)
        scheduleReconnect()
    }

    // ------------------------------------------------------------------ lifecycle

    fun addListener(l: Listener) { listeners.add(l); main.post { l.onHidState(state, stateDevice) } }
    fun removeListener(l: Listener) { listeners.remove(l) }

    fun start() {
        val a = adapter ?: return setState(State.UNSUPPORTED, null)
        if (stopped || proxyRequested) return   // the system re-delivers the proxy after Bluetooth restarts
        proxyRequested = true
        setState(State.STARTING, null)
        val ok = try {
            a.getProfileProxy(ctx, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    hid = proxy as BluetoothHidDevice
                    register()
                }

                override fun onServiceDisconnected(profile: Int) {
                    // Bluetooth turned off: keep the proxy request; onServiceConnected fires again when it's back.
                    hid = null
                    host = null
                    setState(State.STARTING, null)
                }
            }, BluetoothProfile.HID_DEVICE)
        } catch (e: SecurityException) { false }
        if (!ok) { proxyRequested = false; setState(State.UNSUPPORTED, null) }
        else main.postDelayed({
            // Only give up if the HID service never showed up at all.
            if (hid == null && state == State.STARTING && a.isEnabled) setState(State.UNSUPPORTED, null)
        }, 10_000)
    }

    private fun register() {
        val sdp = BluetoothHidDeviceAppSdpSettings(
            "PocketMouse", "Phone mouse and keyboard", "PocketMouse",
            BluetoothHidDevice.SUBCLASS1_COMBO, REPORT_MAP
        )
        val qos = BluetoothHidDeviceAppQosSettings(
            BluetoothHidDeviceAppQosSettings.SERVICE_BEST_EFFORT, 800, 9, 0, 11250,
            BluetoothHidDeviceAppQosSettings.MAX
        )
        val ok = try {
            hid?.registerApp(sdp, null, qos, Executors.newSingleThreadExecutor(), callback) ?: false
        } catch (e: SecurityException) { false }
        if (!ok) {
            // Usually means the stack isn't ready yet, or a previous registration is still active. Retry.
            if (++registerTries <= 5) main.postDelayed({ if (hid != null && host == null) register() }, 2000L * registerTries)
            else setState(State.UNSUPPORTED, null)
        }
    }

    /** Fully turn off (user chose "Turn off"). */
    fun stop() {
        stopped = true
        main.removeCallbacks(reconnect)
        try {
            host?.let { hid?.disconnect(it) }
            hid?.unregisterApp()
            hid?.let { adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, it) }
        } catch (_: Exception) {}
        hid = null
        host = null
        thread.quitSafely()
        if (instance === this) instance = null
    }

    fun connect(device: BluetoothDevice, auto: Boolean = false) {
        if (!auto) { userDisconnected = false; reconnectDelay = RECONNECT_MIN_MS }
        try {
            host?.let { if (it != device) hid?.disconnect(it) }
            if (!auto) setState(State.CONNECTING, device)
            if (hid?.connect(device) != true && !auto) setState(State.READY, null)
        } catch (e: SecurityException) { if (!auto) setState(State.READY, null) }
    }

    fun disconnect() {
        userDisconnected = true
        main.removeCallbacks(reconnect)
        try { host?.let { hid?.disconnect(it) } } catch (_: SecurityException) {}
    }

    /** Called when the app comes to the front: try the last computer right away. */
    fun reconnectNow() {
        if (host == null && !userDisconnected && state == State.READY) {
            reconnectDelay = RECONNECT_MIN_MS
            main.removeCallbacks(reconnect)
            main.post(reconnect)
        }
    }

    private fun scheduleReconnect() {
        if (stopped || userDisconnected || lastHost() == null) return
        main.removeCallbacks(reconnect)
        main.postDelayed(reconnect, reconnectDelay)
    }

    fun lastHost(): BluetoothDevice? {
        val addr = prefs.getString("host", null) ?: return null
        return try { adapter?.bondedDevices?.firstOrNull { it.address == addr } } catch (_: SecurityException) { null }
    }

    private fun setState(s: State, d: BluetoothDevice?) {
        state = s
        stateDevice = d
        main.post { for (l in listeners) l.onHidState(s, d) }
    }

    // ------------------------------------------------------------------ mouse

    /** Sent right away, at most one report per [MIN_INTERVAL_MS]; leftovers go out on [tick]. */
    fun move(dx: Float, dy: Float) { io.post { mx += dx; my += dy; pump() } }

    /** [v] in wheel notches (positive = up), [h] in pan notches (positive = right). */
    fun scroll(v: Float, h: Float) { io.post { wheel += v; pan += h; pump() } }

    fun button(bit: Int, down: Boolean) {
        io.post {
            buttons = if (down) buttons or bit else buttons and bit.inv()
            // Button changes always go out immediately (with any pending motion) and are retried if lost.
            if (!sendMouseNow()) { mouseDirty = true; scheduleTick(MIN_INTERVAL_MS) }
        }
    }

    fun click(bit: Int) { button(bit, true); button(bit, false) }

    fun releaseAll() { io.post { if (buttons != 0) { buttons = 0; if (!sendMouseNow()) { mouseDirty = true; scheduleTick(MIN_INTERVAL_MS) } } } }

    /**
     * Laser mode: put the cursor at ([x], [y]), each 0..1 across the screen (absolute pointer,
     * report 4). Only the newest position is sent, at most 125 times a second.
     */
    fun pointTo(x: Float, y: Float) {
        io.post {
            absX = (x.coerceIn(0f, 1f) * 32767).toInt()
            absY = (y.coerceIn(0f, 1f) * 32767).toInt()
            absPending = true
            val wait = MIN_INTERVAL_MS - (SystemClock.uptimeMillis() - lastAbsSend)
            if (wait <= 0) flushAbs() else scheduleTick(wait)
        }
    }

    private fun flushAbs() {
        if (host == null) { absPending = false; return }
        lastAbsSend = SystemClock.uptimeMillis()
        // Buttons stay 0 here: clicks go through the normal mouse (report 1), so the two never disagree.
        val ok = send(ID_POINTER, byteArrayOf(0,
            (absX and 0xFF).toByte(), (absX shr 8 and 0xFF).toByte(),
            (absY and 0xFF).toByte(), (absY shr 8 and 0xFF).toByte()))
        if (ok) absPending = false else scheduleTick(MIN_INTERVAL_MS)
    }

    private fun pump() {
        val wait = MIN_INTERVAL_MS - (SystemClock.uptimeMillis() - lastMouseSend)
        if (wait <= 0) flushMotion() else scheduleTick(wait)
    }

    private fun scheduleTick(delay: Long) {
        if (tickPending) return
        tickPending = true
        io.postDelayed(tick, delay)
    }

    private fun flushMotion() {
        if (host == null) { mx = 0f; my = 0f; wheel = 0f; pan = 0f; mouseDirty = false; return }
        val ix = mx.toInt().coerceIn(-32767, 32767)
        val iy = my.toInt().coerceIn(-32767, 32767)
        val iw = wheel.toInt().coerceIn(-127, 127)
        val ip = pan.toInt().coerceIn(-127, 127)
        if (ix == 0 && iy == 0 && iw == 0 && ip == 0 && !mouseDirty) return
        if (sendMouse(ix, iy, iw, ip)) {
            mx -= ix; my -= iy; wheel -= iw; pan -= ip
            mouseDirty = false
        }
        // Something left (big move clipped, or the send failed)? Come back shortly.
        if (mouseDirty || mx.toInt() != 0 || my.toInt() != 0 || wheel.toInt() != 0 || pan.toInt() != 0) scheduleTick(MIN_INTERVAL_MS)
    }

    private fun sendMouseNow(): Boolean {
        val ix = mx.toInt().coerceIn(-32767, 32767)
        val iy = my.toInt().coerceIn(-32767, 32767)
        val ok = sendMouse(ix, iy, 0, 0)
        if (ok) { mx -= ix; my -= iy }
        return ok
    }

    private fun sendMouse(dx: Int, dy: Int, w: Int, p: Int): Boolean {
        lastMouseSend = SystemClock.uptimeMillis()
        return send(ID_MOUSE, byteArrayOf(
            buttons.toByte(),
            (dx and 0xFF).toByte(), (dx shr 8 and 0xFF).toByte(),
            (dy and 0xFF).toByte(), (dy shr 8 and 0xFF).toByte(),
            w.toByte(), p.toByte()
        ))
    }

    // ------------------------------------------------------------------ keyboard & media
    // Key presses go through a paced queue: if Bluetooth drops a "release" report the computer
    // would auto-repeat the key forever, so every report is retried until it's accepted.

    fun key(code: Int, mods: Int = 0) {
        io.post {
            enqueue(ID_KEYBOARD, byteArrayOf(mods.toByte(), 0, code.toByte(), 0, 0, 0, 0, 0))
            enqueue(ID_KEYBOARD, ByteArray(8))
        }
    }

    fun type(text: String) {
        io.post {
            for (ch in text) {
                val (code, shift) = Keymap.lookup(ch) ?: continue
                enqueue(ID_KEYBOARD, byteArrayOf((if (shift) Keymap.MOD_SHIFT else 0).toByte(), 0, code.toByte(), 0, 0, 0, 0, 0))
                enqueue(ID_KEYBOARD, ByteArray(8))
            }
        }
    }

    fun media(usage: Int) {
        io.post {
            enqueue(ID_CONSUMER, byteArrayOf((usage and 0xFF).toByte(), (usage shr 8 and 0xFF).toByte()))
            enqueue(ID_CONSUMER, ByteArray(2))
        }
    }

    private fun enqueue(id: Int, data: ByteArray) {
        if (host == null) return
        keyQueue.add(id to data)
        if (!keyPumpPending) { keyPumpPending = true; io.post(keyPump) }
    }

    private val keyPump: Runnable = object : Runnable {
        override fun run() {
            keyPumpPending = false
            val next = keyQueue.peekFirst() ?: return
            if (host == null) { keyQueue.clear(); return }
            if (send(next.first, next.second) || ++keyTries > 50) {
                keyQueue.pollFirst(); keyTries = 0
            }
            if (keyQueue.isNotEmpty()) { keyPumpPending = true; io.postDelayed(this, KEY_INTERVAL_MS) }
        }
    }

    private fun send(id: Int, data: ByteArray): Boolean {
        val h = host ?: return false
        return try { hid?.sendReport(h, id, data) == true } catch (_: SecurityException) { false }
    }

    companion object {
        /** 125 Hz, the report rate of a normal Bluetooth mouse. */
        private const val MIN_INTERVAL_MS = 8L
        private const val KEY_INTERVAL_MS = 8L
        private const val RECONNECT_MIN_MS = 2000L
        private const val RECONNECT_MAX_MS = 30_000L

        @Volatile private var instance: HidMouse? = null

        /** The app-wide instance (created on first use, or again after [stop]). */
        fun get(context: Context): HidMouse =
            instance ?: synchronized(this) { instance ?: HidMouse(context).also { instance = it } }

        fun current(): HidMouse? = instance

        const val LEFT = 1
        const val RIGHT = 2
        const val MIDDLE = 4

        const val ID_MOUSE = 1
        const val ID_KEYBOARD = 2
        const val ID_CONSUMER = 3
        const val ID_POINTER = 4

        const val MEDIA_PLAY = 0xCD
        const val MEDIA_NEXT = 0xB5
        const val MEDIA_PREV = 0xB6
        const val MEDIA_VOL_UP = 0xE9
        const val MEDIA_VOL_DOWN = 0xEA
        const val MEDIA_MUTE = 0xE2

        private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

        /** HID report descriptor: mouse (16-bit X/Y, wheel, pan), keyboard, consumer control, absolute pointer. */
        val REPORT_MAP: ByteArray = bytes(
            // ---- Mouse, report 1 ----
            0x05, 0x01, 0x09, 0x02, 0xA1, 0x01, 0x85, ID_MOUSE,
            0x09, 0x01, 0xA1, 0x00,
            0x05, 0x09, 0x19, 0x01, 0x29, 0x05, 0x15, 0x00, 0x25, 0x01,
            0x95, 0x05, 0x75, 0x01, 0x81, 0x02,           // 5 buttons
            0x95, 0x01, 0x75, 0x03, 0x81, 0x03,           // padding
            0x05, 0x01, 0x09, 0x30, 0x09, 0x31,
            0x16, 0x01, 0x80, 0x26, 0xFF, 0x7F,
            0x75, 0x10, 0x95, 0x02, 0x81, 0x06,           // X, Y int16 relative
            0x09, 0x38, 0x15, 0x81, 0x25, 0x7F,
            0x75, 0x08, 0x95, 0x01, 0x81, 0x06,           // wheel
            0x05, 0x0C, 0x0A, 0x38, 0x02, 0x15, 0x81, 0x25, 0x7F,
            0x75, 0x08, 0x95, 0x01, 0x81, 0x06,           // horizontal pan
            0xC0, 0xC0,
            // ---- Keyboard, report 2 ----
            0x05, 0x01, 0x09, 0x06, 0xA1, 0x01, 0x85, ID_KEYBOARD,
            0x05, 0x07, 0x19, 0xE0, 0x29, 0xE7, 0x15, 0x00, 0x25, 0x01,
            0x75, 0x01, 0x95, 0x08, 0x81, 0x02,           // modifiers
            0x95, 0x01, 0x75, 0x08, 0x81, 0x01,           // reserved
            0x95, 0x06, 0x75, 0x08, 0x15, 0x00, 0x25, 0x65,
            0x05, 0x07, 0x19, 0x00, 0x29, 0x65, 0x81, 0x00, // 6 keys
            0xC0,
            // ---- Consumer control, report 3 ----
            0x05, 0x0C, 0x09, 0x01, 0xA1, 0x01, 0x85, ID_CONSUMER,
            0x15, 0x00, 0x26, 0xFF, 0x03, 0x19, 0x00, 0x2A, 0xFF, 0x03,
            0x75, 0x10, 0x95, 0x01, 0x81, 0x00,
            0xC0,
            // ---- Absolute pointer (Laser mode), report 4: 3 buttons, X/Y 0..32767 across the screen ----
            0x05, 0x01, 0x09, 0x02, 0xA1, 0x01, 0x85, ID_POINTER,
            0x09, 0x01, 0xA1, 0x00,
            0x05, 0x09, 0x19, 0x01, 0x29, 0x03, 0x15, 0x00, 0x25, 0x01,
            0x95, 0x03, 0x75, 0x01, 0x81, 0x02,
            0x95, 0x01, 0x75, 0x05, 0x81, 0x03,
            0x05, 0x01, 0x09, 0x30, 0x09, 0x31,
            0x15, 0x00, 0x26, 0xFF, 0x7F,
            0x75, 0x10, 0x95, 0x02, 0x81, 0x02,           // X, Y absolute
            0xC0, 0xC0
        )
    }
}
