package wifip2p.ui.app.transfer

/**
 * A hook for the threads that move the bytes (the readers, the writers, the session threads). The engine is plain
 * Kotlin; the app sets [boost] to raise their priority, so that Android does not park them on a little core while the
 * screen is dimmed. Nothing happens when no hook is set (the tests).
 */
object ThreadTuning {
    @Volatile
    var boost: Runnable? = null

    /** Call as the first thing a data-moving thread does. */
    @JvmStatic
    fun apply() {
        try {
            boost?.run()
        } catch (_: Throwable) {
        }
    }
}
