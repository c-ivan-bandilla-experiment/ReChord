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

import com.music.bitchord.data.settings.BitPerfectMode
import com.music.bitchord.playback.AudioRouting
import com.music.bitchord.playback.audio.bitperfect.route.RoutePlan
import com.music.bitchord.playback.audio.bitperfect.route.SkipReason

/** Decides, from facts it is given, what the listener is told about why Bit-Perfect is not playing. */
internal object BlockReasonRules {
    fun shouldClearPlannedSkips(
        plannedMode: BitPerfectMode?,
        plannedAndroidUsbId: Int?,
        currentMode: BitPerfectMode,
        currentAndroidUsbId: Int?,
    ): Boolean = plannedMode != null &&
        (plannedMode != currentMode || plannedAndroidUsbId != currentAndroidUsbId)

    /**
     * Single source of truth for displaying [DirectUsbBlockReason] across Audio Pipeline,
     * Settings fidelity cards, and Bit-Perfect rows: hides all reasons when Bit-Perfect is OFF
     * and hides per-track reasons (`UNSUPPORTED_FORMAT`, `MULTICHANNEL`) when no track is active.
     */
    fun visibleBlockReason(
        reason: DirectUsbBlockReason?,
        bitPerfectMode: BitPerfectMode,
        hasActiveTrack: Boolean,
    ): DirectUsbBlockReason? = reason.takeIf {
        bitPerfectMode != BitPerfectMode.OFF &&
            (hasActiveTrack || (it != DirectUsbBlockReason.UNSUPPORTED_FORMAT && it != DirectUsbBlockReason.MULTICHANNEL))
    }

    fun filterPlanSkipsForBlockReason(
        mode: BitPerfectMode,
        plan: RoutePlan,
        androidMixerConverted: Boolean,
    ): List<SkipReason> = when {
        mode == BitPerfectMode.USB_DIRECT ->
            plan.skipped.filter { it.driver == BitPerfectDriver.USB_DIRECT }.map { it.reason }
        mode == BitPerfectMode.USB_ANDROID && plan.candidates.isEmpty() ->
            plan.skipped.mapNotNull { skip ->
                if (skip.reason == SkipReason.UNSUPPORTED && !androidMixerConverted) null
                else skip.reason
            }
        else -> emptyList()
    }

    /** Pure JVM-testable resolver for all 11 Bit-Perfect / Direct USB gates. */
    fun resolveBlockReason(
        configuredMode: BitPerfectMode,
        dolbyAtmos: Boolean,
        effectiveMode: BitPerfectMode,
        statusActive: Boolean,
        activeDriver: String?,
        nativeAvailable: Boolean,
        isCarProjection: Boolean,
        selectedOutputKind: AudioRouting.Kind?,
        newestOutputKind: AudioRouting.Kind?,
        hasUsbDirectDevice: Boolean,
        hasAndroidUsbDevice: Boolean,
        hasWiredHiResDevice: Boolean,
        wiredHiResDriver: com.music.bitchord.data.settings.WiredHiResDriver,
        directPermitted: Boolean,
        volumeApprovalNeeded: Boolean,
        systemOutputHold: Boolean,
        lastChannels: Int?,
        lastPlanSkips: List<SkipReason>,
        remoteSpeakerActive: Boolean = false,
        statusExact: Boolean = false,
        statusDacLimited: Boolean = false,
    ): DirectUsbBlockReason? {
        if (configuredMode == BitPerfectMode.OFF || remoteSpeakerActive) return null
        if (dolbyAtmos) return DirectUsbBlockReason.DOLBY_ATMOS
        if (statusActive) {
            if (configuredMode != BitPerfectMode.USB_DIRECT ||
                activeDriver == BitPerfectDriver.USB_DIRECT.label ||
                (statusExact && !statusDacLimited)
            ) {
                return null
            }
            return when {
                hasUsbDirectDevice && !directPermitted -> DirectUsbBlockReason.PERMISSION_NEEDED
                hasUsbDirectDevice && volumeApprovalNeeded -> DirectUsbBlockReason.VOLUME_APPROVAL_NEEDED
                else -> null
            }
        }
        if (isCarProjection) return DirectUsbBlockReason.CAR_PROJECTION
        if (configuredMode == BitPerfectMode.USB_DIRECT) {
            if (!nativeAvailable) return DirectUsbBlockReason.NATIVE_UNAVAILABLE
            val activeKind = selectedOutputKind ?: newestOutputKind
            if (activeKind != null && activeKind != AudioRouting.Kind.USB && (hasUsbDirectDevice || hasAndroidUsbDevice)) {
                return DirectUsbBlockReason.NON_USB_OUTPUT
            }
            if (!hasUsbDirectDevice && hasAndroidUsbDevice) {
                return DirectUsbBlockReason.USB_HOST_UNAVAILABLE
            }
            if (hasUsbDirectDevice) {
                if (!directPermitted) return DirectUsbBlockReason.PERMISSION_NEEDED
                if (volumeApprovalNeeded) return DirectUsbBlockReason.VOLUME_APPROVAL_NEEDED
            }
        }
        if (hasWiredHiResDevice && !hasUsbDirectDevice && !hasAndroidUsbDevice &&
            wiredHiResDriver == com.music.bitchord.data.settings.WiredHiResDriver.STANDARD_AUDIO_TRACK
        ) {
            return DirectUsbBlockReason.WIRED_STANDARD_SELECTED
        }
        val routeKind = selectedOutputKind ?: newestOutputKind
        if ((hasUsbDirectDevice || hasAndroidUsbDevice) &&
            effectiveMode == BitPerfectMode.OFF && routeKind != null &&
            routeKind != AudioRouting.Kind.USB &&
            !(routeKind == AudioRouting.Kind.WIRED && hasWiredHiResDevice)
        ) {
            return DirectUsbBlockReason.NON_USB_OUTPUT
        }
        if (hasUsbDirectDevice || hasAndroidUsbDevice) {
            if (lastChannels != null && lastChannels > 2) return DirectUsbBlockReason.MULTICHANNEL
            if (systemOutputHold) return DirectUsbBlockReason.TEMPORARY_HOLD
            if (SkipReason.VOLUME_APPROVAL_NEEDED in lastPlanSkips) return DirectUsbBlockReason.VOLUME_APPROVAL_NEEDED
            if (SkipReason.PERMISSION_NEEDED in lastPlanSkips) return DirectUsbBlockReason.PERMISSION_NEEDED
            if (SkipReason.UNSUPPORTED in lastPlanSkips) return DirectUsbBlockReason.UNSUPPORTED_FORMAT
            if (SkipReason.FAILED in lastPlanSkips || SkipReason.STALLED in lastPlanSkips) {
                return DirectUsbBlockReason.TEMPORARY_HOLD
            }
        }
        return null
    }
}
