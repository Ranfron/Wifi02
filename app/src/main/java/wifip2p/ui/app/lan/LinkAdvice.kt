package wifip2p.ui.app.lan

import kotlin.math.roundToInt

enum class WifiBand { GHZ_2_4, GHZ_5, GHZ_6, UNKNOWN }

/** What the Wi-Fi connection of this phone looks like right now (the guest of a hotspot or router sees it). */
data class LinkInfo(val frequencyMhz: Int, val linkSpeedMbps: Int, val rssiDbm: Int)

/**
 * Turns the numbers Android gives about a Wi-Fi connection into something a person can act on. The band matters most:
 * a phone hotspot is on 2.4 GHz unless it was set otherwise, and 2.4 GHz tops out near 10 MB/s in practice, while 5 GHz
 * (what the app asks for with Wi-Fi Direct) reaches 30-40 MB/s. Pure, so it is tested without a phone.
 */
object LinkAdvice {

    fun bandOf(frequencyMhz: Int): WifiBand = when (frequencyMhz) {
        in 2400..2500 -> WifiBand.GHZ_2_4
        in 4900..5900 -> WifiBand.GHZ_5
        in 5925..7125 -> WifiBand.GHZ_6
        else -> WifiBand.UNKNOWN
    }

    /** True when the connection is on 2.4 GHz, where the radio alone limits a file transfer to roughly 10 MB/s. */
    fun isSlowBand(info: LinkInfo): Boolean = bandOf(info.frequencyMhz) == WifiBand.GHZ_2_4

    /**
     * A rough ceiling for real transfers: TCP over Wi-Fi gets about half of the link rate (the rest is air-time for
     * headers, acknowledgements and retries). Null when the link rate is not known.
     */
    fun expectedMegabytesPerSecond(info: LinkInfo): Int? =
        if (info.linkSpeedMbps <= 0) null else (info.linkSpeedMbps * 0.5 / 8.0).roundToInt().coerceAtLeast(1)

    fun bandLabel(band: WifiBand): String = when (band) {
        WifiBand.GHZ_2_4 -> "2.4 GHz"
        WifiBand.GHZ_5 -> "5 GHz"
        WifiBand.GHZ_6 -> "6 GHz"
        WifiBand.UNKNOWN -> "?"
    }

    /** "weak" / "fair" / "good" signal from the RSSI, for the one line on the screen. */
    fun signalLevel(rssiDbm: Int): Int = when {
        rssiDbm >= -60 -> 2
        rssiDbm >= -72 -> 1
        else -> 0
    }
}
