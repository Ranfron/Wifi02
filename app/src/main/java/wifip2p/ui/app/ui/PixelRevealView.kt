package wifip2p.ui.app.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.provider.Settings
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator

/**
 * A received picture that "assembles" itself: it appears as big coloured blocks and sharpens step by step until it is the
 * picture (about 0.6 s). It is only the little preview on the "just received" card - drawn from a small copy of the
 * picture, on the UI thread, once. With animations switched off in the system settings it simply shows the picture.
 */
class PixelRevealView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clip = Path()
    private val src = Rect()
    private val dst = RectF()

    /** Coarse to fine; the last one is the picture itself. */
    private var stages: List<Bitmap> = emptyList()
    private var stage = 0
    private var animator: ValueAnimator? = null

    /** Shows [bitmap] with the assemble effect. The view does not keep or recycle the bitmap's owner's copy. */
    fun reveal(bitmap: Bitmap) {
        animator?.cancel()
        stages = makeStages(bitmap)
        val animate = animationsOn() && isAttachedToWindow
        if (!animate || stages.size < 2) {
            stage = stages.size - 1
            invalidate()
            return
        }
        stage = 0
        val anim = ValueAnimator.ofInt(0, stages.size - 1)
        anim.duration = 620
        anim.interpolator = DecelerateInterpolator(1.4f)
        anim.addUpdateListener {
            val next = it.animatedValue as Int
            if (next != stage) {
                stage = next
                invalidate()
            }
        }
        animator = anim
        anim.start()
        invalidate()
    }

    fun clear() {
        animator?.cancel()
        stages = emptyList()
        invalidate()
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        clip.reset()
        val r = 12f * density
        clip.addRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), r, r, Path.Direction.CW)
    }

    override fun onDraw(canvas: Canvas) {
        val bitmap = stages.getOrNull(stage) ?: return
        if (width <= 0 || height <= 0) {
            return
        }
        // centre-crop the picture into the square
        val bw = bitmap.width
        val bh = bitmap.height
        val viewRatio = width.toFloat() / height
        val bitmapRatio = bw.toFloat() / bh
        if (bitmapRatio > viewRatio) {
            val w = (bh * viewRatio).toInt().coerceAtLeast(1)
            src.set((bw - w) / 2, 0, (bw - w) / 2 + w, bh)
        } else {
            val h = (bw / viewRatio).toInt().coerceAtLeast(1)
            src.set(0, (bh - h) / 2, bw, (bh - h) / 2 + h)
        }
        dst.set(0f, 0f, width.toFloat(), height.toFloat())
        val save = canvas.save()
        canvas.clipPath(clip)
        // coarse stages are shown as hard blocks, the last one smoothly
        paint.isFilterBitmap = stage == stages.size - 1
        canvas.drawBitmap(bitmap, src, dst, paint)
        canvas.restoreToCount(save)
    }

    private fun animationsOn(): Boolean = try {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
    } catch (_: Exception) {
        true
    }

    companion object {
        /** How many times smaller each stage is than the picture, coarse to fine (the picture itself comes last). */
        val FACTORS = intArrayOf(32, 16, 8, 4, 2)

        /** The stages of [source]: small copies that are drawn blown up, and [source] last. */
        fun makeStages(source: Bitmap): List<Bitmap> {
            val list = ArrayList<Bitmap>()
            for (factor in FACTORS) {
                val w = source.width / factor
                val h = source.height / factor
                if (w < 2 || h < 2) {
                    continue
                }
                list.add(Bitmap.createScaledBitmap(source, w, h, true))
            }
            list.add(source)
            return list
        }
    }
}
