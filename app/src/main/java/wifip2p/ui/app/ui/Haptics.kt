package wifip2p.ui.app.ui

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View

/** A short tap in the hand when something arrives. Uses the system's own haptics, so no permission, and it obeys the person's touch-feedback setting. */
object Haptics {
    fun received(view: View) {
        val constant = if (Build.VERSION.SDK_INT >= 30) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.VIRTUAL_KEY
        }
        view.performHapticFeedback(constant)
    }
}
