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
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private val flow = OpticalFlow()
    private var sensorOrientation = 90
    private var buf = ByteArray(0)

    // status reporting
    private var frames = 0
    private var okFrames = 0
    private var windowStart = 0L
    private var lastSurface = Surface.STARTING

    @Volatile var running = false
        private set

    /** Flashlight on/off; can be changed while running. */
    var torch = true
        set(v) { field = v; handler?.post { applyRequest() } }

    private var requestBuilder: CaptureRequest.Builder? = null
    private var hasFlash = false
    private val pixels = IntArray(OpticalFlow.N * OpticalFlow.N)

    fun start() {
        if (running) return
        running = true
        val t = HandlerThread("pocketmouse-desk").apply { start() }
        thread = t
        handler = Handler(t.looper)
        report(Surface.STARTING, 0)
        try {
            // The desk is millimetres away: use the back camera that focuses closest (macro/ultra-wide
            // on many phones), falling back to the first back camera.
            val back = manager.cameraIdList.filter {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            }
            val id = back.maxByOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            } ?: return fail()
            val ch = manager.getCameraCharacteristics(id)
            sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return fail()
            val size = pickSize(map.getOutputSizes(ImageFormat.YUV_420_888) ?: return fail())
            val fps = pickFps(ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES))
            val minFocus = ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            hasFlash = manager.cameraIdList.any { cid ->
                manager.getCameraCharacteristics(cid).let {
                    it.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK &&
                        it.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                }
            } && ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true

            val r = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 3)
            reader = r
            r.setOnImageAvailableListener({ onFrame(it) }, handler)

            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) {
                    if (!running) { cam.close(); return }
                    camera = cam
                    @Suppress("DEPRECATION")
                    cam.createCaptureSession(listOf(r.surface), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            if (!running) { s.close(); return }
                            session = s
                            requestBuilder = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(r.surface)
                                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                                if (fps != null) set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps)
                                if (minFocus > 0f) {
                                    // Focus as close as the lens allows: the desk is millimetres away.
                                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                                    set(CaptureRequest.LENS_FOCUS_DISTANCE, minFocus)
                                }
                            }
                            applyRequest()
                        }
                        override fun onConfigureFailed(s: CameraCaptureSession) { fail() }
                    }, handler)
                }
                override fun onDisconnected(cam: CameraDevice) { cam.close(); camera = null }
                override fun onError(cam: CameraDevice, error: Int) { cam.close(); camera = null; fail() }
            }, handler)
        } catch (e: Exception) {
            fail()
        }
    }

    fun stop() {
        if (!running) return
        running = false
        val h = handler
        val t = thread
        h?.post {
            try { session?.close() } catch (_: Exception) {}
            try { camera?.close() } catch (_: Exception) {}
            try { reader?.close() } catch (_: Exception) {}
            session = null; camera = null; reader = null; requestBuilder = null
            t?.quitSafely()
        }
        handler = null; thread = null
        flow.reset()
    }

    private fun applyRequest() {
        val b = requestBuilder ?: return
        val s = session ?: return
        b.set(CaptureRequest.FLASH_MODE, if (torch && hasFlash) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
        try { s.setRepeatingRequest(b.build(), null, handler) } catch (_: Exception) { fail() }
    }

    private fun fail() {
        report(Surface.NO_CAMERA, 0)
    }

    private fun onFrame(r: ImageReader) {
        val image = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return
        try {
            val plane = image.planes[0]
            val b = plane.buffer
            if (buf.size < b.remaining()) buf = ByteArray(b.remaining())
            b.get(buf, 0, b.remaining())
            val res = flow.process(buf, image.width, image.height, plane.rowStride)
            if (res.ok) {
                okFrames++
                // Cursor moves opposite to the desk texture, rotated from sensor to screen axes.
                val (sx, sy) = rotate(-res.dx, -res.dy)
                listener.onDeskMove(sx, sy)
            }
            if (frames % 8 == 0) sendPreview()
            frames++
            val now = SystemClock.elapsedRealtime()
            if (windowStart == 0L) windowStart = now
            if (now - windowStart >= 500) {
                val fps = (frames * 1000 / (now - windowStart)).toInt()
                // Movement frames are the real signal; a still phone on a good surface also counts as ok.
                val surface = if (okFrames * 3 >= frames || res.contrast >= 0.5f) Surface.TRACKING else Surface.PLAIN
                report(surface, fps)
                frames = 0; okFrames = 0; windowStart = now
            }
        } finally {
            image.close()
        }
    }

    private var previewCount = 0
    private fun sendPreview() {
        val img = flow.image
        val n = OpticalFlow.N
        // Rotate to how the phone sees it, so the picture moves the same way as the phone.
        for (yy in 0 until n) for (xx in 0 until n) {
            val (sx, sy) = when ((sensorOrientation % 360 + 360) % 360) {
                90 -> yy to (n - 1 - xx)
                180 -> (n - 1 - xx) to (n - 1 - yy)
                270 -> (n - 1 - yy) to xx
                else -> xx to yy
            }
            val v = img[sy * n + sx].toInt().coerceIn(0, 255)
            pixels[yy * n + xx] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val bmp = Bitmap.createBitmap(pixels, n, n, Bitmap.Config.ARGB_8888)
        previewCount++
        main.post { if (running) listener.onDeskPreview(bmp) }
    }

    /** Rotate a vector from camera-sensor axes to the phone's portrait screen axes. */
    private fun rotate(x: Float, y: Float): Pair<Float, Float> = when ((sensorOrientation % 360 + 360) % 360) {
        90 -> -y to x
        180 -> -x to -y
        270 -> y to -x
        else -> x to y
    }

    private fun report(s: Surface, fps: Int) {
        lastSurface = s
        main.post { listener.onDeskStatus(s, fps) }
    }

    private fun pickSize(sizes: Array<Size>): Size {
        // Small frames are plenty (the image is reduced to 96x96) and keep the frame rate high.
        val ok = sizes.filter { it.width >= 320 && it.height >= 240 }.minByOrNull { it.width * it.height }
        return ok ?: sizes.maxByOrNull { it.width * it.height }!!
    }

    private fun pickFps(ranges: Array<Range<Int>>?): Range<Int>? =
        ranges?.maxWithOrNull(compareBy<Range<Int>> { it.upper }.thenBy { it.lower })
}
