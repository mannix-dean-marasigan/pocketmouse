package app.pocketmouse

import kotlin.math.PI
import kotlin.math.abs

/**
 * The 1€ filter (Casiez et al.): smooths hard when the signal barely moves (kills hand shake)
 * and lightly when it moves fast (no lag). https://cristal.univ-lille.fr/~casiez/1euro
 */
class OneEuro(var minCutoff: Float, var beta: Float, private val dCutoff: Float = 1f) {
    private var x = 0f
    private var dx = 0f
    private var started = false

    fun reset() { started = false; dx = 0f }

    fun filter(v: Float, dt: Float): Float {
        if (!started || dt <= 0f) { x = v; started = true; return v }
        dx += ((v - x) / dt - dx) * alpha(dCutoff, dt)
        x += (v - x) * alpha(minCutoff + beta * abs(dx), dt)
        return x
    }

    private fun alpha(cutoff: Float, dt: Float): Float {
        val r = 2f * PI.toFloat() * cutoff * dt
        return r / (r + 1f)
    }
}
