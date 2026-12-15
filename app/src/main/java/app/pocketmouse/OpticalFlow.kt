package app.pocketmouse

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * What an optical mouse sensor does: compare each camera frame of the desk with the
 * previous one and report how far the texture moved.
 *
 * Frames are reduced to a 96x96 grey grid, high-pass filtered (so lighting changes
 * don't matter), then matched with a coarse-to-fine block search plus a sub-pixel fit.
 */
class OpticalFlow {

    class Result(val dx: Float, val dy: Float, val ok: Boolean, val contrast: Float, val brightness: Float)

    private val img = FloatArray(N * N)
    private val tmp = FloatArray(N * N)
    private val smooth = FloatArray(N * N)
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

    fun reset() { hasPrev = false; lastBrightness = -1f }

    /** [y] is the camera's luminance plane. Returns the movement of the desk texture in grid pixels. */
    fun process(y: ByteArray, width: Int, height: Int, rowStride: Int): Result {
        downsample(y, width, height, rowStride)
        boxBlur(img, smooth, 1)
        boxBlur(smooth, tmp, 8)
        var mean = 0f
        for (i in 0 until N * N) { cur[i] = smooth[i] - tmp[i]; mean += img[i] }
        mean /= N * N
        var sq = 0f
        for (i in 0 until N * N) sq += cur[i] * cur[i]
        val contrast = sqrt(sq / (N * N))

        // A sudden brightness jump means the phone was lifted: start over (like lifting a mouse).
        val lifted = lastBrightness > 0 && abs(mean - lastBrightness) > 0.35f * lastBrightness
        lastBrightness = if (lastBrightness < 0) mean else lastBrightness * 0.8f + mean * 0.2f

        if (!hasPrev || lifted || contrast < MIN_CONTRAST) {
            swap(); hasPrev = contrast >= MIN_CONTRAST && !lifted
            return Result(0f, 0f, false, contrast, mean)
        }

        // ---- coarse search on a 48x48 grid
        half(cur, cur2); half(prev, prev2)
        var best = Float.MAX_VALUE; var bx = 0; var by = 0; var k = 0
        for (sy in -R..R) for (sx in -R..R) {
            val c = cost(cur2, prev2, H, sx, sy, R, H - R)
            coarseCosts[k++] = c
            if (c < best) { best = c; bx = sx; by = sy }
        }
        System.arraycopy(coarseCosts, 0, sorted, 0, sorted.size)
        sorted.sort()
        val confidence = best / sorted[sorted.size / 2].coerceAtLeast(1e-6f)

        // ---- fine search on the full grid around the coarse answer
        val lo = 2 * R + F; val hi = N - 2 * R - F
        var fb = Float.MAX_VALUE; var fx = 0; var fy = 0
        for (sy in -F..F) for (sx in -F..F) {
            val c = cost(cur, prev, N, 2 * bx + sx, 2 * by + sy, lo, hi)
            fine[(sy + F) * (2 * F + 1) + sx + F] = c
            if (c < fb) { fb = c; fx = sx; fy = sy }
        }
        fun f(sx: Int, sy: Int) = fine[(sy + F) * (2 * F + 1) + sx + F]
        val ox = if (abs(fx) < F) parabola(f(fx - 1, fy), fb, f(fx + 1, fy)) else 0f
        val oy = if (abs(fy) < F) parabola(f(fx, fy - 1), fb, f(fx, fy + 1)) else 0f

        swap()
        val ok = confidence < MAX_CONFIDENCE
        return if (ok) Result(2 * bx + fx + ox, 2 * by + fy + oy, true, contrast, mean)
        else Result(0f, 0f, false, contrast, mean)
    }

    private fun swap() { val t = prev; prev = cur; cur = t; }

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
            img[gy * N + gx] = s * inv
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

    /** Sum of absolute differences between cur shifted by (sx,sy) and prev, over [lo,hi)². */
    private fun cost(a: FloatArray, b: FloatArray, n: Int, sx: Int, sy: Int, lo: Int, hi: Int): Float {
        var s = 0f
        for (yy in lo until hi) {
            val ra = (yy + sy) * n + sx; val rb = yy * n
            for (xx in lo until hi) s += abs(a[ra + xx] - b[rb + xx])
        }
        return s
    }

    private fun parabola(m: Float, c: Float, p: Float): Float {
        val d = m - 2 * c + p
        return if (d <= 0f) 0f else ((m - p) / (2 * d)).coerceIn(-0.5f, 0.5f)
    }

    companion object {
        const val N = 96          // grid size
        private const val H = N / 2
        private const val R = 10  // coarse search radius (= 20 grid px per frame)
        private const val F = 2   // fine search radius
        private const val MIN_CONTRAST = 0.25f
        private const val MAX_CONFIDENCE = 0.8f
    }
}
