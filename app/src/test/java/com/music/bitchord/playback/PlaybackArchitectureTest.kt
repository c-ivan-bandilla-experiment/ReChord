package com.music.bitchord.playback

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Keeps playback from drifting back into one file. See docs/PLAYBACK-ARCHITECTURE.md. */
class PlaybackArchitectureTest {
    private val playback: File = listOf("src/main/java", "app/src/main/java")
        .map { File(it, "com/music/bitchord/playback") }
        .first { it.isDirectory }

    private val sources = playback.walkTopDown().filter { it.extension == "kt" }.toList()

    private fun File.code() = readLines().filterNot {
        val line = it.trim()
        line.startsWith("*") || line.startsWith("//") || line.startsWith("/*")
    }

    private fun filesCalling(call: String) = sources
        .filter { file -> file.code().any { call in it } }
        .map { it.relativeTo(playback).invariantSeparatorsPath }

    @Test
    fun onlyTheOutputRouterPicksThePlayersDevice() {
        assertEquals(listOf("output/OutputRouter.kt"), filesCalling(".setPreferredAudioDevice("))
    }

    @Test
    fun outputChangesReachTheCoordinatorThroughOneDoor() {
        assertEquals(listOf("PlaybackService.kt"), filesCalling("outputCoordinator.request("))
        val requests = File(playback, "PlaybackService.kt").code().count { "outputCoordinator.request(" in it }
        assertEquals(1, requests)
    }

    /**
     * The session's facade refreshes after the player's callbacks. Read from one,
     * it is a step behind, and the watch shows "loading" for the whole song.
     */
    @Test
    fun widgetsAndTheWatchAreToldWhatThePlayerSaysNow() {
        val publish = File(playback, "PlaybackService.kt").code()
            .dropWhile { "private fun publishWidgetState(" !in it }
            .takeWhile { it != "    }" }
        assertTrue(publish.any { "val reported: Player = sessionFacade?.currentDelegate ?: exoPlayer" in it })
        assertTrue(publish.none { "mediaSession" in it })
    }

    /** It once lost its only caller, and no report described the DAC for months. */
    @Test
    fun theDacsDescriptionReachesTheLog() {
        assertEquals(listOf("audio/bitperfect/BitPerfectOutput.kt"), filesCalling("AppDiagnostics.noteUsbOpen("))
    }

    @Test
    fun theServiceOnlyGetsSmaller() {
        val lines = File(playback, "PlaybackService.kt").readLines().size
        assertTrue(
            "PlaybackService.kt has $lines lines. Put new behaviour in its own unit; " +
                "lower the budget when the file shrinks.",
            lines <= SERVICE_LINE_BUDGET,
        )
    }

    /** Its parts were moved out one by one; what is new belongs in one of them, or in its own. */
    @Test
    fun theDacOwnerOnlyGetsSmaller() {
        val lines = File(playback, "audio/bitperfect/BitPerfectOutput.kt").readLines().size
        assertTrue(
            "BitPerfectOutput.kt has $lines lines. Put new behaviour in its own unit; " +
                "lower the budget when the file shrinks.",
            lines <= DAC_OWNER_LINE_BUDGET,
        )
    }

    /** The parts share the owner's lock. One of their own could deadlock with it. */
    @Test
    fun thePartsOfTheDacOwnerHaveNoLockOfTheirOwn() {
        val parts = listOf(
            "LeadInSilence", "DacCapabilityStore", "WiredDacProbe", "RouteFacts",
            "FixedVolumeApproval", "DacReturnWait", "DacVolumeControl",
        )
        for (part in parts) {
            val code = File(playback, "audio/bitperfect/$part.kt").code()
            assertTrue(part, code.none { "@Synchronized" in it || "synchronized(this" in it || "= Any()" in it })
        }
    }

    private companion object {
        const val SERVICE_LINE_BUDGET = 2_550
        const val DAC_OWNER_LINE_BUDGET = 3_048
    }
}
