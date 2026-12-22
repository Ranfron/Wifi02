package wifip2p.ui.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import wifip2p.ui.app.R

/** Rings spreading from a phone while we look for the other one. Draws only while visible. */
class RadarView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val accent = context.getColor(R.color.brand_primary)
    private val phone = context.getDrawable(R.drawable.ic_phone)?.mutate()?.apply { setTint(context.getColor(R.color.brand_on_primary)) }
    private val motion = android.provider.Settings.Global.getFloat(
        context.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f
    ) > 0f

    override fun onDraw(canvas: Canvas) {
        val x = width / 2f
        val y = height / 2f
        val max = minOf(x, y)
        val core = max * 0.3f
        val time = if (motion) (SystemClock.uptimeMillis() % 2400) / 2400f else 0.5f
        paint.color = accent
        for (ring in 0..2) {
            val p = (time + ring / 3f) % 1f
            paint.alpha = ((1f - p) * 70).toInt()
            canvas.drawCircle(x, y, core + (max - core) * p, paint)
        }
        paint.alpha = 255
        canvas.drawCircle(x, y, core, paint)
        val half = (core * 0.55f).toInt()
        phone?.setBounds(x.toInt() - half, y.toInt() - half, x.toInt() + half, y.toInt() + half)
        phone?.draw(canvas)
        if (motion) postInvalidateOnAnimation()
    }
}
