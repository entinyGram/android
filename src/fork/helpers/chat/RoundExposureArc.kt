package desu.inugram.helpers.chat

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import desu.inugram.helpers.vibration.HapticFeedbackConstants
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.AndroidUtilities.dpf2
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

@SuppressLint("ViewConstructor")
class RoundExposureArc(
    context: Context,
    private val onLevel: (Float) -> Float,
) : View(context) {

    private var level = 0f
    private var ev = 0f
    private var shape: FloatArray? = null

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var lastY = 0f
    private var travel = 0f
    private var tracking = false
    private var dragging = false

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        setShadowLayer(dpf2(3f), 0f, dpf2(1f), SHADOW)
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.RIGHT
        typeface = AndroidUtilities.bold()
        textSize = dpf2(14f)
        color = YELLOW
        setShadowLayer(dpf2(3f), 0f, dpf2(1f), SHADOW)
    }

    private val rest = Runnable { fadeTo(if (ev == 0f) 0f else RESTING_ALPHA) }

    init {
        alpha = 0f
        contentDescription = LocaleController.getString(R.string.InuRoundRecorderExposure)
    }

    fun setShape(radii: FloatArray?) {
        shape = radii
        invalidate()
    }

    fun peek() {
        if (onLevel(level).isNaN()) return
        removeCallbacks(rest)
        fadeTo(1f)
        postDelayed(rest, HIDE_DELAY)
    }

    fun hide() {
        removeCallbacks(rest)
        fadeTo(0f)
    }

    fun reset() {
        level = 0f
        ev = 0f
        tracking = false
        dragging = false
        removeCallbacks(rest)
        animate().cancel()
        alpha = 0f
        invalidate()
    }

    fun cancelTouch() {
        tracking = false
        if (dragging) {
            dragging = false
            postDelayed(rest, HIDE_DELAY)
        }
    }

    fun handleTouch(event: MotionEvent, dial: VideoMessageZoomDial): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tracking = true
                dragging = false
                downX = event.x
                downY = event.y
            }
            MotionEvent.ACTION_MOVE -> {
                if (!tracking) return false
                if (!dragging) {
                    val dx = abs(event.x - downX)
                    val dy = abs(event.y - downY)
                    if (dial.isDragging || dy <= slop || dy < dx * 1.5f) return false
                    if (onLevel(level).isNaN()) {
                        tracking = false
                        return false
                    }
                    dragging = true
                    lastY = event.y
                    travel = level
                    parent?.requestDisallowInterceptTouchEvent(true)
                    val cancel = MotionEvent.obtain(event)
                    cancel.action = MotionEvent.ACTION_CANCEL
                    dial.handleTouch(cancel)
                    cancel.recycle()
                    removeCallbacks(rest)
                    fadeTo(1f)
                }
                drag(event.y)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                tracking = false
                if (dragging) {
                    dragging = false
                    postDelayed(rest, HIDE_DELAY)
                    return true
                }
                if (event.actionMasked == MotionEvent.ACTION_UP && !dial.isDragging && !dial.isShown2) peek()
            }
        }
        return false
    }

    private fun drag(y: Float) {
        travel = (travel + (lastY - y) / dpf2(DRAG_RANGE)).coerceIn(-1f, 1f)
        lastY = y
        val next = if (abs(travel) < ZERO_ZONE) 0f else travel
        val applied = onLevel(next)
        if (applied.isNaN()) return
        if (next == 0f && level != 0f) {
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        } else if (applied != ev) {
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        level = next
        ev = applied
        invalidate()
    }

    private fun fadeTo(target: Float) {
        animate().cancel()
        animate().alpha(target).setDuration(180).start()
    }

    private fun edge(): Float {
        val radii = shape ?: return 1f
        var out = 1f
        val n = radii.size
        for (i in -2..2) {
            val angle = i / 2f * SPAN / 2f
            val at = ((angle / (2 * PI).toFloat()) + 1f) % 1f * n
            out = min(out, radii[at.toInt() % n])
        }
        return out
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val radius = min(cx, cy) * edge() - dpf2(22f)
        if (radius <= 0f) return

        for (i in 0..TICKS) {
            val at = 1f - 2f * i / TICKS
            val angle = -at * SPAN / 2f
            val zero = i * 2 == TICKS
            val half = dpf2(if (zero) 7f else 3.5f)
            val near = abs(at - level) < 2.4f / TICKS
            if (near) continue
            line.strokeWidth = dpf2(if (zero) 2f else 1.2f)
            line.color = if (zero) 0xFFFFFFFF.toInt() else 0xB0FFFFFF.toInt()
            val c = cos(angle)
            val s = sin(angle)
            canvas.drawLine(cx + c * (radius - half), cy + s * (radius - half), cx + c * (radius + half), cy + s * (radius + half), line)
        }

        val angle = -level * SPAN / 2f
        val x = cx + cos(angle) * radius
        val y = cy + sin(angle) * radius
        fill.color = DISC
        canvas.drawCircle(x, y, dpf2(15f), fill)
        fill.color = YELLOW
        canvas.drawCircle(x, y, dpf2(4f), fill)
        line.strokeWidth = dpf2(1.5f)
        line.color = YELLOW
        val from = dpf2(6.5f)
        val to = from + dpf2(2.5f + level * 1.5f)
        for (i in 0 until 8) {
            val ray = i * (PI / 4).toFloat()
            canvas.drawLine(x + cos(ray) * from, y + sin(ray) * from, x + cos(ray) * to, y + sin(ray) * to, line)
        }

        if (dragging || ev != 0f) {
            val label = if (ev == 0f) "0" else String.format(Locale.US, "%+.1f", ev)
            canvas.drawText(label, x - dpf2(23f), y + dpf2(5f), text)
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(rest)
        animate().cancel()
        super.onDetachedFromWindow()
    }

    private companion object {
        const val TICKS = 20
        const val SPAN = 1.25f
        const val DRAG_RANGE = 110f
        const val ZERO_ZONE = 0.08f
        const val HIDE_DELAY = 2500L
        const val RESTING_ALPHA = 0.6f
        const val YELLOW = 0xFFFFDB52.toInt()
        const val DISC = 0x6B000000
        const val SHADOW = 0x66000000
    }
}
