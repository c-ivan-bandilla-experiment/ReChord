package com.music.bitchord.playback.audio.bitperfect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LeadInSilenceTest {
    private val dac = DacId.usb("1:2:Maker:Dac", "")
    private val leadIn = LeadInSilence(Any()) { 500 }

    private fun open(rate: Int = 44_100): BitPerfectTransport =
        BitPerfectAudioSinkTest.FakeTransport(rate, 2, 24, driver = BitPerfectDriver.USB_DIRECT)
            .also { leadIn.leadTarget = it to dac }

    @Test
    fun aNewFormatGetsItOnce() {
        val first = open()
        assertEquals(500, leadIn.leadInMs(first))
        leadIn.leadInPlayed(first)
        assertEquals("the same format again", 0, leadIn.leadInMs(open()))
        val other = open(rate = 96_000)
        assertEquals(500, leadIn.leadInMs(other))
    }

    @Test
    fun aReopenDuringTheSilenceGetsItAgain() {
        leadIn.leadInMs(open())
        assertEquals(500, leadIn.leadInMs(open()))
    }

    @Test
    fun aDacThatMayHaveSwitchedAwayGetsItAgain() {
        val first = open()
        leadIn.leadInMs(first)
        leadIn.leadInPlayed(first)
        leadIn.forgetLeadIn()
        assertEquals(500, leadIn.leadInMs(open()))
    }

    @Test
    fun onlyTheOpenUsbDacGetsIt() {
        val old = open()
        open(rate = 96_000)
        assertEquals(0, leadIn.leadInMs(old))
        leadIn.refreshLeadIn(null)
        assertNull(leadIn.leadInChoice.value)
        leadIn.chosen(1_000)
        assertEquals(1_000, leadIn.leadInChoice.value)
    }
}
