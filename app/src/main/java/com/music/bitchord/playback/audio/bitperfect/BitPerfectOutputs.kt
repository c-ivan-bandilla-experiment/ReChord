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

/** Why Bit-Perfect / Direct USB is currently paused or waiting rather than streaming exclusively. */
enum class DirectUsbBlockReason {
    DOLBY_ATMOS,
    PERMISSION_NEEDED,
    VOLUME_APPROVAL_NEEDED,
    USB_HOST_UNAVAILABLE,
    CAR_PROJECTION,
    NON_USB_OUTPUT,
    MULTICHANNEL,
    UNSUPPORTED_FORMAT,
    TEMPORARY_HOLD,
    WIRED_STANDARD_SELECTED,
    NATIVE_UNAVAILABLE,
}

/** What a [BitPerfectAudioSink] asks of [BitPerfectOutput], kept narrow so a test can stand in for it. */
internal interface BitPerfectOutputs {
    fun canOpen(sampleRate: Int, channels: Int, sourceBits: Int, requester: Any): Boolean

    fun canOpenRawDsd(dsdBitRate: Int, channels: Int, requester: Any): Boolean = false

    fun open(sampleRate: Int, channels: Int, sourceBits: Int, requester: Any): BitPerfectTransport

    fun openRawDsd(dsdBitRate: Int, channels: Int, requester: Any): BitPerfectTransport =
        throw BitPerfectTransportException("unsupported", kind = FailureKind.FORMAT_REJECTED)

    fun noteRawDsdFailed() = Unit

    fun release(requester: Any)

    fun publish(status: BitPerfectOutput.Status, requester: Any)

    fun publishIdle(requester: Any)

    fun isPolicyCurrent(transport: BitPerfectTransport): Boolean = true

    /** What changed under [transport], for the log; null while its policy still holds. */
    fun policyChange(transport: BitPerfectTransport): String? =
        if (isPolicyCurrent(transport)) null else "unknown"

    /** A new stream may try every candidate again. */
    fun newStream() = Unit

    /**
     * Records that [transport] failed. True when another candidate remains, so
     * the sink should release this one and [open] again.
     */
    fun recover(transport: BitPerfectTransport, reason: TransportFailure, requester: Any): Boolean = false

    fun reportAndroidMixerFallback(sampleRate: Int, channels: Int, sourceBits: Int, requester: Any) = Unit

    /** See [BitPerfectOutput.normalOutputPending]. */
    fun normalOutputPending(): Boolean

    /**
     * Whether the reopen after a failure must still wait. Direct USB tried again
     * on the same DAC waits only a short settle; anything else waits for
     * [normalOutputPending].
     */
    fun reopenPending(): Boolean = normalOutputPending()

    /** How long the sink may go on trying outputs after a fault before normal output plays instead. */
    fun failoverLimitMs(): Long = BitPerfectAudioSink.FAILOVER_LIMIT_MS

    /** The open output has played steadily, so its earlier faults no longer count. */
    fun onPlayedSteadily(transport: BitPerfectTransport) = Unit

    /** Called when [BitPerfectAudioSink] stops waiting to reopen at the failover time limit. */
    fun onFailoverTimeout(sampleRate: Int, channels: Int, sourceBits: Int, requester: Any) = Unit

    /** The volume the sink must apply to [transport]'s samples; null when it applies none. */
    fun softwareLevel(transport: BitPerfectTransport): Float? = null

    /** Linear gain the sink must apply to [transport]'s samples; null when it applies none. */
    fun softwareGain(transport: BitPerfectTransport): Double? =
        softwareLevel(transport)?.let(BitPerfectPcm::softwareGain)

    /** The share of the signal let through on [transport] while Android's volume cannot be lowered. */
    fun reductionGain(transport: BitPerfectTransport): Float = 1f

    /** The same for normal output. */
    fun normalReductionGain(): Float = 1f

    /** Silence to play on [transport] before the music; 0 when none is due. */
    fun leadInMs(transport: BitPerfectTransport): Int = 0

    /** The silence asked for on [transport] has been played through. */
    fun leadInPlayed(transport: BitPerfectTransport) = Unit

    /** Called once when [transport] confirms advancing audio on its verified route. */
    fun onTransportAdvancing(transport: BitPerfectTransport) = Unit

    /** The DAC may have switched away, so the next open is due its silence again. */
    fun forgetLeadIn() = Unit

    /** Normal output has let go of its Android track. */
    fun noteNormalOutputStopped() = Unit

    /**
     * Stops [requester]'s output but keeps the DAC claimed for its next open. True
     * when kept; otherwise the transport is still open, to be closed and released.
     */
    fun park(requester: Any): Boolean = false

    /** Gives back whatever [requester] left parked. */
    fun discardParked(requester: Any) = Unit

    /** Another app holds the audio, so an idle DAC is given up quickly. */
    fun audioTakenByAnotherApp(): Boolean = false

    /** How long Direct USB may keep the DAC through a passing loss of audio; null to give it up as usual. */
    fun briefFocusHoldMs(): Long? = null

    /**
     * Whether playback stands still because someone wants it to: the listener paused,
     * the queue ended or another app has the audio. False while it only waits for data.
     */
    fun pausedByListener(): Boolean = true

    /** Whether the reopen now due claims Direct USB again, rather than another output. */
    fun retriesDirectUsb(): Boolean = false

    /** Lets the phone sleep again after a [BitPerfectTransport.closeForRetry] that led nowhere. */
    fun releaseGuards(generation: Long) = Unit

    /** Playback stood still for [waitedMs] with no audio data; [resumed] when the data came. */
    fun noteDataWait(waitedMs: Long, resumed: Boolean) = Unit

    /** Playing music stood still for [waitedMs] with no audio data, for the [count]th time. */
    fun noteShortDataWait(waitedMs: Long, count: Int) = Unit

    /** Counts the listener's play and pause presses; see [FocusHandoff]. */
    fun listenerActions(): Int = 0
}
