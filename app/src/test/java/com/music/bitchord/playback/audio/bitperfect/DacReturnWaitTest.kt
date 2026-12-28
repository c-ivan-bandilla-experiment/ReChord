package com.music.bitchord.playback.audio.bitperfect

import com.music.bitchord.playback.audio.bitperfect.BitPerfectOutput.DacReturnEnd
import com.music.bitchord.playback.audio.bitperfect.usb.DacReturnWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class DacReturnWaitTest {
    private var now = 10_000L
    private var held = false
    private var direct = true
    private var attached: DacReturnWait.Look? = DacReturnWait.Look(null, false)
    private val ended = LinkedBlockingQueue<DacReturnEnd>()
    private val lock = Any()
    private val sink = Any()
    private val wait = DacReturnWait(
        lock = lock,
        clock = { now },
        claim = { DacReturnWait.DirectClaim(7, "1234:abcd") },
        requester = { sink },
        playbackHeld = { held },
        wantsDirectUsb = { direct },
        lookForDac = { attached },
        surroundings = { "" },
        onEnded = { ended += it },
    )

    private fun begin() = synchronized(lock) { wait.beginDacReturnLocked(7) }
    private fun end() = ended.poll(5, TimeUnit.SECONDS)

    @Test
    fun aDacThatComesBackMayBeOpenedByTheSinkThatLostIt() {
        assertTrue(begin())
        assertTrue(wait.awaitingDacReturn)
        assertTrue(wait.dacReturnFor === sink)
        attached = DacReturnWait.Look("1234:abcd", true)
        now += 1_000L
        assertTrue("it settles first", wait.dacReturnWaiting())
        now += DacReturnWindow.SETTLE_MS
        assertFalse(wait.dacReturnWaiting())
        assertTrue(wait.open)
        synchronized(lock) { wait.endDacReturnLocked(DacReturnEnd.RETURNED) }
        assertEquals(DacReturnEnd.RETURNED, end())
        assertFalse(wait.takeDacReturnPause())
    }

    @Test
    fun aDacThatStaysAwayPausesPlaybackOnce() {
        assertTrue(begin())
        now += DacReturnWindow.WINDOW_MS
        assertTrue(wait.takeDacReturnPause())
        assertFalse(wait.takeDacReturnPause())
        assertEquals(DacReturnEnd.EXPIRED, end())
        assertFalse("its loss is not waited for twice", begin())
        wait.forgetExpiredDacReturn()
        assertEquals(DacReturnWindow.State.IDLE, wait.state)
    }

    @Test
    fun aPauseByTheListenerEndsTheWait() {
        assertTrue(begin())
        held = true
        assertFalse(wait.awaitingDacReturn)
        assertEquals(DacReturnEnd.CANCELLED, end())
        assertFalse(wait.takeDacReturnPause())
    }

    @Test
    fun nothingIsWaitedForWhilePausedOrInAnotherMode() {
        held = true
        assertFalse(begin())
        held = false
        direct = false
        assertFalse(begin())
        assertFalse(synchronized(lock) { wait.beginDacReturnLocked(8) })
    }

    @Test
    fun aModeChangeWithoutADacPauses() {
        assertTrue(begin())
        direct = false
        assertTrue(wait.takeDacReturnPause())
        assertEquals(DacReturnEnd.EXPIRED, end())
    }
}
