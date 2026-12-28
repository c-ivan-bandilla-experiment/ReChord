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
import com.music.bitchord.playback.audio.bitperfect.usb.HardwareVolume
import com.music.bitchord.playback.audio.bitperfect.usb.UsbDirectDevices
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The listener's permission to play at full level through a DAC without a volume control. Asked
 * once per DAC and saved for that DAC only. [lock] is [BitPerfectOutput]'s monitor.
 */
internal class FixedVolumeApproval(
    private val lock: Any,
    private val capabilities: DacCapabilityStore,
    private val choseSoftwareVolume: (Context, UsbDevice) -> Boolean,
    /** Whether the attached DAC's own volume control is the one in use. */
    private val onHardwareVolume: (Boolean) -> Unit,
    /** The listener allowed a DAC, or took that back. */
    private val onChanged: (Context) -> Unit,
) {
    private val _fixedVolumeDevice = MutableStateFlow<BitPerfectOutput.FixedVolumeDevice?>(null)
    val fixedVolumeDevice: StateFlow<BitPerfectOutput.FixedVolumeDevice?> = _fixedVolumeDevice.asStateFlow()
    private val _fixedVolumeApprovalRequest = MutableStateFlow<BitPerfectOutput.FixedVolumeDevice?>(null)
    val fixedVolumeApprovalRequest: StateFlow<BitPerfectOutput.FixedVolumeDevice?> = _fixedVolumeApprovalRequest.asStateFlow()
    private var declinedDuringAttachment: String? = null

    fun isFixedVolumeApproved(context: Context, device: UsbDevice): Boolean =
        context.getSharedPreferences(FIXED_VOLUME_PREFS, Context.MODE_PRIVATE)
            .getBoolean(capabilities.deviceKey(device), false)

    fun refreshFixedVolumeDevice(context: Context, device: UsbDevice?) {
        if (device == null) {
            _fixedVolumeDevice.value = null
            _fixedVolumeApprovalRequest.value = null
            onHardwareVolume(false)
            declinedDuringAttachment = null
            return
        }
        val key = capabilities.deviceKey(device)
        val approved = isFixedVolumeApproved(context, device)
        val hardwareVolume = capabilities.knownHardwareVolume(context, device)
        val info = BitPerfectOutput.FixedVolumeDevice(
            key,
            device.productName?.takeIf(String::isNotBlank) ?: "USB DAC",
            approved,
            volumeKnown = hardwareVolume != HardwareVolume.UNKNOWN,
        )
        _fixedVolumeDevice.value = info
        if (approved || _fixedVolumeApprovalRequest.value?.key != key) {
            _fixedVolumeApprovalRequest.value = null
        }
        // Only shown here. What is remembered is written after a real open, in one place.
        onHardwareVolume(
            hardwareVolume == HardwareVolume.USABLE &&
                !choseSoftwareVolume(context, device),
        )
    }

    fun requestFixedVolumeApproval(context: Context, device: UsbDevice) {
        refreshFixedVolumeDevice(context, device)
        offerFixedVolumeApproval()
    }

    fun offerFixedVolumeApproval() {
        val info = _fixedVolumeDevice.value ?: return
        if (!info.approved && declinedDuringAttachment != info.key) {
            _fixedVolumeApprovalRequest.value = info
        }
    }

    /** Changes whenever the attached DAC, or what Direct USB is allowed to do with it, does. */
    fun usbAccessSignature(context: Context): String? {
        val manager = UsbDirectDevices.manager(context) ?: return null
        val device = UsbDirectDevices.audioDevice(manager) ?: return null
        return "${device.deviceId}:${manager.hasPermission(device)}:${isFixedVolumeApproved(context, device)}"
    }

    /** Explicit approval, once per connected DAC, after a warning dialog. */
    fun approveFixedVolume(context: Context) {
        val device = UsbDirectDevices.manager(context)?.let(UsbDirectDevices::audioDevice) ?: return
        val key = capabilities.deviceKey(device)
        val request = _fixedVolumeApprovalRequest.value
        if (request != null && request.key != key) return
        context.getSharedPreferences(FIXED_VOLUME_PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(key, true).apply()
        declinedDuringAttachment = null
        _fixedVolumeApprovalRequest.value = null
        onChanged(context)
        UsbDirectDevices.onChanged?.invoke()
    }

    /** Called by Settings or Audio Pipeline to request fixed-volume approval for the attached DAC. */
    fun requestCurrentFixedVolumeApproval(context: Context? = null) {
        if (_fixedVolumeDevice.value == null && context != null) {
            val device = UsbDirectDevices.manager(context)?.let(UsbDirectDevices::audioDevice)
            if (device != null) synchronized(lock) { refreshFixedVolumeDevice(context, device) }
        }
        _fixedVolumeDevice.value?.takeIf { !it.approved }?.let {
            declinedDuringAttachment = null
            _fixedVolumeApprovalRequest.value = it
        }
    }

    fun dismissFixedVolumeApproval() {
        declinedDuringAttachment = _fixedVolumeApprovalRequest.value?.key
        _fixedVolumeApprovalRequest.value = null
    }

    fun revokeFixedVolume(context: Context) {
        val device = UsbDirectDevices.manager(context)?.let(UsbDirectDevices::audioDevice) ?: return
        context.getSharedPreferences(FIXED_VOLUME_PREFS, Context.MODE_PRIVATE).edit()
            .remove(capabilities.deviceKey(device)).apply()
        onChanged(context)
        UsbDirectDevices.onChanged?.invoke()
    }

    private companion object {
        const val FIXED_VOLUME_PREFS = "rechord_usb_fixed_volume_approvals"
    }
}
