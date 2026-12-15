package app.pocketmouse

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Range
import android.util.Size

/**
 * Desk mode: the back camera (with the flashlight on) looks at the desk under the phone,
 * and [OpticalFlow] turns the texture movement into cursor movement, like an optical mouse.
 *
 * Camera setup aims for sharp, steady frames: fixed frame rate, closest focus, no stabilisation
 * or heavy processing, and (where the phone allows manual exposure) a short shutter of at most
 * [MAX_EXPOSURE_NS] so the desk doesn't smear while the phone moves. When the phone sits still
 * for a few seconds the frame rate drops to save battery, and comes back on the first movement.
 */
@SuppressLint("MissingPermission")
class DeskTracker(context: Context, private val listener: Listener) {

    enum class Surface { STARTING, TRACKING, PLAIN, NO_CAMERA }

    interface Listener {
        /** Phone movement in grid pixels, already in screen directions (right = +x, away from you = -y). */
        fun onDeskMove(dx: Float, dy: Float)
        fun onDeskStatus(surface: Surface, fps: Int)
        /** What the camera sees (96x96 grey), about 8 times a second. */
        fun onDeskPreview(bitmap: Bitmap)
    }

    private val ctx = context.applicationContext
    private val manager = ctx.getSystemService(CameraManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    /** Bumped on every start/stop: callbacks from an older camera session check it and bail out. */
    @Volatile private var generation = 0

    // ---- everything below is used on the camera thread only (except [running]/[torch])
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private val flow = OpticalFlow()
    private var sensorOrientation = 90
    private var buf = ByteArray(0)

    private var requestBuilder: CaptureRequest.Builder? = null
    private var hasFlash = false
    private var manualOk = false
    private var isoRange: Range<Int>? = null
    private var fastFps: Range<Int>? = null
    private var slowFps: Range<Int>? = null
    private var fastFrameNs = 0L

    // exposure: settle on auto with the torch on, then switch to a short manual shutter (or lock AE)
    private var settleFrames = 0
    private var exposureFixed = false
    private var manualExposure = 0L
    private var manualIso = 0

    // idle frame-rate drop
    private var lastMotion = 0L
    private var idle = false

    // status reporting
    private var frames = 0
    private var okFrames = 0
    private var windowStart = 0L

    // preview (two bitmaps, alternated, so the UI never draws one while it's being rewritten)
    private val pixels = IntArray(OpticalFlow.N * OpticalFlow.N)
    private val previews = Array(2) { Bitmap.createBitmap(OpticalFlow.N, OpticalFlow.N, Bitmap.Config.ARGB_8888) }
    private var previewIndex = 0
    private var rx = 0f
    private var ry = 0f

    @Volatile var running = false
        private set

    /** Flashlight on/off; can be changed while running (exposure re-settles for the new light). */
    @Volatile var torch = true
        set(v) { field = v; handler?.post { resettle(); applyRequest() } }

    fun start() {
        if (running) return
        running = true
        val gen = ++generation
        val t = HandlerThread("pocketmouse-desk").apply { start() }
        val h = Handler(t.looper)
        thread = t
        handler = h
        report(Surface.STARTING, 0)
        h.post { open(gen, h) }
    }

    private fun open(gen: Int, h: Handler) {
        if (gen != generation) return
        flow.reset()
        resettle()
        lastMotion = SystemClock.elapsedRealtime(); idle = false
        frames = 0; okFrames = 0; windowStart = 0L
        try {
            // The desk is millimetres away: use the back camera that focuses closest (macro/ultra-wide
            // on many phones), falling back to the first back camera.
            val back = manager.cameraIdList.filter {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            }
            val id = back.maxByOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            } ?: return fail(gen)
            val ch = manager.getCameraCharacteristics(id)
            sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return fail(gen)
            val size = pickSize(map.getOutputSizes(ImageFormat.YUV_420_888) ?: return fail(gen))
            val ranges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            fastFps = pickFastFps(ranges)
            slowFps = pickSlowFps(ranges)
            fastFrameNs = 1_000_000_000L / (fastFps?.upper ?: 30)
            val minFocus = ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            hasFlash = ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            val caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            manualOk = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
            isoRange = ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val ois = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)
            val nr = ch.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: IntArray(0)
            val edge = ch.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: IntArray(0)

            val r = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 3)
            reader = r
            r.setOnImageAvailableListener({ if (gen == generation) onFrame(it) }, h)

            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) {
                    if (gen != generation) { cam.close(); return }
                    camera = cam
                    try {
                        @Suppress("DEPRECATION")
                        cam.createCaptureSession(listOf(r.surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                if (gen != generation) { s.close(); return }
                                session = s
                                try {
                                    requestBuilder = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                        addTarget(r.surface)
                                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                        if (minFocus > 0f) {
                                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                                            set(CaptureRequest.LENS_FOCUS_DISTANCE, minFocus)
                                        }
                                        // Stabilisation fights small movements; heavy processing adds delay.
                                        set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                                        if (ois.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF))
                                            set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
                                        if (nr.contains(CaptureRequest.NOISE_REDUCTION_MODE_FAST))
                                            set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
                                        if (edge.contains(CaptureRequest.EDGE_MODE_OFF))
                                            set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                                    }
                                    applyRequest()
                                } catch (e: Exception) { fail(gen) }
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) { fail(gen) }
                        }, h)
                    } catch (e: Exception) { fail(gen) }
                }
                override fun onDisconnected(cam: CameraDevice) { cam.close(); if (gen == generation) fail(gen) }
                override fun onError(cam: CameraDevice, error: Int) { cam.close(); if (gen == generation) fail(gen) }
            }, h)
        } catch (e: Exception) {
            fail(gen)
        }
    }

    fun stop() {
        if (!running) return
        running = false
        generation++
        val h = handler
        val t = thread
        handler = null; thread = null
        h?.post {
            closeCamera()
            t?.quitSafely()
        } ?: t?.quitSafely()
    }

    private fun closeCamera() {
        try { session?.close() } catch (_: Exception) {}
        try { camera?.close() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        session = null; camera = null; reader = null; requestBuilder = null
    }

    /** Camera lost (another app took it, error...): clean up so the next [start] works again. */
    private fun fail(gen: Int) {
        if (gen != generation) return
        closeCamera()
        running = false
        generation++
        val t = thread
        handler = null; thread = null
        t?.quitSafely()
        report(Surface.NO_CAMERA, 0)
    }

    private fun resettle() {
        settleFrames = 0
        exposureFixed = false
    }

    /** Builds and sends the repeating request from the current torch / exposure / idle state. */
    private fun applyRequest() {
        val b = requestBuilder ?: return
        val s = session ?: return
        b.set(CaptureRequest.FLASH_MODE, if (torch && hasFlash) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
        if (exposureFixed && manualOk) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, manualExposure)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, manualIso)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, if (idle) IDLE_FRAME_NS else fastFrameNs)
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            b.set(CaptureRequest.CONTROL_AE_LOCK, exposureFixed)
            (if (idle) slowFps ?: fastFps else fastFps)?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        }
        try {
            s.setRepeatingRequest(b.build(), captureCallback, handler)
        } catch (_: Exception) { fail(generation) }
    }

    /** Watches auto-exposure settle, then fixes it so brightness can't drift (which would look like a lift). */
    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, req: CaptureRequest, result: TotalCaptureResult) {
            if (exposureFixed || ++settleFrames < SETTLE_FRAMES) return
            val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            val range = isoRange
            if (manualOk && exp != null && iso != null && range != null && exp > 0) {
                // Same brightness, shorter shutter: trade exposure time for sensor gain.
                manualExposure = minOf(exp, MAX_EXPOSURE_NS)
                manualIso = (iso.toLong() * exp / manualExposure).toInt().coerceIn(range.lower, range.upper)
            }
            exposureFixed = true
            flow.reset()   // brightness may step once when exposure switches
            applyRequest()
        }
    }

    private fun onFrame(r: ImageReader) {
        val image = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return
        try {
            val plane = image.planes[0]
            val b = plane.buffer
            if (buf.size < b.remaining()) buf = ByteArray(b.remaining())
            b.get(buf, 0, b.remaining())
            val res = flow.process(buf, image.width, image.height, plane.rowStride)
            val now = SystemClock.elapsedRealtime()
            if (res.ok) {
                okFrames++
                if (res.dx != 0f || res.dy != 0f) {
                    // Cursor moves opposite to the desk texture, rotated from sensor to screen axes.
                    rotate(-res.dx, -res.dy)
                    listener.onDeskMove(rx, ry)
                    lastMotion = now
                    if (idle) { idle = false; applyRequest() }
                }
            }
            if (!idle && exposureFixed && now - lastMotion > IDLE_AFTER_MS) { idle = true; applyRequest() }
            if (frames % 8 == 0) sendPreview()
            frames++
            if (windowStart == 0L) windowStart = now
            if (now - windowStart >= 500) {
                val fps = (frames * 1000 / (now - windowStart)).toInt()
                // Movement frames are the real signal; a still phone on a good surface also counts as ok.
                val surface = if (!res.lifted && (okFrames * 3 >= frames || res.contrast >= 0.5f)) Surface.TRACKING else Surface.PLAIN
                report(surface, fps)
                frames = 0; okFrames = 0; windowStart = now
            }
        } finally {
            image.close()
        }
    }

    private fun sendPreview() {
        val img = flow.image
        val n = OpticalFlow.N
        val o = (sensorOrientation % 360 + 360) % 360
        // Rotate to how the phone sees it, so the picture moves the same way as the phone.
        for (yy in 0 until n) for (xx in 0 until n) {
            val i = when (o) {
                90 -> (n - 1 - xx) * n + yy
                180 -> (n - 1 - yy) * n + (n - 1 - xx)
                270 -> xx * n + (n - 1 - yy)
                else -> yy * n + xx
            }
            val v = img[i].toInt().coerceIn(0, 255)
            pixels[yy * n + xx] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val bmp = previews[previewIndex]
        previewIndex = 1 - previewIndex
        bmp.setPixels(pixels, 0, n, 0, 0, n, n)
        val gen = generation
        main.post { if (gen == generation) listener.onDeskPreview(bmp) }
    }

    /** Rotate a vector from camera-sensor axes to the phone's portrait screen axes (into [rx], [ry]). */
    private fun rotate(x: Float, y: Float) {
        when ((sensorOrientation % 360 + 360) % 360) {
            90 -> { rx = -y; ry = x }
            180 -> { rx = -x; ry = -y }
            270 -> { rx = y; ry = -x }
            else -> { rx = x; ry = y }
        }
    }

    private fun report(s: Surface, fps: Int) {
        main.post { listener.onDeskStatus(s, fps) }
    }

    private fun pickSize(sizes: Array<Size>): Size {
        // Small frames are plenty (the image is reduced to 96x96) and keep the frame rate high.
        val ok = sizes.filter { it.width >= 320 && it.height >= 240 }.minByOrNull { it.width * it.height }
        return ok ?: sizes.maxByOrNull { it.width * it.height }!!
    }

    /** Highest frame rate, preferring a fixed range (e.g. 60-60 over 15-60) so it never slows down in the dark. */
    private fun pickFastFps(ranges: Array<Range<Int>>?): Range<Int>? =
        ranges?.maxWithOrNull(compareBy<Range<Int>> { it.upper }.thenBy { it.lower })

    /** About 15 fps for when the phone sits still. */
    private fun pickSlowFps(ranges: Array<Range<Int>>?): Range<Int>? =
        ranges?.filter { it.upper in 10..20 }?.maxWithOrNull(compareBy<Range<Int>> { it.lower })

    companion object {
        private const val MAX_EXPOSURE_NS = 2_000_000L     // 2 ms: sharp frames while sliding
        private const val IDLE_FRAME_NS = 66_666_666L      // 15 fps when still
        private const val IDLE_AFTER_MS = 5000L
        private const val SETTLE_FRAMES = 20
    }
}
