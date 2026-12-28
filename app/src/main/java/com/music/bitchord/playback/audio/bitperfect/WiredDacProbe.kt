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
import com.music.bitchord.playback.audio.bitperfect.route.DeviceProfiles
import java.util.concurrent.Executors

/**
 * What the internal or wired DAC can do: asked of Android once per output, on a thread of its own,
 * and saved. [lock] is [BitPerfectOutput]'s monitor.
 */
internal class WiredDacProbe(
    private val lock: Any,
    /** The open output, which a probe must not disturb. */
    private val active: () -> BitPerfectTransport?,
    /** New capabilities are known; called with [lock] held. */
    private val onProbed: () -> Unit,
) {
    private val probeExecutor = Executors.newSingleThreadExecutor { Thread(it, "ReChord-DAC-probe") }

    data class WiredCapabilities(
        val key: String,
        val aaudioExclusiveSupported: Boolean,
        val directRatesByDepth: Map<Int, Set<Int>>,
    )

    @Volatile var wiredCapabilities: WiredCapabilities? = null
        private set
    @Volatile private var probingWiredKey: String? = null
    private var wiredProbeGeneration: Long = 0L

    fun wiredKey(device: android.media.AudioDeviceInfo): String {
        val addr = if (Build.VERSION.SDK_INT >= 28) device.address.orEmpty() else ""
        return "${Build.FINGERPRINT}|${device.type}|$addr|${device.productName}"
    }

    private fun loadWiredCapabilities(context: Context, key: String): WiredCapabilities? {
        val encoded = context.getSharedPreferences(DacCapabilityStore.CAPABILITY_PREFS, Context.MODE_PRIVATE)
            .getString("$WIRED_CAP_PREFIX$key", null) ?: return null
        var aaudio = false
        val rates = LinkedHashMap<Int, Set<Int>>()
        for (part in encoded.split(';')) {
            if (part.startsWith("ex=")) {
                aaudio = part.substringAfter("ex=") == "1"
            } else if (':' in part) {
                val rate = part.substringBefore(':').toIntOrNull() ?: continue
                val depths = part.substringAfter(':').split(',').mapNotNullTo(LinkedHashSet()) { it.toIntOrNull() }
                if (depths.isNotEmpty()) rates[rate] = depths
            }
        }
        return WiredCapabilities(key, aaudio, rates)
    }

    private fun saveWiredCapabilities(context: Context, caps: WiredCapabilities) {
        val encoded = buildString {
            append("ex=").append(if (caps.aaudioExclusiveSupported) '1' else '0')
            for ((rate, depths) in caps.directRatesByDepth) {
                append(';').append(rate).append(':').append(depths.joinToString(","))
            }
        }
        context.getSharedPreferences(DacCapabilityStore.CAPABILITY_PREFS, Context.MODE_PRIVATE).edit()
            .putString("$WIRED_CAP_PREFIX${caps.key}", encoded)
            .remove("$LEGACY_WIRED_CAP_PREFIX${caps.key}")
            .apply()
    }

    fun ensureWiredCapabilities(context: Context, audio: AudioManager?) {
        val wired = audio?.let(ExclusiveTransport::wiredHiResDevice)
        if (wired == null) {
            wiredCapabilities = null
            probingWiredKey = null
            return
        }
        val key = wiredKey(wired)
        if (wiredCapabilities?.key == key) return
        val cached = loadWiredCapabilities(context, key)
        if (cached != null) {
            wiredCapabilities = cached
            return
        }
        // AudioManager.getDirectPlaybackSupport queries the current active route;
        // do not probe or persist wired capabilities while Bluetooth or USB is active.
        val allOutputs = AudioRouting.outputDevices(audio)
        val activeKind = allOutputs
            .let { AudioRouting.activeOf(it, null) }
            ?.let { AudioRouting.kindOf(it, allOutputs) }
        if (activeKind != AudioRouting.Kind.WIRED) return
        // Never open a competing AAudio Exclusive probe while an ExclusiveTransport is active:
        // Android either denies exclusive sharing (permanently recording ex=0) or disconnects live playback.
        if (active() is ExclusiveTransport) return
        if (probingWiredKey == key) return
        probingWiredKey = key
        val probeGen = wiredProbeGeneration
        val isPromotedBuiltIn = AudioRouting.isBuiltInDapSink(wired.type, allOutputs.map { it.type })
        val app = context.applicationContext
        probeExecutor.execute {
            val profile = DeviceProfiles.forWiredJack(
                productName = wired.productName?.toString().orEmpty(),
                isPromotedBuiltInSink = isPromotedBuiltIn,
            )
            val directMap = if (Build.VERSION.SDK_INT >= 29) {
                DirectAudioTrackTransport.probeCapabilities(allowFloat = profile.allowFloatDirectPcm)
            } else {
                emptyMap()
            }
            val aborted = synchronized(lock) {
                val shouldAbort = active() is ExclusiveTransport || wiredProbeGeneration != probeGen
                if (shouldAbort && probingWiredKey == key && wiredProbeGeneration == probeGen) {
                    probingWiredKey = null
                }
                shouldAbort
            }
            if (aborted) return@execute
            val aaudioOk = if (Build.VERSION.SDK_INT >= 27) {
                runCatching {
                    ExclusiveTransport.open(audio, 48_000, 2, 16, convert = true).close()
                    true
                }.getOrDefault(false)
            } else {
                false
            }
            val probed = WiredCapabilities(key, aaudioOk, directMap)
            var persisted = false
            synchronized(lock) {
                if (probingWiredKey == key && wiredProbeGeneration == probeGen) {
                    probingWiredKey = null
                    if (active() !is ExclusiveTransport) {
                        wiredCapabilities = probed
                        saveWiredCapabilities(app, probed)
                        persisted = true
                        onProbed()
                    }
                }
            }
            if (persisted) {
                Log.i(
                    TAG,
                    "Probed & persisted wired DAC (${wired.productName}): aaudioExclusive=$aaudioOk, directRates=${directMap.keys}",
                )
            }
        }
    }

    /** The capabilities of the output [key], read from the saved ones when they are not known yet. */
    fun capabilitiesFor(context: Context, key: String): WiredCapabilities? =
        wiredCapabilities?.takeIf { it.key == key }
            ?: loadWiredCapabilities(context, key)?.also { wiredCapabilities = it }

    /** Forgets all of it, a probe under way included. */
    fun forgetLocked(context: Context) {
        wiredProbeGeneration++
        wiredCapabilities = null
        probingWiredKey = null
        val prefs = context.applicationContext.getSharedPreferences(DacCapabilityStore.CAPABILITY_PREFS, Context.MODE_PRIVATE)
        val staleKeys = prefs.all.keys.filter {
            it.startsWith(WIRED_CAP_PREFIX) || it.startsWith(LEGACY_WIRED_CAP_PREFIX)
        }
        if (staleKeys.isNotEmpty()) {
            prefs.edit().apply { staleKeys.forEach(::remove) }.apply()
        }
    }

    private companion object {
        const val TAG = "BitPerfectOutput"
        const val WIRED_CAP_PREFIX = "wired_v2_"
        const val LEGACY_WIRED_CAP_PREFIX = "wired_"
    }
}
