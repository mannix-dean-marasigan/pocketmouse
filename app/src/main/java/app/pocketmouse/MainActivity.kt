package app.pocketmouse

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.os.HandlerThread
import android.os.Handler
import android.view.inputmethod.BaseInputConnection
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.widget.ImageView
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sqrt

@SuppressLint("MissingPermission", "ClickableViewAccessibility", "SetTextI18n")
class MainActivity : Activity(), HidMouse.Listener, SensorEventListener, PadView.Listener, DeskTracker.Listener {

    private lateinit var hid: HidMouse
    private lateinit var prefs: SharedPreferences
    private lateinit var sensors: SensorManager
    private var gyro: Sensor? = null
    private var gravity: Sensor? = null

    private lateinit var status: TextView
    private lateinit var connectBtn: TextView
    private lateinit var pad: PadView
    private lateinit var kbd: EditText
    private lateinit var modeTabs: Map<String, TextView>
    private lateinit var desk: DeskTracker
    private lateinit var deskStatus: TextView
    private var resumed = false
    private var askingPermission = false
    private var deskConnectedHint = ""

    // settings (cached; prefs hold the truth)
    private var mode = "desk"
    private var deskSens = 50
    private var deskTorch = true
    private var airSens = 35; private var airDz = 15; private var airSmooth = 40; private var airAccel = 30
    private var tiltSens = 35; private var tiltDz = 30
    private var padSens = 45; private var padAccel = 50
    private var clutch = false; private var invX = false; private var invY = false
    private var natural = true; private var haptics = true

    // motion state
    private val up = floatArrayOf(0f, 0f, 1f)
    private var calX = 0f; private var calY = 0f; private var hasCal = false
    private var fx = 0f; private var fy = 0f
    private var lastGyroT = 0L; private var lastGravT = 0L
    private val bias = FloatArray(3)
    private val biasSum = FloatArray(3)
    private var biasLeft = 0
    private var touching = false
    private var dragLock = false

    // ------------------------------------------------------------------ setup

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        prefs = getSharedPreferences("pocketmouse", Context.MODE_PRIVATE)
        loadSettings()
        hid = HidMouse.get(this)
        hid.addListener(this)
        // "Turn off" from the notification closes the app too.
        val filter = IntentFilter(MouseService.ACTION_OFF)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(offReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(offReceiver, filter)
        sensors = getSystemService(SensorManager::class.java)
        gyro = sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        gravity = sensors.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        bias[0] = prefs.getFloat("bias0", 0f); bias[1] = prefs.getFloat("bias1", 0f); bias[2] = prefs.getFloat("bias2", 0f)

        status = findViewById(R.id.status)
        connectBtn = findViewById(R.id.connect)
        pad = findViewById(R.id.pad)
        kbd = findViewById(R.id.kbd)
        pad.listener = this
        desk = DeskTracker(this, this)
        deskStatus = findViewById(R.id.deskStatus)
        bindMouseButton(R.id.deskLeft, HidMouse.LEFT)
        bindMouseButton(R.id.deskRight, HidMouse.RIGHT)
        bindWheel(findViewById(R.id.deskWheel))
        desk.torch = deskTorch
        val light = findViewById<TextView>(R.id.deskLight)
        fun showLight() { light.text = if (deskTorch) "🔦 Light on" else "🔦 Light off"; light.isSelected = deskTorch }
        showLight()
        light.setOnClickListener {
            deskTorch = !deskTorch
            prefs.edit().putBoolean("desk_torch", deskTorch).apply()
            desk.torch = deskTorch
            showLight(); buzz(it)
        }

        modeTabs = mapOf("desk" to findViewById(R.id.modeDesk), "air" to findViewById(R.id.modeAir), "tilt" to findViewById(R.id.modeTilt), "pad" to findViewById(R.id.modePad))
        modeTabs.forEach { (m, v) -> v.setOnClickListener { setMode(m); buzz(it) } }
        setMode(mode)

        connectBtn.setOnClickListener { showConnectDialog() }
        findViewById<View>(R.id.settings).setOnClickListener { showSettings() }

        bindMouseButton(R.id.btnLeft, HidMouse.LEFT)
        bindMouseButton(R.id.btnMiddle, HidMouse.MIDDLE)
        bindMouseButton(R.id.btnRight, HidMouse.RIGHT)

        mapOf(R.id.kEsc to Keymap.ESC, R.id.kTab to Keymap.TAB, R.id.kLeft to Keymap.LEFT,
            R.id.kUp to Keymap.UP, R.id.kDown to Keymap.DOWN, R.id.kRight to Keymap.RIGHT,
            R.id.kEnter to Keymap.ENTER).forEach { (id, code) ->
            findViewById<View>(id).setOnClickListener { hid.key(code); buzz(it) }
        }
        findViewById<View>(R.id.kWin).setOnClickListener { hid.key(0, Keymap.MOD_GUI); buzz(it) }

        mapOf(R.id.mPrev to HidMouse.MEDIA_PREV, R.id.mPlay to HidMouse.MEDIA_PLAY, R.id.mNext to HidMouse.MEDIA_NEXT,
            R.id.mDown to HidMouse.MEDIA_VOL_DOWN, R.id.mUp to HidMouse.MEDIA_VOL_UP, R.id.mMute to HidMouse.MEDIA_MUTE
        ).forEach { (id, usage) -> findViewById<View>(id).setOnClickListener { hid.media(usage); buzz(it) } }

        findViewById<View>(R.id.tCal).setOnClickListener { calibrate(); buzz(it) }
        findViewById<View>(R.id.tHold).setOnClickListener { v ->
            dragLock = !dragLock
            v.isSelected = dragLock
            hid.button(HidMouse.LEFT, dragLock)
            toast(if (dragLock) "Left button held — move to drag" else "Released")
            buzz(v)
        }
        findViewById<View>(R.id.tKeys).setOnClickListener { v -> toggleKeyboard(!v.isSelected) }
        findViewById<View>(R.id.tMedia).setOnClickListener { v ->
            v.isSelected = !v.isSelected
            findViewById<View>(R.id.mediaRow).visibility = if (v.isSelected) View.VISIBLE else View.GONE
        }
        setupKeyboard()

        requestBluetooth()
    }

    private val offReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { finish() }
    }

    // Motion sensors run on their own thread (not the UI thread), and only the ones the mode needs.
    private val sensorThread = HandlerThread("pocketmouse-sensors").apply { start() }
    private val sensorHandler = Handler(sensorThread.looper)

    private fun updateSensors() {
        if (!::sensors.isInitialized) return
        sensors.unregisterListener(this)
        if (!resumed) return
        lastGyroT = 0; lastGravT = 0
        when (mode) {
            "air" -> {
                gyro?.let { sensors.registerListener(this, it, 5000, sensorHandler) }
                gravity?.let { sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME, sensorHandler) }
            }
            "tilt" -> gravity?.let { sensors.registerListener(this, it, 5000, sensorHandler) }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        updateDesk()
        updateSensors()
        hid.reconnectNow()
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        updateDesk()
        updateSensors()
        if (!dragLock) hid.releaseAll()
    }

    override fun onDestroy() {
        super.onDestroy()
        desk.stop()
        // The Bluetooth connection lives on in MouseService; only stop listening.
        hid.removeListener(this)
        try { unregisterReceiver(offReceiver) } catch (_: Exception) {}
        sensors.unregisterListener(this)
        sensorThread.quitSafely()
    }

    // ------------------------------------------------------------------ bluetooth & permissions

    private fun requestBluetooth() {
        if (hid.adapter == null) return onHidState(HidMouse.State.UNSUPPORTED, null)
        if (Build.VERSION.SDK_INT >= 31) {
            val want = mutableListOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)
            if (Build.VERSION.SDK_INT >= 33) want.add(Manifest.permission.POST_NOTIFICATIONS)
            val need = want
                .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
            if (need.isNotEmpty()) { askingPermission = true; return requestPermissions(need.toTypedArray(), REQ_PERMS) }
        }
        ensureEnabled()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        askingPermission = false
        val granted = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        when (requestCode) {
            REQ_PERMS -> {
                if (hasPermission()) ensureEnabled()
                else setStatus("PocketMouse needs the Nearby devices permission to act as a Bluetooth mouse. Tap Connect to try again.", R.color.warn)
                updateDesk()
            }
            REQ_CAMERA -> if (granted) updateDesk() else {
                deskStatus.text = "Desk mode needs the camera to see the desk, like an optical mouse sensor.\n\nTap Desk again to allow it, or use Air, Tilt or Pad."
                cameraDenied = true
            }
        }
    }

    private fun ensureEnabled() {
        val a = hid.adapter ?: return
        if (!a.isEnabled) {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_ENABLE)
        } else MouseService.start(this)
    }

    private fun hasPermission() = Build.VERSION.SDK_INT < 31 ||
        checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_ENABLE -> if (hid.adapter?.isEnabled == true) MouseService.start(this)
                else setStatus("Turn on Bluetooth to use PocketMouse", R.color.warn)
            REQ_DISCOVERABLE -> if (resultCode != RESULT_CANCELED) showPairHelp()
        }
    }

    override fun onHidState(state: HidMouse.State, device: BluetoothDevice?) {
        val name = device?.let { deviceName(it) } ?: ""
        when (state) {
            HidMouse.State.UNSUPPORTED -> setStatus("● This phone can't act as a Bluetooth mouse (the maker disabled it).", R.color.bad)
            HidMouse.State.STARTING -> setStatus("● Starting Bluetooth…", R.color.warn)
            HidMouse.State.READY -> setStatus("● Not connected — tap Connect", R.color.dim)
            HidMouse.State.CONNECTING -> setStatus("● Connecting to $name…", R.color.warn)
            HidMouse.State.CONNECTED -> setStatus("● Connected to $name", R.color.ok)
        }
        connectBtn.text = if (state == HidMouse.State.CONNECTED) "Switch" else "Connect"
        updateDesk()
    }

    private fun setStatus(text: String, color: Int) {
        status.text = text
        status.setTextColor(getColor(color))
    }

    private fun deviceName(d: BluetoothDevice): String =
        try { (if (Build.VERSION.SDK_INT >= 30) d.alias else null) ?: d.name ?: d.address } catch (_: SecurityException) { d.address }

    private fun showConnectDialog() {
        if (!hasPermission() || hid.state == HidMouse.State.STARTING && hid.adapter?.isEnabled != true) return requestBluetooth()
        if (hid.state == HidMouse.State.UNSUPPORTED) {
            return AlertDialog.Builder(this).setTitle("Not supported")
                .setMessage("This phone's Bluetooth doesn't allow apps to act as a mouse. That's set by the phone maker. PocketMouse needs Android 9+ with the Bluetooth HID Device profile.")
                .setPositiveButton("OK", null).show().let { }
        }
        val bonded = try { hid.adapter?.bondedDevices?.toList() ?: emptyList() } catch (_: SecurityException) { emptyList() }
        // Computers first: they're what people usually want.
        val list = bonded.sortedByDescending { it.bluetoothClass?.majorDeviceClass == android.bluetooth.BluetoothClass.Device.Major.COMPUTER }
        val labels = list.map { deviceName(it) + if (it == hid.host) "  ✓" else "" }.toMutableList()
        labels.add("➕  Pair a new computer…")
        if (hid.host != null) labels.add("✕  Disconnect")
        AlertDialog.Builder(this).setTitle("Connect to")
            .setItems(labels.toTypedArray()) { _, i ->
                when {
                    i < list.size -> hid.connect(list[i])
                    i == list.size -> pairNew()
                    else -> hid.disconnect()
                }
            }.show()
    }

    private fun pairNew() {
        @Suppress("DEPRECATION")
        startActivityForResult(
            Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120),
            REQ_DISCOVERABLE
        )
    }

    private fun showPairHelp() {
        val phone = try { hid.adapter?.name } catch (_: SecurityException) { null } ?: "this phone"
        AlertDialog.Builder(this).setTitle("Pair with your computer")
            .setMessage(
                "Your phone is visible for 2 minutes.\n\n" +
                "On the computer:\n" +
                "• Windows: Settings → Bluetooth & devices → Add device → Bluetooth\n" +
                "• Mac: System Settings → Bluetooth\n" +
                "• Chromebook / Linux: Bluetooth settings → Pair new device\n\n" +
                "Pick \"$phone\" and accept the code on both screens. It connects automatically — keep PocketMouse open."
            )
            .setPositiveButton("OK", null).show()
    }

    // ------------------------------------------------------------------ modes, settings

    private fun loadSettings() {
        mode = prefs.getString("mode", "desk") ?: "desk"
        deskSens = prefs.getInt("desk_sens", 50)
        deskTorch = prefs.getBoolean("desk_torch", true)
        airSens = prefs.getInt("air_sens", 35); airDz = prefs.getInt("air_dz", 15)
        airSmooth = prefs.getInt("air_smooth", 40); airAccel = prefs.getInt("air_accel", 30)
        tiltSens = prefs.getInt("tilt_sens", 35); tiltDz = prefs.getInt("tilt_dz", 30)
        padSens = prefs.getInt("pad_sens", 45); padAccel = prefs.getInt("pad_accel", 50)
        clutch = prefs.getBoolean("clutch", false); invX = prefs.getBoolean("invX", false)
        invY = prefs.getBoolean("invY", false); natural = prefs.getBoolean("natural", true)
        haptics = prefs.getBoolean("haptics", true)
    }

    private fun setMode(m: String) {
        if ((m == "air" && gyro == null)) {
            toast("No gyroscope on this phone — try Tilt or Pad")
            if (mode == "air") return setMode("pad")
            return
        }
        mode = m
        prefs.edit().putString("mode", m).apply()
        modeTabs.forEach { (k, v) -> v.isSelected = k == m }
        val isDesk = m == "desk"
        if (isDesk) cameraDenied = false
        findViewById<View>(R.id.deskPanel).visibility = if (isDesk) View.VISIBLE else View.GONE
        for (id in intArrayOf(R.id.pad, R.id.buttonsRow, R.id.toolsRow)) findViewById<View>(id).visibility = if (isDesk) View.GONE else View.VISIBLE
        if (isDesk) { findViewById<View>(R.id.keysRow).visibility = View.GONE; findViewById<View>(R.id.mediaRow).visibility = View.GONE }
        // Dim the screen in Desk mode: it's face-up under your hand and the flashlight is on.
        window.attributes = window.attributes.apply { screenBrightness = if (isDesk) 0.15f else -1f }
        updateDesk()
        updateSensors()
        fx = 0f; fy = 0f
        if (m == "tilt") { calX = up[0]; calY = up[1]; hasCal = true }
        pad.hint = when (m) {
            "desk" -> ""
            "air" -> "AIR MOUSE\nPoint the phone at the screen like a laser pointer.\nTap = click · two-finger tap = right click"
            "tilt" -> "TILT\nTilt the phone to glide the cursor.\nCalibrate = set your resting angle"
            else -> "TOUCHPAD\nDrag to move · tap to click\nTwo fingers: tap = right click, drag = scroll"
        }
    }

    private fun showSettings() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(8), dp(22), 0) }
        fun slider(label: String, key: String, value: Int, max: Int, fmt: (Int) -> String, set: (Int) -> Unit) {
            val t = TextView(this).apply { setTextColor(getColor(R.color.text)); text = "$label: ${fmt(value)}"; setPadding(0, dp(12), 0, 0) }
            val s = SeekBar(this).apply {
                this.max = max; progress = value
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                        val v = p.coerceAtLeast(if (key.endsWith("sens")) 1 else 0)
                        t.text = "$label: ${fmt(v)}"; set(v); prefs.edit().putInt(key, v).apply()
                    }
                    override fun onStartTrackingTouch(sb: SeekBar) {}
                    override fun onStopTrackingTouch(sb: SeekBar) {}
                })
            }
            box.addView(t); box.addView(s)
        }
        fun check(label: String, key: String, value: Boolean, set: (Boolean) -> Unit) {
            box.addView(CheckBox(this).apply {
                text = label; isChecked = value; setTextColor(getColor(R.color.text))
                setOnCheckedChangeListener { _, c -> set(c); prefs.edit().putBoolean(key, c).apply() }
            })
        }
        val pct: (Int) -> String = { "$it%" }
        val tenth: (Int) -> String = { String.format("%.1f", it / 10f) }
        when (mode) {
            "desk" -> {
                slider("Pointer speed", "desk_sens", deskSens, 100, { "$it" }) { deskSens = it }
                check("Flashlight (helps the camera see the desk)", "desk_torch", deskTorch) {
                    deskTorch = it; desk.torch = it
                    findViewById<TextView>(R.id.deskLight).let { l -> l.text = if (it) "🔦 Light on" else "🔦 Light off"; l.isSelected = it }
                }
            }
            "air" -> {
                slider("Pointer speed", "air_sens", airSens, 100, { "$it" }) { airSens = it }
                slider("Dead zone", "air_dz", airDz, 100, tenth) { airDz = it }
                slider("Smoothing", "air_smooth", airSmooth, 90, pct) { airSmooth = it }
                slider("Acceleration", "air_accel", airAccel, 100, pct) { airAccel = it }
                check("Move only while touching the pad", "clutch", clutch) { clutch = it }
            }
            "tilt" -> {
                slider("Pointer speed", "tilt_sens", tiltSens, 100, { "$it" }) { tiltSens = it }
                slider("Dead zone", "tilt_dz", tiltDz, 100, tenth) { tiltDz = it }
                check("Move only while touching the pad", "clutch", clutch) { clutch = it }
            }
            else -> {
                slider("Pointer speed", "pad_sens", padSens, 100, { "$it" }) { padSens = it }
                slider("Acceleration", "pad_accel", padAccel, 100, pct) { padAccel = it }
            }
        }
        check("Invert X", "invX", invX) { invX = it }
        check("Invert Y", "invY", invY) { invY = it }
        check("Natural scrolling", "natural", natural) { natural = it }
        check("Vibrate on click", "haptics", haptics) { haptics = it }
        val title = mapOf("desk" to "Desk mouse", "air" to "Air mouse", "tilt" to "Tilt", "pad" to "Touchpad")[mode]
        AlertDialog.Builder(this).setTitle("$title settings")
            .setView(android.widget.ScrollView(this).apply { addView(box) })
            .setPositiveButton("Done", null).show()
    }

    private fun calibrate() {
        when (mode) {
            "tilt" -> { calX = up[0]; calY = up[1]; hasCal = true; toast("Resting angle set") }
            "air" -> {
                biasSum.fill(0f); biasLeft = BIAS_SAMPLES
                toast("Hold the phone still for a second…")
            }
            else -> toast("This mode doesn't need calibrating")
        }
    }

    // ------------------------------------------------------------------ sensors

    override fun onSensorChanged(e: SensorEvent) {
        when (e.sensor.type) {
            Sensor.TYPE_GRAVITY, Sensor.TYPE_ACCELEROMETER -> {
                val n = sqrt(e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]).coerceAtLeast(0.1f)
                // light low-pass in case this is the raw accelerometer
                val a = if (e.sensor.type == Sensor.TYPE_GRAVITY) 1f else 0.15f
                for (i in 0..2) up[i] += (e.values[i] / n - up[i]) * a
                if (!hasCal) { calX = up[0]; calY = up[1]; hasCal = true }
                val dt = if (lastGravT == 0L) 0f else ((e.timestamp - lastGravT) / 1e9f).coerceAtMost(0.05f)
                lastGravT = e.timestamp
                if (mode == "tilt" && active()) tilt(dt)
            }
            Sensor.TYPE_GYROSCOPE -> {
                val dt = if (lastGyroT == 0L) 0f else ((e.timestamp - lastGyroT) / 1e9f).coerceAtMost(0.05f)
                lastGyroT = e.timestamp
                if (biasLeft > 0) {
                    for (i in 0..2) biasSum[i] += e.values[i]
                    if (--biasLeft == 0) {
                        for (i in 0..2) bias[i] = biasSum[i] / BIAS_SAMPLES
                        prefs.edit().putFloat("bias0", bias[0]).putFloat("bias1", bias[1]).putFloat("bias2", bias[2]).apply()
                        runOnUiThread { toast("Calibrated — drift removed") }
                    }
                    return
                }
                if (mode == "air" && active()) air(e.values, dt) else { fx = 0f; fy = 0f }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun active() = hid.host != null && !(clutch && !touching)

    private fun soft(v: Float, dz: Float) = sign(v) * (abs(v) - dz).coerceAtLeast(0f)

    /** Air mouse: gyro rate around "up" = left/right, around the phone's X axis = up/down. Works in any grip. */
    private fun air(w: FloatArray, dt: Float) {
        val deg = 57.29578f
        val wx = (w[0] - bias[0]) * deg
        val wy = (w[1] - bias[1]) * deg
        val wz = (w[2] - bias[2]) * deg
        val yaw = wx * up[0] + wy * up[1] + wz * up[2]
        val dz = airDz / 10f
        val k = airSmooth / 100f
        fx = fx * k + soft(-yaw, dz) * (1 - k)
        fy = fy * k + soft(-wx, dz) * (1 - k)
        val speed = hypot(fx, fy)
        val gain = airSens * 0.5f * (1 + airAccel / 100f * min(speed, 400f) / 60f)
        queueMove(fx * dt * gain, fy * dt * gain)
    }

    /** Tilt joystick (like the original Phouse): angle from the resting position sets speed. */
    private fun tilt(dt: Float) {
        val dz = tiltDz / 10f
        val ax = soft(-(up[0] - calX) * 57.3f, dz)
        val ay = soft((up[1] - calY) * 57.3f, dz)
        val f = { v: Float -> sign(v) * abs(v).pow(1.4f) }
        val gain = tiltSens * 0.2f
        queueMove(f(ax) * gain * dt, f(ay) * gain * dt)
    }

    private fun queueMove(dx: Float, dy: Float) = hid.move(if (invX) -dx else dx, if (invY) -dy else dy)

    // ------------------------------------------------------------------ pad

    override fun onPadMove(dxDp: Float, dyDp: Float, dtMs: Long) {
        if (mode != "pad") return
        val v = hypot(dxDp, dyDp) / dtMs
        // Laptop-touchpad feel: precise when slow, fast flicks cross the screen.
        val gain = padSens / 15f * (1 + padAccel / 100f * min(v, 3f) * 1.5f)
        queueMove(dxDp * gain, dyDp * gain)
    }

    override fun onPadScroll(dxDp: Float, dyDp: Float) {
        val k = if (natural) 1f / 30f else -1f / 30f   // ~30dp of finger per wheel notch
        hid.scroll(dyDp * k, -dxDp * k)
    }

    override fun onPadTap(fingers: Int) {
        hid.click(if (fingers >= 2) HidMouse.RIGHT else HidMouse.LEFT)
        buzz(pad)
    }

    override fun onPadTouch(down: Boolean) { touching = down; if (!down) { fx = 0f; fy = 0f } }

    private fun bindMouseButton(id: Int, bit: Int) {
        val v = findViewById<View>(id)
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (Build.VERSION.SDK_INT >= 30) view.requestUnbufferedDispatch(e)
                    view.isPressed = true; hid.button(bit, true); buzz(view)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false
                    if (!(bit == HidMouse.LEFT && dragLock)) hid.button(bit, false)
                }
            }
            true
        }
    }

    // ------------------------------------------------------------------ desk mode

    private var cameraDenied = false

    /** Run the camera only while Desk mode is on screen. */
    private fun updateDesk() {
        if (!::desk.isInitialized) return
        val want = mode == "desk" && resumed
        if (!want) { desk.stop(); return }
        if (hid.host == null) {
            // No point burning the camera and flashlight until a computer is listening.
            desk.stop()
            deskStatus.setTextColor(getColor(R.color.dim))
            deskStatus.text = "Connect to your computer first (tap Connect).\nThe camera and flashlight turn on once you're connected."
            return
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            if (!askingPermission && !cameraDenied) {
                askingPermission = true
                requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
            }
            return
        }
        desk.start()
    }

    override fun onDeskMove(dx: Float, dy: Float) {
        if (hid.host == null) return
        val gain = deskSens * 0.15f
        queueMove(dx * gain, dy * gain)
    }

    override fun onDeskStatus(surface: DeskTracker.Surface, fps: Int) {
        if (mode != "desk") return
        val host = if (hid.host == null) "\n\nNot connected yet: tap Connect first." else ""
        deskStatus.setTextColor(getColor(if (surface == DeskTracker.Surface.TRACKING) R.color.dim else R.color.warn))
        val dark = if (!deskTorch) " With the light off, the camera may be too dark: turn it on if tracking stops." else ""
        deskStatus.text = when (surface) {
            DeskTracker.Surface.STARTING -> "Starting the camera…"
            DeskTracker.Surface.TRACKING ->
                "● Tracking · $fps fps\nPhone flat, screen up, top away from you. Slide it like a mouse; lift to reposition.$host"
            DeskTracker.Surface.PLAIN ->
                "Can't see the desk texture.\nUse a mouse pad, wood, fabric or a matte surface. Glass and glossy white don't work.$dark$host"
            DeskTracker.Surface.NO_CAMERA ->
                "The camera couldn't start. Close other camera apps, or use Air, Tilt or Pad mode."
        }
    }

    override fun onDeskPreview(bitmap: Bitmap) {
        if (mode != "desk") return
        // Nearest-neighbour scaling so you can see the real pixels the tracker uses.
        findViewById<ImageView>(R.id.deskPreview).setImageDrawable(BitmapDrawable(resources, bitmap).apply { isFilterBitmap = false })
    }

    /** Scroll wheel: drag to scroll, tap for a middle click. */
    private fun bindWheel(v: View) {
        val d = resources.displayMetrics.density
        var lastY = 0f; var startT = 0L; var moved = 0f
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (Build.VERSION.SDK_INT >= 30) view.requestUnbufferedDispatch(e)
                    view.isPressed = true; lastY = e.y; startT = e.eventTime; moved = 0f
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = (e.y - lastY) / d; lastY = e.y; moved += abs(dy)
                    // ~18dp per notch, like the ridges on a real wheel
                    hid.scroll(dy / 18f * (if (natural) 1f else -1f), 0f)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false
                    if (e.actionMasked == MotionEvent.ACTION_UP && e.eventTime - startT < 250 && moved < 8) {
                        hid.click(HidMouse.MIDDLE); buzz(view)
                    }
                }
            }
            true
        }
    }

    // ------------------------------------------------------------------ keyboard

    private var resetting = false
    private var removedText = ""

    private fun setupKeyboard() {
        resetKbd()
        kbd.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {
                removedText = if (resetting) "" else s.subSequence(start, start + count).toString()
            }
            override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {
                if (resetting) return
                val added = s.subSequence(start, start + count).toString()
                // skip the part the keyboard merely re-wrote (autocorrect/composition)
                var p = 0
                while (p < removedText.length && p < added.length && removedText[p] == added[p]) p++
                repeat(removedText.length - p) { hid.key(Keymap.BACKSPACE) }
                if (p < added.length) hid.type(added.substring(p))
            }
            override fun afterTextChanged(s: Editable) {
                // Never reset while the keyboard is still composing a word, or it would retype it.
                if (!resetting && (s.length < 8 || s.length > 200) && BaseInputConnection.getComposingSpanStart(s) == -1) kbd.post { resetKbd() }
            }
        })
        kbd.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEND || event?.keyCode == KeyEvent.KEYCODE_ENTER) {
                if (event == null || event.action == KeyEvent.ACTION_DOWN) hid.key(Keymap.ENTER)
                true
            } else false
        }
        kbd.setOnKeyListener { _, code, ev ->
            if (ev.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (code) {
                KeyEvent.KEYCODE_DEL -> { hid.key(Keymap.BACKSPACE); true }
                KeyEvent.KEYCODE_ENTER -> { hid.key(Keymap.ENTER); true }
                else -> false
            }
        }
        kbd.setOnFocusChangeListener { _, has -> if (!has) toggleKeyboard(false) }
    }

    private fun resetKbd() {
        resetting = true
        kbd.setText(SENTINEL)
        kbd.setSelection(SENTINEL.length)
        resetting = false
    }

    private fun toggleKeyboard(on: Boolean) {
        val btn = findViewById<View>(R.id.tKeys)
        btn.isSelected = on
        findViewById<View>(R.id.keysRow).visibility = if (on) View.VISIBLE else View.GONE
        val imm = getSystemService(InputMethodManager::class.java)
        if (on) {
            resetKbd()
            kbd.requestFocus()
            kbd.post { imm.showSoftInput(kbd, InputMethodManager.SHOW_IMPLICIT) }
        } else {
            imm.hideSoftInputFromWindow(kbd.windowToken, 0)
            kbd.clearFocus()
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun buzz(v: View) {
        if (haptics) v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP, HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING)
    }

    private var toast: Toast? = null
    private fun toast(msg: String) {
        toast?.cancel()
        toast = Toast.makeText(this, msg, Toast.LENGTH_SHORT).also { it.show() }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val REQ_PERMS = 1
        private const val REQ_ENABLE = 2
        private const val REQ_DISCOVERABLE = 3
        private const val REQ_CAMERA = 4
        private const val BIAS_SAMPLES = 150
        private val SENTINEL = " ".repeat(32)
    }
}
