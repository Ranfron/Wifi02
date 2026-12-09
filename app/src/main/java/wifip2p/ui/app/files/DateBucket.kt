package wifip2p.ui.app.files

import java.util.Calendar
import java.util.TimeZone

/** The section header a file falls under in the picker ("Today", "Yesterday", ...). */
enum class DateBucket {
    TODAY, YESTERDAY, THIS_WEEK, THIS_MONTH, EARLIER;

    companion object {
        /** Which bucket [millis] belongs to, seen from [now]. A time in the future counts as today. */
        fun of(millis: Long, now: Long, zone: TimeZone = TimeZone.getDefault()): DateBucket {
            val days = Math.round((startOfDay(now, zone) - startOfDay(millis, zone)) / DAY_MS.toDouble())
            return when {
                days <= 0L -> TODAY
                days == 1L -> YESTERDAY
                days < 7L -> THIS_WEEK
                days < 30L -> THIS_MONTH
                else -> EARLIER
            }
        }

        private const val DAY_MS = 86_400_000L

        private fun startOfDay(millis: Long, zone: TimeZone): Long {
            val calendar = Calendar.getInstance(zone)
            calendar.timeInMillis = millis
            calendar.set(Calendar.HOUR_OF_DAY, 0)
            calendar.set(Calendar.MINUTE, 0)
            calendar.set(Calendar.SECOND, 0)
            calendar.set(Calendar.MILLISECOND, 0)
            return calendar.timeInMillis
        }
    }
}
