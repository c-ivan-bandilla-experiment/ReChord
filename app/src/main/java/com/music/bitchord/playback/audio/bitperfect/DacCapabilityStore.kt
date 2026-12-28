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
import com.music.bitchord.BuildConfig
import com.music.bitchord.data.settings.UsbCompatibilityMode
import com.music.bitchord.playback.audio.bitperfect.usb.HardwareVolume
import com.music.bitchord.playback.audio.bitperfect.usb.HardwareVolumeFacts
import com.music.bitchord.playback.audio.bitperfect.usb.PersistedDsdCapabilities
import com.music.bitchord.playback.audio.bitperfect.usb.PersistedPcmCapabilities
import com.music.bitchord.playback.audio.bitperfect.usb.UsbDirectDevices
import com.music.bitchord.playback.audio.bitperfect.usb.UsbdacDirectTransport
import com.music.bitchord.playback.audio.bitperfect.usb.UsbdacSessionHost

/**
 * What Direct USB learned about each DAC and saved: its formats, the depth that worked and whether
 * its volume control does. [lock] is [BitPerfectOutput]'s monitor; `Locked` functions need it held.
 */
internal class DacCapabilityStore(private val lock: Any, private val appContext: () -> Context?) {

    /** Moves on with every reset, so an open that began before one does not save what it found. */
    @Volatile var capabilityResetGen: Long = 0L
        private set

    fun deviceKey(device: UsbDevice): String {
        // A serial distinguishes two identical models when Android exposes it.
        // Otherwise permission is remembered per USB model, not transient deviceId.
        val serial = runCatching { device.serialNumber }.getOrNull().orEmpty()
        return "${device.vendorId}:${device.productId}:${device.manufacturerName.orEmpty()}:" +
            "${device.productName.orEmpty()}:$serial"
    }

    /**
     * Lightweight deterministic fingerprint of [device]'s Android USB interface/endpoint descriptors
     * (zero USB I/O). Automatically invalidates persisted PCM capabilities if a dongle switches
     * physical UAC1 <-> UAC2 mode or updates descriptors while keeping the same VID:PID.
     */
    fun usbDescriptorSignature(device: UsbDevice): String {
        var hash = -0x340d631b7bdddcdbL // FNV-1a 64-bit offset basis
        fun mix(v: Int) {
            hash = (hash xor (v.toLong() and 0xffffffffL)) * 0x100000001b3L
        }
        mix(device.configurationCount)
        mix(device.interfaceCount)
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            mix(iface.id)
            mix(iface.alternateSetting)
            mix(iface.interfaceClass)
            mix(iface.interfaceSubclass)
            mix(iface.interfaceProtocol)
            mix(iface.endpointCount)
            for (e in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(e)
                mix(ep.address)
                mix(ep.type)
                mix(ep.maxPacketSize)
                mix(ep.interval)
            }
        }
        return java.lang.Long.toHexString(hash)
    }

    fun loadPersistedPcmCapabilities(
        context: Context,
        device: UsbDevice,
        compatibilityMode: UsbCompatibilityMode,
    ): PersistedPcmCapabilities? {
        val devKey = deviceKey(device)
        val expectedSig = usbDescriptorSignature(device)
        return context.getSharedPreferences(CAPABILITY_PREFS, Context.MODE_PRIVATE)
            .getString("$USB_PCM_CAP_PREFIX$devKey", null)
            ?.let(PersistedPcmCapabilities::decode)
            ?.takeIf {
                it.compatibilityMode == compatibilityMode &&
                    it.appVersionCode == BuildConfig.VERSION_CODE &&
                    it.descriptorSignature == expectedSig
            }
    }

    fun persistUsbCapabilities(
        context: Context,
        device: UsbDevice,
        capabilities: dev.usbdac.DacCapabilities,
        noteVolume: HardwareVolumeFacts.(dac: String) -> Unit,
        compatibilityMode: UsbCompatibilityMode,
        expectedResetGen: Long,
    ) {
        synchronized(lock) {
            if (capabilityResetGen != expectedResetGen) return
            val devKey = deviceKey(device)
            val sig = usbDescriptorSignature(device)
            val prefs = context.getSharedPreferences(CAPABILITY_PREFS, Context.MODE_PRIVATE)
            val existing = prefs.getString("$USB_PCM_CAP_PREFIX$devKey", null)
                ?.let(PersistedPcmCapabilities::decode)
            val pcm = PersistedPcmCapabilities.from(
                capabilities = capabilities,
                compatibilityMode = compatibilityMode,
                appVersionCode = BuildConfig.VERSION_CODE,
                descriptorSignature = sig,
                existing = existing,
            )
            prefs.edit()
                .putString(
                    "$USB_DSD_CAP_PREFIX$devKey",
                    PersistedDsdCapabilities.from(capabilities, compatibilityMode).encode(),
                )
                .putString("$USB_PCM_CAP_PREFIX$devKey", pcm.encode())
                .apply()
            hardwareVolumeFacts(context).noteVolume(devKey)
        }
    }

    /** Records a proven `(rate, sourceBits, negotiatedBits)` only once audio has genuinely advanced. */
    fun recordProvenExactPcmLocked(context: Context, transport: UsbdacDirectTransport) {
        if (transport.isConverted || transport.dsdMode != DsdTransportMode.NONE) return
        val device = UsbDirectDevices.manager(context)?.let(UsbDirectDevices::audioDevice)
            ?.takeIf { it.deviceId == transport.usbDeviceId } ?: return
        val devKey = deviceKey(device)
        val compat = transport.compatibilityMode
        val sig = usbDescriptorSignature(device)
        val prefs = context.getSharedPreferences(CAPABILITY_PREFS, Context.MODE_PRIVATE)
        val existing = prefs.getString("$USB_PCM_CAP_PREFIX$devKey", null)
            ?.let(PersistedPcmCapabilities::decode)
        val updated = PersistedPcmCapabilities.from(
            capabilities = transport.capabilities,
            compatibilityMode = compat,
            appVersionCode = BuildConfig.VERSION_CODE,
            descriptorSignature = sig,
            existing = existing,
        ).withConfirmedExactPcm(
            rate = transport.sourceRateHz,
            sourceBits = transport.sourceBits,
            negotiatedBits = transport.negotiatedRequestBits,
        )
        prefs.edit()
            .putString("$USB_PCM_CAP_PREFIX$devKey", updated.encode())
            .apply()
    }

    /** Clears a saved winning depth if a stream using that depth faults mid-playback. */
    fun clearPreferredDepthOnFailureLocked(transport: UsbdacDirectTransport) {
        if (transport.isConverted || transport.dsdMode != DsdTransportMode.NONE) return
        val context = appContext() ?: return
        val device = UsbDirectDevices.manager(context)?.let(UsbDirectDevices::audioDevice)
            ?.takeIf { it.deviceId == transport.usbDeviceId } ?: return
        val compat = transport.compatibilityMode
        val existing = loadPersistedPcmCapabilities(context, device, compat) ?: return
        val cleared = existing.withoutPreferredWireDepth(
            rate = transport.sourceRateHz,
            sourceBits = transport.sourceBits,
            matchingBits = transport.negotiatedRequestBits,
        )
        if (cleared !== existing) {
            context.getSharedPreferences(CAPABILITY_PREFS, Context.MODE_PRIVATE).edit()
                .putString("$USB_PCM_CAP_PREFIX${deviceKey(device)}", cleared.encode())
                .apply()
        }
    }

    fun hardwareVolumeFacts(context: Context) = HardwareVolumeFacts(
        object : HardwareVolumeFacts.Store {
            private val prefs = context.applicationContext
                .getSharedPreferences(CAPABILITY_PREFS, Context.MODE_PRIVATE)

            override fun flag(key: String) = if (prefs.contains(key)) prefs.getBoolean(key, false) else null
            override fun version(key: String) = if (prefs.contains(key)) prefs.getInt(key, 0) else null
            override fun putFlag(key: String, value: Boolean) = prefs.edit().putBoolean(key, value).apply()
            override fun putVersion(key: String, value: Int) = prefs.edit().putInt(key, value).apply()
            override fun remove(key: String) = prefs.edit().remove(key).apply()
        },
        appVersion = BuildConfig.VERSION_CODE,
    )

    fun knownHardwareVolume(context: Context, device: UsbDevice): HardwareVolume =
        hardwareVolumeFacts(context).known(
            deviceKey(device),
            reported = UsbdacSessionHost.cachedCapabilities(device.deviceId)?.hasHardwareVolume,
        )

    fun clearAttachedLocked(context: Context) {
        capabilityResetGen++
        val device = UsbDirectDevices.manager(context)?.let(UsbDirectDevices::audioDevice) ?: return
        UsbdacSessionHost.forgetCapabilities(device.deviceId)
        val devKey = deviceKey(device)
        context.getSharedPreferences(CAPABILITY_PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove("$USB_DSD_CAP_PREFIX$devKey")
            .remove("$USB_PCM_CAP_PREFIX$devKey")
            .apply()
    }

    /** What Direct USB saved about [device]'s DSD support under [compatibilityMode]. */
    fun loadPersistedDsdCapabilities(
        context: Context,
        device: UsbDevice,
        compatibilityMode: UsbCompatibilityMode,
    ): PersistedDsdCapabilities? = context.getSharedPreferences(CAPABILITY_PREFS, Context.MODE_PRIVATE)
        .getString("$USB_DSD_CAP_PREFIX${deviceKey(device)}", null)
        ?.let(PersistedDsdCapabilities::decode)
        ?.takeIf { it.compatibilityMode == compatibilityMode }

    /** Forgets every DAC, and what an open still under way is about to save. */
    fun clearAllLocked(context: Context) {
        val prefs = context.getSharedPreferences(CAPABILITY_PREFS, Context.MODE_PRIVATE)
        val staleKeys = prefs.all.keys.filter {
            it.startsWith(LEGACY_VOLUME_PREFIX) ||
                it.startsWith(USB_DSD_CAP_PREFIX) ||
                it.startsWith(USB_PCM_CAP_PREFIX) ||
                it.startsWith(HardwareVolumeFacts.PREFIX)
        }
        prefs.edit().apply { staleKeys.forEach(::remove) }.apply()
        capabilityResetGen++
    }

    companion object {
        const val CAPABILITY_PREFS = "rechord_dac_capabilities"
        const val LEGACY_VOLUME_PREFIX = "usb_sw_vol_"
        private const val USB_DSD_CAP_PREFIX = "usb_dsd_"
        private const val USB_PCM_CAP_PREFIX = "usb_pcm_"
    }
}
