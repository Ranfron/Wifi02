package wifip2p.ui.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import wifip2p.ui.app.transfer.SpeedTrend

/**
 * The last seconds of the transfer speed as a smooth filled line under the progress bar. Where the speed dropped
 * (a lane lost, a pause) is visible at a glance, and the peak is read from [peak].
 *
 * The screen calls [push] with the speed it already has (up to 10 times a second); [SpeedTrend] keeps only about
 * four samples a second, so this view draws at most that often and only on the UI thread.
 */
class SpeedSparklineView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val trend = SpeedTrend(capacity = 48, minGapMillis = 250)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 2f * density
    }
    private val area = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val base = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = 0x1F808896
    }
    private val linePath = Path()
    private val areaPath = Path()
    private var accent = Color.parseColor("#FF6B3FD4")
    private var changed = true

    /** The highest speed since the last [reset], bytes per second. */
    val peak: Long get() = trend.peak

    /** The average over the moments something moved, bytes per second. */
    val average: Long get() = trend.averageActive()

    fun setColor(color: Int) {
        if (accent != color) {
            accent = color
            changed = true
            invalidate()
        }
    }

    fun push(bytesPerSecond: Long) {
        trend.push(bytesPerSecond, SystemClock.uptimeMillis())
        invalidate()
    }

    fun reset() {
        if (trend.size > 0 || trend.peak > 0) {
            trend.reset()
            invalidate()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val wanted = (44 * density).toInt()
        val height = when (MeasureSpec.getMode(heightMeasureSpec)) {
            MeasureSpec.EXACTLY -> MeasureSpec.getSize(heightMeasureSpec)
            MeasureSpec.AT_MOST -> minOf(wanted, MeasureSpec.getSize(heightMeasureSpec))
            else -> wanted
        }
        setMeasuredDimension(resolveSize(suggestedMinimumWidth, widthMeasureSpec), height)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        changed = true
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) {
            return
        }
        val pad = 4f * density
        val top = pad
        val bottom = h - pad
        canvas.drawLine(0f, bottom, w, bottom, base)

        val samples = trend.samples()
        if (samples.size < 2) {
            return
        }
        // Scale to the highest sample, but never zoom into noise: the scale is at least 1 MB/s.
        val scale = maxOf(samples.max() * 1.15, 1_000_000.0)
        val left = pad
        val right = w - pad
        val stepX = (right - left) / (samples.size - 1)
        val xs = FloatArray(samples.size) { left + it * stepX }
        val ys = FloatArray(samples.size) { (bottom - (samples[it] / scale) * (bottom - top)).toFloat() }

        linePath.reset()
        linePath.moveTo(xs[0], ys[0])
        for (i in 1 until samples.size) {
            // curve through the middle of each pair: smooth, and never above the highest sample
            val mx = (xs[i - 1] + xs[i]) / 2f
            val my = (ys[i - 1] + ys[i]) / 2f
            linePath.quadTo(xs[i - 1], ys[i - 1], mx, my)
        }
        linePath.lineTo(xs.last(), ys.last())

        areaPath.reset()
        areaPath.addPath(linePath)
        areaPath.lineTo(xs.last(), bottom)
        areaPath.lineTo(xs[0], bottom)
        areaPath.close()

        if (changed) {
            area.shader = LinearGradient(
                0f, top, 0f, bottom,
                intArrayOf((accent and 0x00FFFFFF) or 0x66000000, (accent and 0x00FFFFFF) or 0x04000000),
                null, Shader.TileMode.CLAMP
            )
            line.color = accent
            dot.color = accent
            glow.color = (accent and 0x00FFFFFF) or 0x33000000
            changed = false
        }
        canvas.drawPath(areaPath, area)
        canvas.drawPath(linePath, line)
        canvas.drawCircle(xs.last(), ys.last(), 6f * density, glow)
        canvas.drawCircle(xs.last(), ys.last(), 3f * density, dot)
    }
}
