package wifip2p.ui.app.ui

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator

/** The view sinks under the finger and springs back. Clicks work as before. */
@SuppressLint("ClickableViewAccessibility")
fun View.springPress() {
    setOnTouchListener { v, e ->
        val down = e.actionMasked == MotionEvent.ACTION_DOWN
        if (down || e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
            val size = if (down) 0.95f else 1f
            v.animate().scaleX(size).scaleY(size).setDuration(if (down) 90 else 320)
                .setInterpolator(if (down) DecelerateInterpolator() else OvershootInterpolator(3f)).start()
        }
        false
    }
}
