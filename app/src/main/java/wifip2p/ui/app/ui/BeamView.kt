package wifip2p.ui.app.ui

import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.sin

/** Two phones and the files beaming between them. Draws only while visible. */
class BeamView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val cyan = 0xFF66E9FF.toInt()
    private val mint = 0xFF7CFFCB.toInt()
    private var glows = emptyList<RadialGradient>()
    private val motion = android.provider.Settings.Global.getFloat(
        context.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f
    ) > 0f

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        glows = listOf(cyan, mint).map {
            RadialGradient(0f, 0f, h * 0.36f, (it and 0xFFFFFF) or 0x66000000, it and 0xFFFFFF, Shader.TileMode.CLAMP)
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val time = if (motion) SystemClock.uptimeMillis() % 120_000 / 1000f else 0f
        val left = w * 0.2f
        val right = w * 0.8f
        arc(canvas, left, right, h * 0.42f, h * 0.02f, time, cyan)
        arc(canvas, right, left, h * 0.58f, h * 0.98f, time, mint)
        phone(canvas, left, h / 2f + sin(time * 1.6f) * h * 0.03f, h, 0, cyan)
        phone(canvas, right, h / 2f - sin(time * 1.6f) * h * 0.03f, h, 1, mint)
        if (motion) postInvalidateOnAnimation()
    }

    private fun arc(canvas: Canvas, from: Float, to: Float, y: Float, bend: Float, time: Float, color: Int) {
        val mid = (from + to) / 2f
        path.rewind()
        path.moveTo(from, y)
        path.quadTo(mid, bend, to, y)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = height * 0.008f
        paint.color = color
        paint.alpha = 60
        canvas.drawPath(path, paint)
        paint.style = Paint.Style.FILL
        for (i in 0 until 7) {
            val t = (time * 0.35f + i / 7f) % 1f
            val u = 1f - t
            val strength = sin(t * PI.toFloat())
            paint.alpha = (255 * strength).toInt().coerceIn(0, 255)
            canvas.drawCircle(u * u * from + 2 * u * t * mid + t * t * to, u * u * y + 2 * u * t * bend + t * t * y, height * (0.012f + 0.022f * strength), paint)
        }
    }

    private fun phone(canvas: Canvas, x: Float, y: Float, h: Float, glow: Int, color: Int) {
        paint.style = Paint.Style.FILL
        paint.alpha = 255
        paint.shader = glows.getOrNull(glow)
        canvas.save()
        canvas.translate(x, y)
        canvas.drawCircle(0f, 0f, h * 0.36f, paint)
        paint.shader = null
        val half = h * 0.18f
        val tall = h * 0.33f
        paint.color = 0x33FFFFFF
        canvas.drawRoundRect(-half, -tall, half, tall, h * 0.08f, h * 0.08f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = h * 0.018f
        paint.color = Color.WHITE
        canvas.drawRoundRect(-half, -tall, half, tall, h * 0.08f, h * 0.08f, paint)
        paint.style = Paint.Style.FILL
        paint.color = color
        canvas.drawCircle(0f, 0f, h * 0.055f, paint)
        canvas.restore()
    }
}
