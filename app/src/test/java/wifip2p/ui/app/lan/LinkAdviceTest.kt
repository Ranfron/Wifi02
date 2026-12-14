package wifip2p.ui.app.lan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkAdviceTest {

    @Test
    fun bandsFromFrequency() {
        assertEquals(WifiBand.GHZ_2_4, LinkAdvice.bandOf(2412))
        assertEquals(WifiBand.GHZ_2_4, LinkAdvice.bandOf(2462))
        assertEquals(WifiBand.GHZ_5, LinkAdvice.bandOf(5180))
        assertEquals(WifiBand.GHZ_5, LinkAdvice.bandOf(5745))
        assertEquals(WifiBand.GHZ_6, LinkAdvice.bandOf(5955))
        assertEquals(WifiBand.GHZ_6, LinkAdvice.bandOf(6415))
        assertEquals(WifiBand.UNKNOWN, LinkAdvice.bandOf(-1))
        assertEquals(WifiBand.UNKNOWN, LinkAdvice.bandOf(0))
    }

    @Test
    fun onlyTwoPointFourIsSlow() {
        assertTrue(LinkAdvice.isSlowBand(LinkInfo(2437, 72, -50)))
        assertFalse(LinkAdvice.isSlowBand(LinkInfo(5180, 433, -50)))
        assertFalse(LinkAdvice.isSlowBand(LinkInfo(-1, 0, -50)))
    }

    @Test
    fun expectedSpeedIsAboutHalfOfTheLinkRate() {
        assertEquals(5, LinkAdvice.expectedMegabytesPerSecond(LinkInfo(2437, 72, -50)))   // 72 Mbps -> ~4.5 MB/s
        assertEquals(14, LinkAdvice.expectedMegabytesPerSecond(LinkInfo(5180, 230, -50)))
        assertEquals(27, LinkAdvice.expectedMegabytesPerSecond(LinkInfo(5180, 433, -50)))
        assertNull(LinkAdvice.expectedMegabytesPerSecond(LinkInfo(5180, 0, -50)))
    }

    @Test
    fun signalLevels() {
        assertEquals(2, LinkAdvice.signalLevel(-45))
        assertEquals(1, LinkAdvice.signalLevel(-65))
        assertEquals(0, LinkAdvice.signalLevel(-80))
    }
}
