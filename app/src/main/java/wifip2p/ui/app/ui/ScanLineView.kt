package wifip2p.ui.app.ui

import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.cos

/** A band of light moving up and down inside the scan frame. */
class ScanLineView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val paint = Paint()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        paint.shader = LinearGradient(0f, 0f, 0f, h * 0.16f, 0x0066E9FF, 0xB366E9FF.toInt(), Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        val t = (SystemClock.uptimeMillis() % 2400) / 2400f
        val inset = width * 0.07f
        val band = height * 0.16f
        canvas.save()
        canvas.translate(0f, inset + (height - 2 * inset - band) * (0.5f - 0.5f * cos(t * 2 * PI.toFloat())))
        canvas.drawRect(inset, 0f, width - inset, band, paint)
        canvas.restore()
        postInvalidateOnAnimation()
    }
}
