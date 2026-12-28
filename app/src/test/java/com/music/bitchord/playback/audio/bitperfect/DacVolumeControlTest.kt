package com.music.bitchord.playback.audio.bitperfect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The queue to a DAC's own control needs a real USB stream and is not covered here. */
class DacVolumeControlTest {
    private var open: BitPerfectTransport? = null
    private val control = DacVolumeControl(
        lock = Any(),
        openOutput = { open },
        parkedDac = { null },
        appContext = { null },
        dacMemory = { error("nothing is saved without a context") },
        selectedOutputKind = { null },
        normalOutputPending = { false },
    )

    private fun mixer(level: Float) =
        BitPerfectAudioSinkTest.FakeTransport(48_000, 2, 24, driver = BitPerfectDriver.ANDROID_MIXER).also {
            open = it
            control.sinkVolume = DacVolumeControl.SinkVolume.of(it, level, dbSteps = null)
        }

    private fun named(transport: BitPerfectTransport) {
        control.volumeTarget =
            DacVolumeControl.VolumeTarget(transport, DacId.usb("1:2:Maker:Dac", ""), VolumeKind.ANDROID_MEDIA)
    }

    @Test
    fun theLevelFollowsTheOpenMixerWithAndWithoutAName() {
        val transport = mixer(0.4f)
        control.setSoftwareVolume(0.5f)
        assertEquals(0.5f, control.sinkLevel(transport))
        named(transport)
        control.setSoftwareVolume(0.7f)
        assertEquals(0.7f, control.sinkLevel(transport))
        control.setSoftwareVolume(3f)
        assertEquals("never above full", 1f, control.sinkLevel(transport))
    }

    @Test
    fun aLateChangeDoesNotReachAnOutputThatIsNoLongerOpen() {
        val transport = mixer(0.4f)
        named(transport)
        open = null
        control.setSoftwareVolume(1f)
        assertEquals(0.4f, control.sinkLevel(transport))
    }

    @Test
    fun anOutputWithoutAKnownLevelNeverStartsAtFull() {
        val transport = mixer(1f)
        control.sinkVolume = null
        assertEquals(DacMemory.MEDIA_DEFAULT, control.sinkLevel(transport))
        assertNull(
            "only the mixer needs the app's volume",
            control.sinkLevel(BitPerfectAudioSinkTest.FakeTransport(48_000, 2, 24, driver = BitPerfectDriver.DIRECT_PCM)),
        )
    }

    @Test
    fun aHardwareChangeWithoutADacDoesNothing() {
        control.setHardwareVolume(0.0)
        control.setHardwareMute(true)
        assertNull(control.hardwareVolume.value)
        assertEquals(0, control.volumeEvents.value)
    }
}
