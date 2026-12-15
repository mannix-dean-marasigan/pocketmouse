package app.pocketmouse

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.max

/** Touch surface: one finger moves, tap clicks, two fingers scroll / right-click, right strip scrolls. */
class PadView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {

    interface Listener {
        fun onPadMove(dxDp: Float, dyDp: Float, dtMs: Long)
        fun onPadScroll(dxDp: Float, dyDp: Float)
        fun onPadTap(fingers: Int)
        fun onPadTouch(down: Boolean)
    }

    var listener: Listener? = null
    var hint: String = ""
        set(v) { field = v; invalidate() }

    private val d = resources.displayMetrics.density
    private val stripW = 52 * d
    private val radius = 18 * d

    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF141821.toInt() }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f * d }
    private val grid = Paint().apply { color = 0x0AFFFFFF; strokeWidth = d }
    private val stripLine = Paint().apply { color = 0x14FFFFFF; strokeWidth = d }
    private val stripBg = Paint().apply { color = 0x225B8CFF }
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF8A93A6.toInt(); textSize = 13.5f * d }
    private val label = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF8A93A6.toInt(); textSize = 11 * d; letterSpacing = 0.3f; textAlign = Paint.Align.CENTER
    }
    private val rect = RectF()

    private var touching = false
    private var stripMode = false
    private var startT = 0L
    private var lastT = 0L
    private var moved = 0f
    private var maxFingers = 0
    private var lastX = 0f
    private var lastY = 0f

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        rect.set(0f, 0f, w, h)
        c.save()
        val path = android.graphics.Path().apply { addRoundRect(rect, radius, radius, android.graphics.Path.Direction.CW) }
        c.clipPath(path)
        c.drawRect(rect, bg)
        val step = 32 * d
        var x = step; while (x < w) { c.drawLine(x, 0f, x, h, grid); x += step }
        var y = step; while (y < h) { c.drawLine(0f, y, w, y, grid); y += step }
        // scroll strip
        val sx = w - stripW
        if (touching && stripMode) c.drawRect(sx, 0f, w, h, stripBg)
        c.drawLine(sx, 0f, sx, h, border.apply { color = 0xFF252D3C.toInt() })
        var ly = 14 * d; while (ly < h) { c.drawLine(sx + 12 * d, ly, w - 12 * d, ly, stripLine); ly += 14 * d }
        c.save(); c.rotate(90f, sx + stripW / 2, h / 2)
        c.drawText("S C R O L L", sx + stripW / 2, h / 2 + 4 * d, label); c.restore()
        // hint
        val tw = (sx - 40 * d).toInt().coerceAtLeast(10)
        val sl = StaticLayout.Builder.obtain(hint, 0, hint.length, text, tw)
            .setAlignment(Layout.Alignment.ALIGN_CENTER).setLineSpacing(0f, 1.3f).build()
        c.save(); c.translate(20 * d, (h - sl.height) / 2); sl.draw(c); c.restore()
        c.restore()
        border.color = if (touching && !stripMode) 0xFF5B8CFF.toInt() else 0xFF252D3C.toInt()
        rect.inset(border.strokeWidth / 2, border.strokeWidth / 2)
        c.drawRoundRect(rect, radius, radius, border)
    }

    private fun mid(e: MotionEvent, skip: Int = -1): Pair<Float, Float> {
        var sx = 0f; var sy = 0f; var n = 0
        for (i in 0 until e.pointerCount) if (i != skip) { sx += e.getX(i); sy += e.getY(i); n++ }
        return if (n == 0) e.x to e.y else (sx / n) to (sy / n)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Get every touch sample the moment it arrives instead of once per screen frame.
                if (android.os.Build.VERSION.SDK_INT >= 30) requestUnbufferedDispatch(e)
                parent?.requestDisallowInterceptTouchEvent(true)
                stripMode = e.x > width - stripW
                startT = e.eventTime; lastT = e.eventTime
                moved = 0f; maxFingers = 1
                lastX = e.x; lastY = e.y
                touching = true; invalidate()
                listener?.onPadTouch(true)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                maxFingers = max(maxFingers, e.pointerCount)
                mid(e).let { lastX = it.first; lastY = it.second }
            }
            MotionEvent.ACTION_MOVE -> {
                val (x, y) = mid(e)
                val dx = x - lastX; val dy = y - lastY
                lastX = x; lastY = y
                moved += hypot(dx, dy)
                val dt = (e.eventTime - lastT).coerceAtLeast(1); lastT = e.eventTime
                when {
                    stripMode -> listener?.onPadScroll(0f, dy / d)
                    e.pointerCount == 1 -> listener?.onPadMove(dx / d, dy / d, dt)
                    else -> listener?.onPadScroll(dx / d, dy / d)
                }
            }
            MotionEvent.ACTION_POINTER_UP -> mid(e, e.actionIndex).let { lastX = it.first; lastY = it.second }
            MotionEvent.ACTION_UP -> {
                touching = false; invalidate()
                listener?.onPadTouch(false)
                if (!stripMode && e.eventTime - startT < 250 && moved < 12 * d) listener?.onPadTap(maxFingers)
            }
            MotionEvent.ACTION_CANCEL -> { touching = false; invalidate(); listener?.onPadTouch(false) }
        }
        return true
    }
}
