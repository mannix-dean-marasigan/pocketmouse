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
import java.util.concurrent.Executors

/**
 * Turns the phone into a Bluetooth HID mouse + keyboard + media remote.
 * The computer needs no software: it sees a normal Bluetooth input device.
 *
 * All report state lives on one background thread ([io]); public methods just post to it,
 * so callers on the UI or sensor threads never block on Bluetooth.
 */
@SuppressLint("MissingPermission")
class HidMouse(context: Context, private val listener: Listener) {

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

    private var hid: BluetoothHidDevice? = null
    @Volatile var host: BluetoothDevice? = null
        private set
    @Volatile var state = State.STARTING
        private set

    // ---- report state (io thread only) ----
    private var mx = 0f
    private var my = 0f
    private var wheel = 0f
    private var pan = 0f
    private var buttons = 0
    private var lastSend = 0L

    private val callback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            if (registered) {
                if (host == null) setState(State.READY, null)
                val target = pluggedDevice ?: lastHost()
                if (target != null && host == null) connect(target)
            } else {
                host = null
                setState(State.STARTING, null)
            }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, st: Int) {
            when (st) {
                BluetoothProfile.STATE_CONNECTED -> {
                    host = device
                    prefs.edit().putString("host", device.address).apply()
                    setState(State.CONNECTED, device)
                }
                BluetoothProfile.STATE_CONNECTING -> if (host == null) setState(State.CONNECTING, device)
                BluetoothProfile.STATE_DISCONNECTED -> if (host == null || host == device) {
                    host = null
                    io.post { buttons = 0 }
                    setState(State.READY, null)
                }
            }
        }

        override fun onGetReport(device: BluetoothDevice, type: Byte, id: Byte, bufferSize: Int) {
            val size = when (id.toInt()) { ID_MOUSE -> 7; ID_KEYBOARD -> 8; ID_CONSUMER -> 2; else -> 0 }
            if (size > 0) hid?.replyReport(device, type, id, ByteArray(size))
            else hid?.reportError(device, BluetoothHidDevice.ERROR_RSP_INVALID_RPT_ID)
        }

        override fun onSetReport(device: BluetoothDevice, type: Byte, id: Byte, data: ByteArray) {
            hid?.reportError(device, BluetoothHidDevice.ERROR_RSP_SUCCESS)
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (SystemClock.uptimeMillis() - lastSend >= MIN_INTERVAL_MS) flushMotion()
            io.postDelayed(this, 4)
        }
    }

    // ------------------------------------------------------------------ lifecycle

    fun start() {
        val a = adapter ?: return setState(State.UNSUPPORTED, null)
        if (hid != null) return
        setState(State.STARTING, null)
        val ok = a.getProfileProxy(ctx, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                hid = proxy as BluetoothHidDevice
                register()
            }

            override fun onServiceDisconnected(profile: Int) {
                hid = null
                host = null
                setState(State.STARTING, null)
            }
        }, BluetoothProfile.HID_DEVICE)
        if (!ok) setState(State.UNSUPPORTED, null)
        else main.postDelayed({ if (hid == null) setState(State.UNSUPPORTED, null) }, 5000)
        io.removeCallbacks(tick)
        io.post(tick)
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
        if (!ok) setState(State.UNSUPPORTED, null)
    }

    fun stop() {
        io.removeCallbacks(tick)
        try {
            host?.let { hid?.disconnect(it) }
            hid?.unregisterApp()
            hid?.let { adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, it) }
        } catch (_: Exception) {}
        hid = null
        host = null
        thread.quitSafely()
    }

    fun connect(device: BluetoothDevice) {
        try {
            host?.let { if (it != device) hid?.disconnect(it) }
            setState(State.CONNECTING, device)
            if (hid?.connect(device) != true) setState(State.READY, null)
        } catch (e: SecurityException) { setState(State.READY, null) }
    }

    fun disconnect() {
        try { host?.let { hid?.disconnect(it) } } catch (_: SecurityException) {}
    }

    fun lastHost(): BluetoothDevice? {
        val addr = prefs.getString("host", null) ?: return null
        return try { adapter?.bondedDevices?.firstOrNull { it.address == addr } } catch (_: SecurityException) { null }
    }

    private fun setState(s: State, d: BluetoothDevice?) {
        state = s
        main.post { listener.onHidState(s, d) }
    }

    // ------------------------------------------------------------------ mouse

    /** Sent right away (no waiting for a timer), at most one report per [MIN_INTERVAL_MS] so the Bluetooth queue never backs up. */
    fun move(dx: Float, dy: Float) {
        io.post {
            mx += dx; my += dy
            if (SystemClock.uptimeMillis() - lastSend >= MIN_INTERVAL_MS) flushMotion()
        }
    }

    /** [v] in wheel notches (positive = up), [h] in pan notches (positive = right). */
    fun scroll(v: Float, h: Float) {
        io.post {
            wheel += v; pan += h
            if (SystemClock.uptimeMillis() - lastSend >= MIN_INTERVAL_MS) flushMotion()
        }
    }

    fun button(bit: Int, down: Boolean) {
        io.post {
            flushMotion()
            buttons = if (down) buttons or bit else buttons and bit.inv()
            sendMouse(0, 0, 0, 0)
        }
    }

    fun click(bit: Int) { button(bit, true); button(bit, false) }

    fun releaseAll() { io.post { if (buttons != 0) { buttons = 0; sendMouse(0, 0, 0, 0) } } }

    private fun flushMotion() {
        var ix = mx.toInt().coerceIn(-32767, 32767)
        var iy = my.toInt().coerceIn(-32767, 32767)
        val iw = wheel.toInt().coerceIn(-127, 127)
        val ip = pan.toInt().coerceIn(-127, 127)
        mx -= ix; my -= iy; wheel -= iw; pan -= ip
        if (host == null) { mx = 0f; my = 0f; wheel = 0f; pan = 0f; return }
        if (ix != 0 || iy != 0 || iw != 0 || ip != 0) sendMouse(ix, iy, iw, ip)
    }

    private fun sendMouse(dx: Int, dy: Int, w: Int, p: Int) {
        lastSend = SystemClock.uptimeMillis()
        send(ID_MOUSE, byteArrayOf(
            buttons.toByte(),
            (dx and 0xFF).toByte(), (dx shr 8 and 0xFF).toByte(),
            (dy and 0xFF).toByte(), (dy shr 8 and 0xFF).toByte(),
            w.toByte(), p.toByte()
        ))
    }

    // ------------------------------------------------------------------ keyboard & media

    fun key(code: Int, mods: Int = 0) {
        io.post {
            send(ID_KEYBOARD, byteArrayOf(mods.toByte(), 0, code.toByte(), 0, 0, 0, 0, 0))
            send(ID_KEYBOARD, ByteArray(8))
        }
    }

    fun type(text: String) {
        io.post {
            for (ch in text) {
                val (code, shift) = Keymap.lookup(ch) ?: continue
                send(ID_KEYBOARD, byteArrayOf((if (shift) Keymap.MOD_SHIFT else 0).toByte(), 0, code.toByte(), 0, 0, 0, 0, 0))
                send(ID_KEYBOARD, ByteArray(8))
            }
        }
    }

    fun media(usage: Int) {
        io.post {
            send(ID_CONSUMER, byteArrayOf((usage and 0xFF).toByte(), (usage shr 8 and 0xFF).toByte()))
            send(ID_CONSUMER, ByteArray(2))
        }
    }

    private fun send(id: Int, data: ByteArray) {
        val h = host ?: return
        try { hid?.sendReport(h, id, data) } catch (_: SecurityException) {}
    }

    companion object {
        /** 125 Hz, the report rate of a normal Bluetooth mouse. */
        private const val MIN_INTERVAL_MS = 8L

        const val LEFT = 1
        const val RIGHT = 2
        const val MIDDLE = 4

        const val ID_MOUSE = 1
        const val ID_KEYBOARD = 2
        const val ID_CONSUMER = 3

        const val MEDIA_PLAY = 0xCD
        const val MEDIA_NEXT = 0xB5
        const val MEDIA_PREV = 0xB6
        const val MEDIA_VOL_UP = 0xE9
        const val MEDIA_VOL_DOWN = 0xEA
        const val MEDIA_MUTE = 0xE2

        private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

        /** HID report descriptor: mouse (16-bit X/Y, wheel, pan), keyboard, consumer control. */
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
            0xC0
        )
    }
}
