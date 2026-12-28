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
import android.media.AudioManager
import android.os.Build
import android.util.Log
import com.music.bitchord.playback.AudioRouting
import com.music.bitchord.playback.audio.bitperfect.usb.UsbDirectDevices
import com.music.bitchord.playback.audio.bitperfect.usb.UsbdacDirectTransport
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The volume of the open exclusive output: the DAC's own control, the app's volume in front of
 * Android's bit-perfect mixer, and the step down when a DAC goes back to Android.
 *
 * [lock] is [BitPerfectOutput]'s monitor, always taken before [DacVolume]'s. `Locked` functions and
 * writes to the fields need it held.
 */
internal class DacVolumeControl(
    private val lock: Any,
    private val openOutput: () -> BitPerfectTransport?,
    private val parkedDac: () -> UsbdacDirectTransport?,
    private val appContext: () -> Context?,
    private val dacMemory: (Context) -> DacMemory,
    private val selectedOutputKind: (AudioManager?) -> AudioRouting.Kind?,
    private val normalOutputPending: (Context) -> Boolean,
) {
    private val active: BitPerfectTransport? get() = openOutput()
    private val parked: UsbdacDirectTransport? get() = parkedDac()

    /** The DAC's Feature Unit volume while direct USB output is open; null otherwise. */
    private val _hardwareVolume = MutableStateFlow<HardwareVolumeSnapshot?>(null)
    val hardwareVolume: StateFlow<HardwareVolumeSnapshot?> = _hardwareVolume.asStateFlow()
    private data class PendingVolume(val transport: UsbdacDirectTransport, val db: Double)
    private val pendingVolume = AtomicReference<PendingVolume?>(null)
    private data class PendingMute(val transport: UsbdacDirectTransport, val muted: Boolean)
    private val pendingMute = AtomicReference<PendingMute?>(null)
    val volumeExecutor = Executors.newSingleThreadExecutor { Thread(it, "BitChord-USB-volume") }

    /** Called by [UsbdacDirectTransport] when a hardware knob/button changes DAC volume. */
    fun onDirectUsbVolumeChanged(transport: UsbdacDirectTransport, snapshot: HardwareVolumeSnapshot?) {
        synchronized(lock) {
            if (active !== transport && parked !== transport) return
            synchronized(DacVolume) {
                if (pendingVolume.get() != null || pendingMute.get() != null) {
                    _hardwareVolume.value = snapshot
                } else {
                    publishVolume(snapshot)
                }
            }
        }
    }

    /** Where a change on [transport] is saved: its own memory, however late it arrives. */
    data class VolumeTarget(val transport: BitPerfectTransport, val dac: DacId, val kind: VolumeKind)
    @Volatile var volumeTarget: VolumeTarget? = null

    val volumeState = VolumeState()

    fun useVolumeMemory(dac: DacId, kind: VolumeKind) {
        if (volumeState.use(VolumeState.Memory(dac, kind))) {
            Log.i(TAG, "Volume memory: $kind (was ${volumeState.last?.kind ?: "none"})")
        }
    }

    fun directKind(transport: UsbdacDirectTransport) =
        if (transport.volume != null) VolumeKind.DIRECT_HARDWARE else VolumeKind.DIRECT_SOFTWARE

    /** The app's own volume and pre-computed gain for an open bit-perfect mixer output. */
    data class SinkVolume(
        val transport: BitPerfectTransport,
        val level: Float,
        val gain: Double,
        val dbSteps: FloatArray?,
    ) {
        fun withLevel(next: Float): SinkVolume = of(transport, next, dbSteps)

        companion object {
            fun of(transport: BitPerfectTransport, level: Float, dbSteps: FloatArray?): SinkVolume {
                val gain = MediaVolumeCurve.gainForTable(level, dbSteps)
                return SinkVolume(transport, level, gain, dbSteps)
            }
        }
    }
    @Volatile var sinkVolume: SinkVolume? = null

    /** Cached validated `STREAM_MUSIC` dB tables keyed by (deviceType, maxIndex); empty array = invalid. */
    private val mixerDbTableCache = java.util.concurrent.ConcurrentHashMap<Pair<Int, Int>, FloatArray>()

    fun sinkLevel(transport: BitPerfectTransport): Float? {
        if (transport.driver != BitPerfectDriver.ANDROID_MIXER) return null
        return sinkVolume?.takeIf { it.transport === transport }?.level ?: DacMemory.MEDIA_DEFAULT
    }

    fun sinkGain(transport: BitPerfectTransport): Double? {
        if (transport.driver != BitPerfectDriver.ANDROID_MIXER) return null
        return sinkVolume?.takeIf { it.transport === transport }?.gain
            ?: BitPerfectPcm.softwareGain(DacMemory.MEDIA_DEFAULT)
    }

    fun currentAndroidStreamState(audio: AudioManager?): Triple<Int, Int, Boolean>? {
        if (audio == null) return null
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max <= 0) return null
        val current = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val muted = runCatching { audio.isStreamMute(AudioManager.STREAM_MUSIC) }.getOrDefault(false)
        return Triple(current, max, muted)
    }

    fun mixerVolumeDbSteps(audio: AudioManager?): FloatArray? {
        if (audio == null || Build.VERSION.SDK_INT < 28) return null
        val usb = MixerTransport.usbDevice(audio) ?: return null
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max <= 0) return null
        val cached = mixerDbTableCache.computeIfAbsent(usb.type to max) {
            val raw = FloatArray(max + 1) { index ->
                runCatching { audio.getStreamVolumeDb(AudioManager.STREAM_MUSIC, index, usb.type) }
                    .getOrDefault(Float.NaN)
            }
            MediaVolumeCurve.validate(raw) ?: FloatArray(0)
        }
        return cached.takeIf { it.size >= 2 }
    }

    private val _volumeEvents = MutableStateFlow(0)

    /** Counts every change of a volume in force, so a screen reads Android's again. */
    val volumeEvents: StateFlow<Int> = _volumeEvents.asStateFlow()

    fun publishMediaVolume() {
        _volumeEvents.value += 1
    }

    val directHandbackCap = DirectHandbackCap()

    /**
     * Preserves an explicit listener adjustment made inside `ANDROID_MIXER` across same-device
     * sample-rate reopens until Android's own `STREAM_MUSIC` moves or the DAC disconnects.
     */
    private data class AndroidMixerSessionLevel(
        val usbDeviceId: Int,
        val level: Float,
        val streamIndex: Int,
        val streamMuted: Boolean,
    )
    @Volatile private var androidMixerSessionLevel: AndroidMixerSessionLevel? = null

    fun initialAndroidMixerLevelLocked(context: Context, audio: AudioManager?): Float {
        val attachedUsbId = UsbDirectDevices.manager(context)?.let(UsbDirectDevices::audioDevice)?.deviceId
        val handbackCapLevel = attachedUsbId?.let { directHandbackCap.consume(it) }
        val onDac = audio != null && mediaOnDac(audio)
        var streamState = if (onDac) currentAndroidStreamState(audio) else null
        if (handbackCapLevel != null && onDac && streamState != null) {
            val target = resolveDirectHandbackTargetIndex(
                currentIndex = streamState.first,
                maxIndex = streamState.second,
                directLevel = handbackCapLevel,
                isVolumeFixed = audio!!.isVolumeFixed,
            )
            if (target != null) {
                runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0) }
                publishMediaVolume()
                streamState = currentAndroidStreamState(audio)
            }
        }
        val session = androidMixerSessionLevel?.takeIf { attachedUsbId != null && it.usbDeviceId == attachedUsbId }
        val sessionMatchesStream = session != null && (
            streamState == null ||
                (session.streamIndex == streamState.first && session.streamMuted == streamState.third)
            )
        return resolveAndroidMixerInitialLevel(
            isVolumeFixed = audio?.isVolumeFixed == true,
            currentStreamVolume = streamState?.first,
            maxStreamVolume = streamState?.second,
            isStreamMuted = streamState?.third == true,
            directHandbackCap = handbackCapLevel,
            sessionLevel = session?.level,
            sessionMatchesStream = sessionMatchesStream,
        )
    }

    fun directHandbackLevel(direct: UsbdacDirectTransport): Float? {
        val hw = direct.volume
        if (hw != null && hw.available) {
            if ((hw.hasMute && hw.muted) || DacVolume.muted.value) return 0f
            return DacVolume.level.value?.takeIf(Float::isFinite)?.coerceIn(0f, 1f)
                ?: DacVolume.fractionOf(hw)
        }
        if (direct.softwareVolume) return direct.softwareLevel.coerceIn(0f, 1f)
        return null
    }

    fun forgetMixerSessionLevel() {
        androidMixerSessionLevel = null
    }

    fun clearUsbAndroidVolumeState() {
        directHandbackCap.clear()
        androidMixerSessionLevel = null
        volumeState.leave(VolumeKind.ANDROID_MEDIA)
        publishMediaVolume()
    }

    /**
     * Performs a single best-effort lower-only handoff of Android's visible `STREAM_MUSIC` slider
     * strictly when Direct USB just handed a still-attached DAC back to Android. Never raises volume,
     * never engages a software guard, and never runs on fresh USB plug-in.
     */
    fun applyDirectHandbackCapIfDue(context: Context) {
        synchronized(lock) {
            if (!directHandbackCap.isPending) return
            val open = active
            if (open is UsbdacDirectTransport || open?.driver == BitPerfectDriver.ANDROID_MIXER) return
            val audio = context.getSystemService(AudioManager::class.java) ?: return
            if (!mediaOnDac(audio)) return
            val attached = UsbDirectDevices.manager(context)?.let(UsbDirectDevices::audioDevice) ?: return
            val capLevel = directHandbackCap.consume(attached.deviceId) ?: return
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val current = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            val target = resolveDirectHandbackTargetIndex(
                currentIndex = current,
                maxIndex = max,
                directLevel = capLevel,
                isVolumeFixed = audio.isVolumeFixed,
            ) ?: return
            runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0) }
            publishMediaVolume()
        }
    }

    /** Refreshes UI volume listeners when Android's media volume changes externally. */
    fun onMediaVolumeChanged(context: Context) {
        synchronized(lock) {
            try {
                val audio = context.getSystemService(AudioManager::class.java) ?: return
                val open = active
                if (open !is UsbdacDirectTransport && open?.driver != BitPerfectDriver.ANDROID_MIXER) {
                    val streamState = currentAndroidStreamState(audio)
                    val session = androidMixerSessionLevel
                    if (session != null && streamState != null &&
                        (session.streamIndex != streamState.first || session.streamMuted != streamState.third)
                    ) {
                        androidMixerSessionLevel = null
                    }
                    if (directHandbackCap.isPending && !normalOutputPending(context)) {
                        applyDirectHandbackCapIfDue(context)
                    }
                }
            } finally {
                publishMediaVolume()
            }
        }
    }

    /**
     * Whether ReChord's media is on the USB DAC: Android routes media there and
     * the listener's pick, or the newest connection, does not send it elsewhere.
     */
    private fun mediaOnDac(audio: AudioManager): Boolean {
        val wanted = selectedOutputKind(audio) ?: AudioRouting.newestKind
        return (wanted == null || wanted == AudioRouting.Kind.USB) && mediaTargetsUsb(audio)
    }

    fun mediaTargetsUsb(audio: AudioManager): Boolean {
        val target = if (Build.VERSION.SDK_INT >= 33) {
            val media = android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .build()
            audio.getAudioDevicesForAttributes(media).firstOrNull()?.type
        } else {
            AudioRouting.activeOf(AudioRouting.outputDevices(audio), null)?.type
        }
        return target != null && AudioRouting.kindOf(target) == AudioRouting.Kind.USB
    }

    private fun recordAndroidMixerSessionLevel(level: Float) {
        appContext()?.let { ctx ->
            val attachedId = UsbDirectDevices.manager(ctx)?.let(UsbDirectDevices::audioDevice)?.deviceId
            val stream = currentAndroidStreamState(ctx.getSystemService(AudioManager::class.java))
            if (attachedId != null && stream != null) {
                androidMixerSessionLevel = AndroidMixerSessionLevel(
                    usbDeviceId = attachedId,
                    level = level,
                    streamIndex = stream.first,
                    streamMuted = stream.third,
                )
            }
        }
    }

    fun setSoftwareVolume(level: Float) {
        val clamped = level.coerceIn(0f, 1f)
        val (transport, dac, kind) = volumeTarget ?: run {
            // An output with no name to save under still follows the control.
            sinkVolume?.takeIf { it.transport === active }?.let {
                sinkVolume = it.withLevel(clamped)
                if (it.transport.driver == BitPerfectDriver.ANDROID_MIXER) {
                    recordAndroidMixerSessionLevel(clamped)
                }
            }
            return
        }
        if (active !== transport && parked !== transport) return
        if (transport is UsbdacDirectTransport) {
            if (!transport.softwareVolume) return
            transport.softwareLevel = clamped
        } else {
            sinkVolume = sinkVolume?.takeIf { it.transport === transport }?.withLevel(clamped)
                ?: SinkVolume.of(transport, clamped, dbSteps = null)
            if (transport.driver == BitPerfectDriver.ANDROID_MIXER) {
                recordAndroidMixerSessionLevel(clamped)
            }
        }
        appContext()?.let { context ->
            val memory = dacMemory(context)
            if (kind != VolumeKind.ANDROID_MEDIA) {
                memory.saveVolume(dac, kind, clamped)
            }
        }
    }

    fun publishVolume(snapshot: HardwareVolumeSnapshot?) {
        _hardwareVolume.value = snapshot
        _volumeEvents.value += 1
        DacVolume.onSnapshot(snapshot)
    }

    /**
     * Sets the DAC's own volume while direct USB output is open. Requests
     * arrive as fast as a slider moves; only the latest pending one is sent.
     */
    fun setHardwareVolume(db: Double) {
        val targetTransport = (active as? UsbdacDirectTransport) ?: parked ?: return
        if (pendingVolume.getAndSet(PendingVolume(targetTransport, db)) != null) return
        volumeExecutor.execute {
            val pending = pendingVolume.getAndSet(null) ?: return@execute
            // A retune hands the same DAC to a new transport; the change follows it.
            val transport = ((active as? UsbdacDirectTransport) ?: parked)
                ?.takeIf { it.usbDeviceId == pending.transport.usbDeviceId } ?: return@execute
            runCatching { transport.setVolume(pending.db) }
                .onSuccess { snapshot ->
                    val level = DacVolume.fractionOf(
                        snapshot.copy(currentDb = pending.db.coerceAtMost(snapshot.maxDb)),
                    )
                    volumeTarget?.takeIf { it.transport === transport }?.let { target ->
                        appContext()?.let { dacMemory(it).saveVolume(target.dac, target.kind, level) }
                    }
                    synchronized(lock) {
                        if (active !== transport && parked !== transport) return@onSuccess
                        synchronized(DacVolume) {
                            if (pendingVolume.get() == null && pendingMute.get() == null) {
                                publishVolume(snapshot)
                            } else {
                                _hardwareVolume.value = snapshot
                            }
                        }
                    }
                }
                .onFailure { Log.w(TAG, "USB volume change failed", it) }
        }
    }

    /** Mutes or unmutes the active Direct USB DAC's hardware Feature Unit when supported. */
    fun setHardwareMute(muted: Boolean) {
        val targetTransport = (active as? UsbdacDirectTransport) ?: parked ?: return
        if (pendingMute.getAndSet(PendingMute(targetTransport, muted)) != null) return
        volumeExecutor.execute {
            val pending = pendingMute.getAndSet(null) ?: return@execute
            val transport = ((active as? UsbdacDirectTransport) ?: parked)
                ?.takeIf { it.usbDeviceId == pending.transport.usbDeviceId } ?: return@execute
            val snapshot = runCatching { transport.setMute(pending.muted) }
                .onFailure { Log.w(TAG, "USB mute change failed", it) }
                .getOrNull()
                ?: transport.volume
            synchronized(lock) {
                if (active !== transport && parked !== transport) return@execute
                synchronized(DacVolume) {
                    if (pendingMute.get() == null && pendingVolume.get() == null) {
                        publishVolume(snapshot)
                    } else {
                        _hardwareVolume.value = snapshot
                    }
                }
            }
        }
    }

    companion object {
        private const val TAG = "BitPerfectOutput"

        /**
         * Resolves a one-time lower-only Android `STREAM_MUSIC` step when handing a DAC from Direct USB
         * back to Android. Returns null when fixed-volume, invalid, at/above 100%, or Android is already
         * at or below Direct USB's level.
         */
        fun resolveDirectHandbackTargetIndex(
            currentIndex: Int,
            maxIndex: Int,
            directLevel: Float,
            isVolumeFixed: Boolean,
        ): Int? {
            if (isVolumeFixed || maxIndex <= 0 || !directLevel.isFinite()) return null
            val clamped = directLevel.coerceIn(0f, 1f)
            if (clamped >= 1f) return null
            val desired = DacMemory.mediaIndex(clamped, maxIndex)
            return desired.takeIf { currentIndex > desired }
        }

        /**
         * Resolves the initial `ANDROID_MIXER` software volume level from Android's live `STREAM_MUSIC`
         * state, applying a one-time lower-only cap only when handing back directly from Direct USB.
         * Falls back safely to [DacMemory.MEDIA_DEFAULT] only when neither live stream nor in-session
         * state is readable (never failing loud at unity on an unsettled route).
         */
        fun resolveAndroidMixerInitialLevel(
            isVolumeFixed: Boolean,
            currentStreamVolume: Int?,
            maxStreamVolume: Int?,
            isStreamMuted: Boolean,
            directHandbackCap: Float?,
            sessionLevel: Float?,
            sessionMatchesStream: Boolean,
        ): Float {
            if (isVolumeFixed) return 1f
            val live = if (currentStreamVolume != null && maxStreamVolume != null && maxStreamVolume > 0) {
                if (isStreamMuted) 0f else (currentStreamVolume.toFloat() / maxStreamVolume).coerceIn(0f, 1f)
            } else {
                null
            }
            if (directHandbackCap != null && directHandbackCap.isFinite()) {
                val base = live ?: 1f
                return minOf(base, directHandbackCap.coerceIn(0f, 1f))
            }
            if (sessionLevel != null && sessionLevel.isFinite() && sessionMatchesStream) {
                return sessionLevel.coerceIn(0f, 1f)
            }
            return live ?: DacMemory.MEDIA_DEFAULT
        }
    }
}
