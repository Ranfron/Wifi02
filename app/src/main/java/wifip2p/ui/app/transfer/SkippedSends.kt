package wifip2p.ui.app.transfer

import java.util.Collections

/** Waiting files the person removed; the sender passes over them and carries on with the rest. */
object SkippedSends {
    private val sources: MutableSet<SendSource> = Collections.synchronizedSet(HashSet())

    fun add(source: SendSource) {
        sources.add(source)
    }

    operator fun contains(source: SendSource) = source in sources
}
