package app.pocketmouse

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * What an optical mouse sensor does: compare each camera frame of the desk with the
 * previous one and report how far the texture moved.
 *
 * Frames are reduced to a 96x96 grey grid. The fixed flashlight glare and lens shading are
 * learned and removed, the image is high-pass filtered, then matched with a coarse-to-fine
 * block search centred on the predicted motion (so fast, smooth moves stay tracked),
 * plus a sub-pixel fit.
 */
class OpticalFlow {

    /** Reused every frame (no allocations at 60 fps). */
    class Result {
        var dx = 0f; var dy = 0f; var ok = false; var contrast = 0f; var brightness = 0f
        /** The phone is lifted off the desk: hold the cursor still. */
        var lifted = false
    }

    private val result = Result()

    /** Latest downsampled camera frame (0..255), for the on-screen preview. */
    val image = FloatArray(N * N)
    private val corr = FloatArray(N * N)
    private val tmp = FloatArray(N * N)
    private val smooth = FloatArray(N * N)
    private val bg = FloatArray(N * N)
    private var hasBg = false
    private var cur = FloatArray(N * N)
    private var prev = FloatArray(N * N)
    private var hasPrev = false
    private val cur2 = FloatArray(H * H)
    private val prev2 = FloatArray(H * H)
    private val integral = FloatArray((N + 1) * (N + 1))
    private val coarseCosts = FloatArray((2 * R + 1) * (2 * R + 1))
    private val sorted = FloatArray(coarseCosts.size)
    private val fine = FloatArray((2 * F + 1) * (2 * F + 1))
    private var lastBrightness = -1f
    private var predX = 0f
    private var predY = 0f
    private var holdFrames = 0

    // lift state: stays lifted until the phone is clearly back on the desk
    private var lifted = false
    private var preLift = 0f
    private var backFrames = 0
    private var stableFrames = 0

    // stillness dead-band: a still phone gives tiny noisy shifts that would slowly drift the cursor
    private var still = true
    private var accX = 0f
    private var accY = 0f
    private var smallFrames = 0

    fun reset() {
        hasPrev = false; hasBg = false; lastBrightness = -1f; predX = 0f; predY = 0f
        lifted = false; still = true; accX = 0f; accY = 0f; smallFrames = 0; holdFrames = 0
    }

    private fun out(dx: Float, dy: Float, ok: Boolean, contrast: Float, mean: Float): Result {
        result.dx = dx; result.dy = dy; result.ok = ok; result.contrast = contrast
        result.brightness = mean; result.lifted = lifted
        return result
    }

    /**
     * Applies the dead-band: while still, small shifts are collected in a leaky sum and only let
     * through once they clearly add up to real movement; while moving everything passes.
     */
    private fun deadband(dx: Float, dy: Float, contrast: Float, mean: Float): Result {
        if (still) {
            accX = accX * 0.8f + dx; accY = accY * 0.8f + dy
            if (hypot(accX, accY) <= STILL_EXIT) return out(0f, 0f, true, contrast, mean)
            still = false; smallFrames = 0
            val ox = accX; val oy = accY
            accX = 0f; accY = 0f
            return out(ox, oy, true, contrast, mean)
        }
        smallFrames = if (hypot(dx, dy) < STILL_SPEED) smallFrames + 1 else 0
        if (smallFrames >= STILL_FRAMES) { still = true; accX = 0f; accY = 0f }
        return out(dx, dy, true, contrast, mean)
    }

    /** [y] is the camera's luminance plane. Returns the movement of the desk texture in grid pixels. */
    fun process(y: ByteArray, width: Int, height: Int, rowStride: Int): Result {
        downsample(y, width, height, rowStride)
        var mean = 0f
        for (i in 0 until N * N) mean += image[i]
        mean /= N * N

        // Remove the glare/shading that stays fixed to the camera (it would pin tracking at zero).
        if (!hasBg) { boxBlur(image, bg, 16); hasBg = true }
        var bgMean = 0f
        for (i in 0 until N * N) bgMean += bg[i]
        bgMean /= N * N
        val scale = if (bgMean > 1e-3f) mean / bgMean else 1f
        for (i in 0 until N * N) corr[i] = image[i] - bg[i] * scale

        boxBlur(corr, smooth, 1)
        boxBlur(smooth, tmp, 8)
        var sq = 0f
        for (i in 0 until N * N) { cur[i] = smooth[i] - tmp[i]; sq += cur[i] * cur[i] }
        val contrast = sqrt(sq / (N * N))
        // Contrast relative to brightness, so a bright blurry (lifted) view doesn't count as texture.
        val minContrast = maxOf(MIN_CONTRAST, REL_CONTRAST * mean)

        // A sudden brightness jump means the phone was lifted (like lifting a mouse). Stay lifted
        // until brightness is back near the pre-lift level, or has been steady for about a second
        // (e.g. after the flashlight was switched), so moving it in the air never drags the cursor.
        if (lastBrightness > 0 && !lifted && abs(mean - lastBrightness) > 0.35f * lastBrightness) {
            lifted = true; preLift = lastBrightness; backFrames = 0; stableFrames = 0
        }
        if (lifted) {
            backFrames = if (abs(mean - preLift) < 0.15f * preLift) backFrames + 1 else 0
            stableFrames = if (abs(mean - lastBrightness) < 0.05f * lastBrightness) stableFrames + 1 else 0
            if ((backFrames >= 3 || stableFrames >= 30) && contrast >= minContrast) {
                lifted = false; still = true; accX = 0f; accY = 0f
            }
        }
        lastBrightness = if (lastBrightness < 0 || lifted) mean else lastBrightness * 0.8f + mean * 0.2f

        if (lifted || !hasPrev || contrast < minContrast) {
            swap(); hasPrev = contrast >= minContrast && !lifted
            predX = 0f; predY = 0f; holdFrames = 0
            return out(0f, 0f, false, contrast, mean)
        }

        // ---- coarse search on a 48x48 grid, centred on where we expect the texture to be
        half(cur, cur2); half(prev, prev2)
        val cx = (predX / 2).roundToInt().coerceIn(-MAX_CENTER, MAX_CENTER)
        val cy = (predY / 2).roundToInt().coerceIn(-MAX_CENTER, MAX_CENTER)
        var best = Float.MAX_VALUE; var bx = 0; var by = 0; var k = 0
        for (sy in cy - R..cy + R) for (sx in cx - R..cx + R) {
            val c = cost(cur2, prev2, H, sx, sy, cx, cy, R)
            coarseCosts[k++] = c
            if (c < best) { best = c; bx = sx; by = sy }
        }
        System.arraycopy(coarseCosts, 0, sorted, 0, sorted.size)
        sorted.sort()
        val confidence = best / sorted[sorted.size / 2].coerceAtLeast(1e-6f)

        // ---- fine search on the full grid around the coarse answer
        val fcx = 2 * bx; val fcy = 2 * by
        var fb = Float.MAX_VALUE; var fx = 0; var fy = 0
        for (sy in -F..F) for (sx in -F..F) {
            val c = cost(cur, prev, N, fcx + sx, fcy + sy, fcx, fcy, F)
            fine[(sy + F) * (2 * F + 1) + sx + F] = c
            if (c < fb) { fb = c; fx = sx; fy = sy }
        }
        fun f(sx: Int, sy: Int) = fine[(sy + F) * (2 * F + 1) + sx + F]
        val ox = if (abs(fx) < F) subpixel(f(fx - 1, fy), fb, f(fx + 1, fy)) else 0f
        val oy = if (abs(fy) < F) subpixel(f(fx, fy - 1), fb, f(fx, fy + 1)) else 0f

        swap()
        if (confidence >= MAX_CONFIDENCE) {
            // Lost the texture mid-flick (motion blur)? Coast on the last speed for a couple of
            // frames instead of stopping dead; otherwise give up.
            if (!still && holdFrames < MAX_HOLD && hypot(predX, predY) > 4f) {
                holdFrames++
                predX *= 0.8f; predY *= 0.8f
                return out(predX, predY, true, contrast, mean)
            }
            predX = 0f; predY = 0f; holdFrames = 0
            return out(0f, 0f, false, contrast, mean)
        }
        holdFrames = 0
        val dx = fcx + fx + ox
        val dy = fcy + fy + oy
        predX = dx; predY = dy
        // Learn the fixed glare only while clearly moving, from a blurred frame: the desk texture
        // averages out and only the glare/shading stays.
        if (hypot(dx, dy) > 2f) {
            boxBlur(image, tmp, 4)
            for (i in 0 until N * N) bg[i] = bg[i] * 0.95f + tmp[i] * 0.05f
        }
        return deadband(dx, dy, contrast, mean)
    }

    private fun swap() { val t = prev; prev = cur; cur = t }

    private fun downsample(y: ByteArray, w: Int, h: Int, stride: Int) {
        val side = (minOf(w, h) * 0.9f).toInt()
        val k = maxOf(1, side / N)
        val x0 = (w - k * N) / 2; val y0 = (h - k * N) / 2
        val inv = 1f / (k * k)
        for (gy in 0 until N) for (gx in 0 until N) {
            var s = 0
            val bx = x0 + gx * k; val byy = y0 + gy * k
            for (yy in byy until byy + k) {
                val row = yy * stride
                for (xx in bx until bx + k) s += y[row + xx].toInt() and 0xFF
            }
            image[gy * N + gx] = s * inv
        }
    }

    /** Mean filter of radius [r] using an integral image, clamped at the edges. */
    private fun boxBlur(src: FloatArray, dst: FloatArray, r: Int) {
        val w = N + 1
        for (i in 0 until w) integral[i] = 0f
        for (yy in 0 until N) {
            var row = 0f
            integral[(yy + 1) * w] = 0f
            for (xx in 0 until N) {
                row += src[yy * N + xx]
                integral[(yy + 1) * w + xx + 1] = integral[yy * w + xx + 1] + row
            }
        }
        for (yy in 0 until N) {
            val ya = maxOf(0, yy - r); val yb = minOf(N, yy + r + 1)
            for (xx in 0 until N) {
                val xa = maxOf(0, xx - r); val xb = minOf(N, xx + r + 1)
                val s = integral[yb * w + xb] - integral[ya * w + xb] - integral[yb * w + xa] + integral[ya * w + xa]
                dst[yy * N + xx] = s / ((yb - ya) * (xb - xa))
            }
        }
    }

    private fun half(src: FloatArray, dst: FloatArray) {
        for (yy in 0 until H) for (xx in 0 until H) {
            val i = 2 * yy * N + 2 * xx
            dst[yy * H + xx] = (src[i] + src[i + 1] + src[i + N] + src[i + N + 1]) * 0.25f
        }
    }

    /**
     * Sum of absolute differences between `a` shifted by (sx,sy) and `b`. The compared window is
     * the same for every shift of one search (centre cx,cy ± r), so the costs are comparable.
     */
    private fun cost(a: FloatArray, b: FloatArray, n: Int, sx: Int, sy: Int, cx: Int, cy: Int, r: Int): Float {
        val lx = maxOf(0, r - cx); val hx = minOf(n, n - cx - r)
        val ly = maxOf(0, r - cy); val hy = minOf(n, n - cy - r)
        var s = 0f
        for (yy in ly until hy) {
            val ra = (yy + sy) * n + sx; val rb = yy * n
            for (xx in lx until hx) s += abs(a[ra + xx] - b[rb + xx])
        }
        return s
    }

    /** Sub-pixel peak for absolute-difference costs (a parabola fit snaps toward whole pixels). */
    private fun subpixel(m: Float, c: Float, p: Float): Float {
        val d = maxOf(m, p) - c
        return if (d <= 0f) 0f else ((m - p) / (2 * d)).coerceIn(-0.5f, 0.5f)
    }

    companion object {
        const val N = 96            // grid size
        private const val H = N / 2
        private const val R = 10    // coarse search radius around the prediction
        private const val MAX_CENTER = 14 // furthest predicted centre (coarse px): up to half the view per frame
        private const val F = 2     // fine search radius
        private const val MIN_CONTRAST = 0.25f
        private const val MAX_CONFIDENCE = 0.8f
        private const val REL_CONTRAST = 0.004f
        private const val MAX_HOLD = 2
        private const val STILL_EXIT = 1.0f   // grid px of collected movement to leave "still"
        private const val STILL_SPEED = 0.3f  // grid px per frame that counts as "not moving"
        private const val STILL_FRAMES = 8
    }
}
