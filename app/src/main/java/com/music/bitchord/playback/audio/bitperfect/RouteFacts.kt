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

import android.content.Context
import android.hardware.usb.UsbDevice
import android.media.AudioManager
import android.os.Build
import com.music.bitchord.data.settings.BitPerfectMode
import com.music.bitchord.data.settings.UsbDsdMode
import com.music.bitchord.playback.AudioRouting
import com.music.bitchord.playback.audio.bitperfect.route.AndroidUsbSnapshot
import com.music.bitchord.playback.audio.bitperfect.route.DeviceProfiles
import com.music.bitchord.playback.audio.bitperfect.route.OutputRoutePlanner
import com.music.bitchord.playback.audio.bitperfect.route.RouteMemory
import com.music.bitchord.playback.audio.bitperfect.route.SettingsSnapshot
import com.music.bitchord.playback.audio.bitperfect.route.StreamFormat
import com.music.bitchord.playback.audio.bitperfect.route.UsbDirectSnapshot
import com.music.bitchord.playback.audio.bitperfect.route.WiredSnapshot
import com.music.bitchord.playback.audio.bitperfect.usb.ExactPcmSupport
import com.music.bitchord.playback.audio.bitperfect.usb.UsbDirectDevices
import com.music.bitchord.playback.audio.bitperfect.usb.UsbdacNativeGuard
import com.music.bitchord.playback.audio.bitperfect.usb.UsbdacSessionHost
import com.music.bitchord.playback.audio.bitperfect.usb.UsbdacSessionOptions
import com.music.bitchord.playback.audio.bitperfect.usb.UsbdacTelemetry

/** Reads what each attached output offers for a stream. It decides nothing and changes nothing. */
internal class RouteFacts(
    private val capabilities: DacCapabilityStore,
    private val wiredProbe: WiredDacProbe,
    private val mayUseHardwareVolume: (Context, UsbDevice) -> Boolean,
    private val usbOptions: (Context, UsbDevice?) -> UsbdacSessionOptions,
    /** `(knownCapabilities, resolvedDsdMode)` for a DAC, a DSD bit rate and a channel count. */
    private val dsdState: (Context, UsbDevice, Int, Int, UsbdacSessionOptions) -> Pair<Boolean, DsdTransportMode>,
) {
    fun usbDirectSnapshot(
        context: Context,
        device: UsbDevice,
        usbSettings: RouteMemory.UsbSettings,
        settings: SettingsSnapshot,
        format: StreamFormat,
        inUse: Boolean,
    ): UsbDirectSnapshot {
        val attachment = usbSettings.attachment?.takeIf { it.isFor(device) }
        val base = UsbDirectSnapshot(device.deviceName, permitted = attachment?.permitted == true)
        if (!inUse || !base.permitted || !UsbdacNativeGuard.available) return base
        val dsdBitRate = format.dsdBitRate
        val caps = UsbdacSessionHost.cachedCapabilities(device.deviceId)
        val hardwareAvailable = mayUseHardwareVolume(context, device)
        if (dsdBitRate != null) {
            val options = usbOptions(context, device)
            val (known, resolved) = dsdState(context, device, dsdBitRate, format.channels, options)
            // Software volume is forbidden for DSD/DoP.
            val volMode = OutputRoutePlanner.volumeMode(
                hardwareAvailable = hardwareAvailable,
                softwareEnabled = false,
                fixedApproved = attachment?.fixedApproved == true,
            )
            // When capabilities were cleared (e.g. compatibility-mode switch), stay optimistic
            // so UsbdacDirectTransport.open() resolves DSD from the freshly opened session.
            val supported = DsdPolicy.rawDsdAllowedAfterPolicyChange(BitPerfectMode.USB_DIRECT, options.dsdMode, known, resolved) &&
                (known || UsbdacSessionHost.describe(device) != null)
            return base.copy(
                formatSupported = supported,
                volumeMode = volMode,
                convertedSupported = false,
                convertedVolumeMode = null,
            )
        }
        val options = usbOptions(context, device)
        val persistedPcm = capabilities.loadPersistedPcmCapabilities(context, device, options.compatibilityMode)
        val allowUac3Legacy = !UsbdacSessionHost.isUac3LegacyRejected(
            device.deviceId,
            format.sampleRate,
            format.channels,
            format.sourceBits,
        )
        val exactState = when {
            caps != null -> UsbdacSessionHost.supportsExactPcmState(
                caps,
                format.sampleRate,
                format.channels,
                format.sourceBits,
                allowUac3LegacyFallback = allowUac3Legacy,
                confirmedPcm = persistedPcm?.confirmedPcm.orEmpty(),
            )
            persistedPcm != null -> UsbdacSessionHost.supportsExactPcmState(
                persistedPcm,
                format.sampleRate,
                format.channels,
                format.sourceBits,
                allowUac3LegacyFallback = allowUac3Legacy,
            ).let { state ->
                // Multi-configuration devices (e.g. UAC3 + legacy config 0) may expose different
                // formats per configuration, so never rule out exact Direct USB from a saved "no".
                if (state == ExactPcmSupport.UNSUPPORTED && device.configurationCount > 1) {
                    ExactPcmSupport.UNCERTAIN
                } else {
                    state
                }
            }
            UsbdacSessionHost.describe(device) != null -> ExactPcmSupport.UNCERTAIN
            else -> ExactPcmSupport.UNSUPPORTED
        }
        val exact = exactState != ExactPcmSupport.UNSUPPORTED
        val exactUncertain = exactState == ExactPcmSupport.UNCERTAIN
        val effectiveUacVersion = caps?.uacVersion ?: persistedPcm?.uacVersion
        val uac3LegacyUntried = effectiveUacVersion == dev.usbdac.UacVersion.V3 && allowUac3Legacy
        val persistedSupportsPcm = persistedPcm?.supportsPcm?.takeUnless { !it && device.configurationCount > 1 }
        val supportsPcm = caps?.supportsPcm ?: persistedSupportsPcm ?: (UsbdacSessionHost.describe(device) != null)
        val converted = settings.convert && (supportsPcm || uac3LegacyUntried)
        val volMode = OutputRoutePlanner.volumeMode(
            hardwareAvailable = hardwareAvailable,
            softwareEnabled = usbSettings.softwareVolume,
            fixedApproved = attachment?.fixedApproved == true,
        )
        return base.copy(
            formatSupported = exact,
            exactUncertain = exactUncertain,
            volumeMode = volMode,
            convertedSupported = converted,
            convertedVolumeMode = if (converted) volMode else null,
        )
    }

    fun androidUsbSnapshot(
        audio: AudioManager,
        device: android.media.AudioDeviceInfo,
        format: StreamFormat,
        inUse: Boolean,
    ): AndroidUsbSnapshot {
        val profile = DeviceProfiles.forUsbOutput(device.productName?.toString().orEmpty())
        val base = AndroidUsbSnapshot(RouteMemory.ANDROID_ATTACHMENT + device.id, profile = profile)
        if (!inUse) return base
        val mixer = if (Build.VERSION.SDK_INT >= 34) {
            val profiles = MixerTransport.bitPerfectProfiles(audio, device).orEmpty()
            listOf(false, true).map { convert ->
                MixerTransport.bestFormat(
                    profiles, format.sampleRate, format.channels, format.sourceBits, convert,
                ) != null
            }
        } else {
            listOf(false, false)
        }
        return base.copy(
            mixerExact = mixer[0],
            mixerConverted = mixer[1],
            directDepths = directDepths(
                listOf(format.sampleRate),
                format.channels,
                cached = null,
                allowFloat = base.profile.allowFloatDirectPcm,
            ),
            nativeDepths = nativeDepths(device),
        )
    }

    fun wiredSnapshot(
        context: Context,
        device: android.media.AudioDeviceInfo,
        settings: SettingsSnapshot,
        format: StreamFormat,
        inUse: Boolean,
    ): WiredSnapshot {
        val key = wiredProbe.wiredKey(device)
        val profile = DeviceProfiles.forWiredJack(
            productName = device.productName?.toString().orEmpty(),
            isPromotedBuiltInSink = !AudioRouting.isExplicitWiredType(device.type),
        )
        val base = WiredSnapshot(RouteMemory.WIRED_ATTACHMENT + key, profile = profile)
        if (!inUse) return base
        val caps = wiredProbe.capabilitiesFor(context, key)
        // Capabilities are probed for stereo only.
        val cached = caps?.directRatesByDepth?.takeIf { format.channels == 2 }
        val rates = if (settings.convert) {
            val offered = cached?.keys?.takeIf { it.isNotEmpty() }?.toList()
                ?: device.sampleRates.takeIf { it.isNotEmpty() }?.toList()
                ?: BitPerfectPcm.STANDARD_RATES
            BitPerfectPcm.rankRates(format.sampleRate, offered + format.sampleRate).take(MAX_RATE_ATTEMPTS)
        } else {
            listOf(format.sampleRate)
        }
        return base.copy(
            aaudioExclusive = caps?.aaudioExclusiveSupported,
            directDepths = directDepths(rates, format.channels, cached, allowFloat = profile.allowFloatDirectPcm),
        )
    }

    /** The depths the output itself reports; empty when it reports none Direct PCM can use. */
    private fun nativeDepths(device: android.media.AudioDeviceInfo): Set<Int> {
        if (Build.VERSION.SDK_INT < 31) return emptySet()
        return device.encodings.map(MixerTransport::bits).filterTo(LinkedHashSet()) { it > 0 }
    }

    /** What Android offered for the USB output, for the log; numbers only. */
    fun androidUsbDetail(
        context: Context,
        audio: AudioManager,
        format: StreamFormat,
        transport: BitPerfectTransport,
    ): String {
        val device = MixerTransport.usbDevice(audio)
        val usb = UsbDirectDevices.manager(context)?.let(UsbDirectDevices::audioDevice)
        val mixer = if (device != null && Build.VERSION.SDK_INT >= 34) {
            MixerTransport.bitPerfectProfiles(audio, device)
                ?.map { "${it.format.sampleRate}/${MixerTransport.bits(it.format.encoding)}" }
        } else {
            null
        }
        val profiles = if (device != null && Build.VERSION.SDK_INT >= 31) {
            device.audioProfiles.map { profile ->
                "${OutputDiagnostics.encodingName(profile.format)}@${profile.sampleRates.sorted().joinToString(",")}"
            }
        } else {
            emptyList()
        }
        // An empty list means Android lists no limit; otherwise Android resamples a rate that is not in it.
        val rates = device?.sampleRates?.toSet().orEmpty()
        val rateListed = when {
            device == null -> "unknown"
            rates.isEmpty() -> "any"
            transport.sampleRate in rates -> "yes"
            else -> "no"
        }
        return OutputDiagnostics.androidUsbDetail(
            usbIds = usb?.let { "${UsbdacTelemetry.hex4(it.vendorId)}:${UsbdacTelemetry.hex4(it.productId)}" },
            mixerStatus = device?.let { MixerTransport.mixerStatus(audio, it) } ?: "no usb output",
            mixer = mixer,
            encodings = device?.encodings?.map(OutputDiagnostics::encodingName).orEmpty(),
            profiles = profiles,
            directDepths = directDepths(
                listOf(format.sampleRate),
                format.channels,
                cached = null,
                allowFloat = DeviceProfiles.forUsbOutput(
                    device?.productName?.toString().orEmpty(),
                ).allowFloatDirectPcm,
            )[format.sampleRate].orEmpty(),
            opened = transport.outputBits.takeIf { transport.driver == BitPerfectDriver.DIRECT_PCM },
            rateListed = rateListed,
            volume = "${audio.getStreamVolume(AudioManager.STREAM_MUSIC)}/${audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}",
            guardEngaged = false,
        )
    }

    /** What Direct PCM offers at each of [rates]; a probed capability is trusted over a new query. */
    private fun directDepths(
        rates: List<Int>,
        channels: Int,
        cached: Map<Int, Set<Int>>?,
        allowFloat: Boolean = true,
    ): Map<Int, Set<Int>> {
        if (Build.VERSION.SDK_INT < 29) return emptyMap()
        return rates.associateWith { rate ->
            DirectAudioTrackTransport.candidateDepths(allowFloat = allowFloat).filterTo(LinkedHashSet()) { bits ->
                cached?.get(rate)?.contains(bits) == true ||
                    DirectAudioTrackTransport.supports(rate, channels, bits, allowFloat = allowFloat)
            }
        }
    }

    /** What Android answered for the Android USB steps, for the log; see [OutputDiagnostics.androidSkipDetail]. */
    fun androidSkipDetail(audio: AudioManager, format: StreamFormat): String {
        val device = MixerTransport.usbDevice(audio)
        val mixerStatus = device?.let { MixerTransport.mixerStatus(audio, it) } ?: "no usb output"
        val mixerHasFormat = if (device != null && Build.VERSION.SDK_INT >= 34) {
            MixerTransport.bitPerfectProfiles(audio, device)?.any {
                it.format.sampleRate == format.sampleRate &&
                    MixerTransport.bits(it.format.encoding) >= format.sourceBits
            }
        } else {
            null
        }
        val probe = if (Build.VERSION.SDK_INT >= 29) {
            val allowFloat = DeviceProfiles.forUsbOutput(
                device?.productName?.toString().orEmpty(),
            ).allowFloatDirectPcm
            DirectAudioTrackTransport.candidateDepths(allowFloat = allowFloat).associateWith {
                DirectAudioTrackTransport.supports(format.sampleRate, format.channels, it, allowFloat = allowFloat)
            }
        } else {
            emptyMap()
        }
        val allOutputs = AudioRouting.outputDevices(audio)
        val route = allOutputs
            .let { AudioRouting.activeOf(it, null) }
            ?.let { AudioRouting.kindOf(it, allOutputs)?.name } ?: "none"
        return OutputDiagnostics.androidSkipDetail(mixerStatus, mixerHasFormat, probe, route)
    }

    private companion object {
        const val MAX_RATE_ATTEMPTS = 3
    }
}

/** Whether these remembered USB facts are about [device]. */
internal fun RouteMemory.UsbAttachment.isFor(device: UsbDevice): Boolean =
    deviceId == device.deviceId && deviceName == device.deviceName

internal object DsdPolicy {
    fun rawDsdAllowedAfterPolicyChange(
        effectiveMode: BitPerfectMode,
        dsdMode: UsbDsdMode,
        knownCapabilities: Boolean,
        resolvedMode: DsdTransportMode,
    ): Boolean {
        if (effectiveMode != BitPerfectMode.USB_DIRECT || dsdMode == UsbDsdMode.PCM) return false
        if (!knownCapabilities) return true
        return resolvedMode != DsdTransportMode.NONE
    }
}
