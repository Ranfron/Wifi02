package wifip2p.ui.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.provider.Settings
import android.util.AttributeSet
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * The progress bar of a transfer card: a rounded track that fills with a "liquid" in the colour of the direction
 * (violet = send, green = receive). The front of the liquid is a slow wave and a soft sheen slides over it.
 *
 * It costs nothing while it is not needed: no frames are drawn while the view is hidden, not attached, finished
 * (100 %), or when the person switched animations off in the system settings (then it is a plain bar). It only ever
 * runs on the UI thread and never touches the transfer threads, so it cannot slow a transfer down.
 *
 * Same calls as the Material bar it replaces: [setProgressCompat] (0..1000) and [setIndicatorColor].
 */
class LiquidProgressView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val track = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sheen = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clip = Path()
    private val liquid = Path()
    private val bounds = RectF()

    private var target = 0f          // 0..1, what was asked for
    private var shown = 0f           // 0..1, what is drawn (eases towards target)
    private var accent = Color.parseColor("#FF6B3FD4")
    private var lastFrame = 0L
    private var phase = 0f
    private var sheenAt = -1f
    private var animationsOn = true

    init {
        // A grey with some transparency reads as an empty track on a light and on a dark card.
        track.color = 0x24808896
        minimumHeight = (14 * density).toInt()
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    /** [permille] is 0..1000. [animated] eases to the new value; otherwise it jumps. */
    fun setProgressCompat(permille: Int, animated: Boolean) {
        target = permille.coerceIn(0, 1000) / 1000f
        if (!animated || !animationsOn) {
            shown = target
        }
        if (shown > target) {
            shown = target   // a new file starts: never run backwards
        }
        contentDescription = "${(target * 100).toInt()}%"
        scheduleFrame()
        invalidate()
    }

    fun setIndicatorColor(color: Int) {
        if (accent != color) {
            accent = color
            rebuildShader()
            invalidate()
        }
    }

    fun setTrackColor(color: Int) {
        track.color = color
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val wanted = (14 * density).toInt()
        val mode = MeasureSpec.getMode(heightMeasureSpec)
        val height = when (mode) {
            MeasureSpec.EXACTLY -> MeasureSpec.getSize(heightMeasureSpec)
            MeasureSpec.AT_MOST -> minOf(wanted, MeasureSpec.getSize(heightMeasureSpec))
            else -> wanted
        }
        setMeasuredDimension(resolveSize(suggestedMinimumWidth, widthMeasureSpec), height)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        bounds.set(0f, 0f, w.toFloat(), h.toFloat())
        clip.reset()
        val radius = h / 2f
        clip.addRoundRect(bounds, radius, radius, Path.Direction.CW)
        rebuildShader()
    }

    private fun rebuildShader() {
        if (width <= 0) {
            return
        }
        fill.shader = LinearGradient(
            0f, 0f, width.toFloat(), 0f,
            intArrayOf(accent, blend(accent, Color.WHITE, 0.38f)),
            null, Shader.TileMode.CLAMP
        )
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        animationsOn = try {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
        } catch (_: Exception) {
            true
        }
        lastFrame = 0
        scheduleFrame()
    }

    override fun onDetachedFromWindow() {
        lastFrame = 0
        super.onDetachedFromWindow()
    }

    // onVisibilityAggregated() only exists from Android 7; these two exist on every version this app supports.
    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) {
            lastFrame = 0
            scheduleFrame()
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) {
            lastFrame = 0
            scheduleFrame()
        }
    }

    /** True while something moves: the bar is easing, or the wave runs on an unfinished bar. */
    private fun needsFrames(): Boolean {
        if (!animationsOn || !isAttachedToWindow || !isShown || width <= 0) {
            return false
        }
        return abs(target - shown) > 0.0005f || (shown in 0.0005f..0.9995f)
    }

    private fun scheduleFrame() {
        if (needsFrames()) {
            postInvalidateOnAnimation()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) {
            return
        }
        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrame == 0L) 16L else (now - lastFrame).coerceIn(1L, 64L)
        lastFrame = now

        // ease towards the target; time based, so the speed does not depend on the frame rate
        if (shown != target) {
            val step = 1f - Math.pow(0.001, dt / 260.0).toFloat()
            shown += (target - shown) * step
            if (abs(target - shown) < 0.0005f) {
                shown = target
            }
        }
        phase = (phase + dt * 0.0042f) % (2f * PI.toFloat())
        sheenAt = if (shown in 0.02f..0.98f) {
            val next = (if (sheenAt < 0f) 0f else sheenAt) + dt / 1800f
            if (next > 1.6f) 0f else next
        } else {
            -1f
        }

        val save = canvas.save()
        canvas.clipPath(clip)
        canvas.drawRect(bounds, track)

        val edge = w * shown
        if (edge > 0.5f) {
            liquid.reset()
            liquid.moveTo(0f, 0f)
            if (shown >= 0.9995f) {
                liquid.lineTo(w, 0f)
                liquid.lineTo(w, h)
            } else {
                // the front of the liquid: a wave a few dp wide, higher than the bar is not needed
                val amplitude = h * 0.32f
                val steps = 8
                liquid.lineTo(edge, 0f)
                for (i in 0..steps) {
                    val y = h * i / steps
                    val dx = amplitude * sin(phase + i * 0.9f)
                    liquid.lineTo(edge + dx, y)
                }
            }
            liquid.lineTo(0f, h)
            liquid.close()
            canvas.drawPath(liquid, fill)

            if (sheenAt >= 0f && shown < 0.9995f) {
                val sx = (sheenAt - 0.3f) * edge
                sheen.shader = LinearGradient(
                    sx, 0f, sx + edge * 0.3f, 0f,
                    intArrayOf(0x00FFFFFF, 0x55FFFFFF, 0x00FFFFFF), null, Shader.TileMode.CLAMP
                )
                canvas.save()
                canvas.clipPath(liquid)
                canvas.drawRect(0f, 0f, edge + h, h, sheen)
                canvas.restore()
            }
        }
        canvas.restoreToCount(save)

        if (needsFrames()) {
            postInvalidateOnAnimation()
        }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(
            AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_PERCENT, 0f, 100f, target * 100f
        )
    }

    private companion object {
        fun blend(from: Int, to: Int, amount: Float): Int {
            val a = 1f - amount
            return Color.argb(
                (Color.alpha(from) * a + Color.alpha(to) * amount).toInt(),
                (Color.red(from) * a + Color.red(to) * amount).toInt(),
                (Color.green(from) * a + Color.green(to) * amount).toInt(),
                (Color.blue(from) * a + Color.blue(to) * amount).toInt()
            )
        }
    }
}
