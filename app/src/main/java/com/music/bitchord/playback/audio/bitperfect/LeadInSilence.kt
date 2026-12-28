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

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * When a USB DAC gets silence before the music, so it does not swallow the first notes while it
 * switches formats. [lock] is [BitPerfectOutput]'s monitor; this class has none of its own.
 */
internal class LeadInSilence(
    private val lock: Any,
    /** The silence saved for a DAC in milliseconds; null while that cannot be read yet. */
    private val savedMs: (DacId) -> Int?,
) {
    /**
     * What a USB DAC was last given its lead-in silence for: the format on the
     * wire, which is what the DAC switches on. A 16-bit track kept on a 24-bit
     * setup is no switch.
     */
    private data class LeadFormat(
        val dac: String,
        val driver: BitPerfectDriver,
        val sampleRate: Int,
        val outputBits: Int,
        val validBits: Int,
    )

    /** The DAC behind the open transport; null on an output that gets no lead-in. */
    @Volatile var leadTarget: Pair<BitPerfectTransport, DacId>? = null
    private var leadDue: Pair<BitPerfectTransport, LeadFormat>? = null
    private var leadHeard: LeadFormat? = null

    private val _leadInChoice = MutableStateFlow<Int?>(null)

    /** The attached USB DAC's lead-in silence in milliseconds; null without one. */
    val leadInChoice: StateFlow<Int?> = _leadInChoice.asStateFlow()

    fun leadInMs(transport: BitPerfectTransport): Int = synchronized(lock) {
        val (_, id) = leadTarget?.takeIf { it.first === transport } ?: return 0
        val format = LeadFormat(
            id.read.first(), transport.driver, transport.sampleRate, transport.outputBits, transport.validBits,
        )
        if (format == leadHeard) return 0
        // Not heard until played through: a reopen during the silence gets it again.
        leadHeard = null
        leadDue = transport to format
        savedMs(id) ?: 0
    }

    fun leadInPlayed(transport: BitPerfectTransport) = synchronized(lock) {
        leadDue?.takeIf { it.first === transport }?.let { leadHeard = it.second }
        Unit
    }

    fun forgetLeadIn() = synchronized(lock) {
        leadHeard = null
    }

    /** The attached USB DAC is now [id]. The caller holds [lock]. */
    fun refreshLeadIn(id: DacId?) {
        if (id == null) leadHeard = null
        _leadInChoice.value = id?.let(savedMs)
    }

    /** The listener picked [millis] for the attached DAC. The caller holds [lock]. */
    fun chosen(millis: Int) {
        leadHeard = null
        _leadInChoice.value = millis
    }
}
