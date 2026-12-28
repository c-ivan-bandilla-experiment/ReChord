/*
 * Copyright (C) 2026 BitChord Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 */
package com.music.bitchord.playback.audio.bitperfect

import com.music.bitchord.playback.AudioRouting
import com.music.bitchord.playback.audio.bitperfect.route.AndroidWarmup
import com.music.bitchord.playback.audio.bitperfect.usb.DacReturnWindow
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Waits in silence for a USB DAC that dropped off while it played, and says when that wait ends.
 * [lock] is [BitPerfectOutput]'s monitor; `Locked` functions need it held.
 */
internal class DacReturnWait(
    private val lock: Any,
    private val clock: () -> Long,
    /** The DAC Direct USB holds or is claiming. */
    private val claim: () -> DirectClaim?,
    /** The sink that plays, or was about to. */
    private val requester: () -> Any?,
    /** The listener paused, or another app has the audio. */
    private val playbackHeld: () -> Boolean,
    private val wantsDirectUsb: () -> Boolean,
    private val lookForDac: () -> Look?,
    /** The state of the phone, for the log. */
    private val surroundings: () -> String,
    /** Called without [lock] when a wait is over. */
    private val onEnded: (BitPerfectOutput.DacReturnEnd) -> Unit,
) {
    class DirectClaim(val deviceId: Int, val usbIds: String)

    /** The DAC attached now: null ids without one. */
    class Look(val usbIds: String?, val permitted: Boolean)

    /** The DAC whose loss playback was already paused for. */
    var lastDetachNotifiedDeviceId: Int? = null

    val open: Boolean get() = window.open
    val state: DacReturnWindow.State get() = window.state
    val deviceId: Int get() = window.deviceId
    fun close() = window.close()

    /** Guarded by [lock], except for a glance at [DacReturnWindow.open]. */
    private val window = DacReturnWindow(clock)

    /** The sink whose DAC is waited for; no other may take the DAC first. */
    var dacReturnFor: Any? = null
    private var dacReturnLookedAtMs = 0L
    private val dacReturnTimer by lazy {
        Executors.newSingleThreadScheduledExecutor { Thread(it, "ReChord-DAC-return").apply { isDaemon = true } }
    }

    val awaitingDacReturn: Boolean
        get() = window.open && synchronized(lock) {
            pollDacReturnLocked()
            window.open
        }

    /** A wait ended without the DAC, and playback has not been paused for it yet. */
    private var dacReturnPauseOwed = false

    /** Whether playback must pause now because a DAC stayed away. True once for each such wait. */
    fun takeDacReturnPause(): Boolean = synchronized(lock) {
        pollDacReturnLocked(now = true)
        dacReturnPauseOwed.also { dacReturnPauseOwed = false }
    }

    fun dacReturnWaiting(): Boolean = window.open && synchronized(lock) {
        pollDacReturnLocked()
        window.state == DacReturnWindow.State.WAITING
    }

    /** Waits for the DAC [deviceId] to come back, if it was playing and still should be. */
    fun beginDacReturnLocked(deviceId: Int): Boolean {
        if (window.isFor(deviceId)) {
            window.begin(deviceId, "")
            return true
        }
        val held = claim()?.takeIf { it.deviceId == deviceId } ?: return false
        if (lastDetachNotifiedDeviceId == deviceId || playbackHeld()) return false
        if (!wantsDirectUsb()) return false
        dacReturnFor = requester()
        window.begin(deviceId, held.usbIds)
        dacReturnLookedAtMs = 0L
        com.music.bitchord.data.AppDiagnostics.recordUsb(
            "USB DAC ${held.usbIds} gone while playing: waiting for it to return, ${surroundings()}",
        )
        // The stream looks by itself while it plays; these make sure the wait ends without it too.
        for (delay in listOf(DacReturnWindow.WINDOW_MS, DacReturnWindow.WINDOW_MS + DacReturnWindow.SETTLE_MS, DacReturnWindow.LIMIT_MS)) {
            dacReturnTimer.schedule(
                { synchronized(lock) { pollDacReturnLocked(now = true) } }, delay + 20L, TimeUnit.MILLISECONDS,
            )
        }
        return true
    }

    private fun pollDacReturnLocked(now: Boolean = false) {
        if (!window.open) return
        val picked = AudioRouting.selectedKind
        // What the listener or another app decides counts at once.
        if (playbackHeld() || AudioRouting.remoteSpeakerActive ||
            (picked != null && picked != AudioRouting.Kind.USB)
        ) {
            endDacReturnLocked(BitPerfectOutput.DacReturnEnd.CANCELLED)
            return
        }
        val modeChanged = !wantsDirectUsb()
        val atMs = clock()
        if (!now && !modeChanged && atMs - dacReturnLookedAtMs < AndroidWarmup.POLL_MS) return
        dacReturnLookedAtMs = atMs
        val found = lookForDac() ?: return
        if (modeChanged) {
            // The new mode plays on through an attached DAC. Without one it must not start on the phone speaker.
            endDacReturnLocked(if (found.usbIds != null) BitPerfectOutput.DacReturnEnd.CANCELLED else BitPerfectOutput.DacReturnEnd.EXPIRED)
            return
        }
        val state = window.look(found.usbIds, found.permitted)
        if (state == DacReturnWindow.State.EXPIRED || window.waitedMs >= DacReturnWindow.LIMIT_MS) {
            endDacReturnLocked(BitPerfectOutput.DacReturnEnd.EXPIRED)
        }
    }

    fun endDacReturnLocked(end: BitPerfectOutput.DacReturnEnd) {
        val waited = window.waitedMs
        if (end == BitPerfectOutput.DacReturnEnd.EXPIRED) {
            lastDetachNotifiedDeviceId = window.deviceId
            dacReturnPauseOwed = true
            window.expire()
        } else {
            window.close()
        }
        dacReturnFor = null
        com.music.bitchord.data.AppDiagnostics.recordUsb(
            when (end) {
                BitPerfectOutput.DacReturnEnd.RETURNED -> "USB DAC returned: playing again after $waited ms"
                BitPerfectOutput.DacReturnEnd.EXPIRED -> "USB DAC did not return within $waited ms: playback paused"
                BitPerfectOutput.DacReturnEnd.CANCELLED -> "stopped waiting for the USB DAC after $waited ms"
            },
        )
        dacReturnTimer.execute { onEnded(end) }
    }

    /** The listener pressed play after that pause, or a new track starts. */
    fun forgetExpiredDacReturn() {
        synchronized(lock) {
            if (window.state == DacReturnWindow.State.EXPIRED) window.close()
        }
    }

    /** The stream has run out of time to play again: playback pauses, as for a DAC that stays away. */
    fun giveUpDacReturn() {
        synchronized(lock) {
            if (window.open) endDacReturnLocked(BitPerfectOutput.DacReturnEnd.EXPIRED)
        }
    }

    /** What an open is told while the DAC is away: the stream waits, silent, and asks again. */
    fun awaitingDac(cause: Throwable? = null) = BitPerfectTransportException(
        "usb_detached", cause, FailureKind.ROUTE_CHANGED, awaitsHandback = true, retrySame = true,
    )
}
