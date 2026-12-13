// SPDX-FileCopyrightText: 2026 ARMSX2 Contributors
// SPDX-License-Identifier: GPL-3.0+

package com.armsx2.remoteplay

import com.armsx2.runtime.MainActivityRuntime
import kr.co.iefriends.pcsx2.NativeApp
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.roundToInt

internal object RemotePlayCore {
    private val LEFT_STICK = intArrayOf(110, 111, 112, 113)
    private val RIGHT_STICK = intArrayOf(120, 121, 122, 123)

    fun setPadButton(port: Int, keycode: Int, value: Int, pressed: Boolean) {
        NativeApp.setPadButtonForPort(port, keycode, value, pressed)
    }

    fun setStick(port: Int, left: Boolean, x: Int, y: Int) {
        val keys = if (left) LEFT_STICK else RIGHT_STICK
        axis(port, negative = keys[3], positive = keys[1], value = x)
        axis(port, negative = keys[0], positive = keys[2], value = y)
    }

    private fun axis(port: Int, negative: Int, positive: Int, value: Int) {
        val d = value.coerceIn(0, 255) - 128
        val n = if (d < 0) d / 128f else d / 127f
        val range = (abs(n) * 32767f).roundToInt().coerceIn(0, 32767)
        NativeApp.setPadButtonForPort(port, positive, if (n > 0f) range else 0, n > 0f && range > 0)
        NativeApp.setPadButtonForPort(port, negative, if (n < 0f) range else 0, n < 0f && range > 0)
    }

    fun hostPlayer2(on: Boolean) {
        hostRemoteSlots(if (on) setOf(1) else emptySet())
    }

    /** Routes remote rumble and arms PS2 pad2 / Multitap ports for every active remote slot. */
    fun hostRemoteSlots(slots: Set<Int>) {
        NativeApp.sRemotePlayer2 = 1 in slots
        if (1 !in slots) NativeApp.sRemotePlayer2Rumble = 0
        for (i in 0 until NativeApp.sRemotePlayers.length()) {
            val active = i in slots
            NativeApp.sRemotePlayers.set(i, if (active) 1 else 0)
            if (!active) NativeApp.sRemotePlayerRumbles.set(i, 0)
        }
        val needPad2 = 1 in slots
        val needTap0 = slots.any { it in 2..4 }
        val needTap1 = slots.any { it in 5..7 }
        if (needPad2 || needTap0 || needTap1) {
            thread(name = "rp-pads", isDaemon = true) {
                if (needPad2) runCatching { NativeApp.enablePad2() }
                if (needTap0) runCatching { NativeApp.setMultitap(0, true) }
                if (needTap1) runCatching { NativeApp.setMultitap(1, true) }
            }
        }
    }

    fun runningGame(): String? {
        if (!runCatching { NativeApp.hasActiveVM() }.getOrDefault(false)) return null
        return MainActivityRuntime.currentGame.value?.title?.takeIf { it.isNotBlank() }
            ?: runCatching { NativeApp.getPauseGameTitle() }.getOrNull().orEmpty()
    }

    fun runningSerial(): String {
        if (!runCatching { NativeApp.hasActiveVM() }.getOrDefault(false)) return ""
        return MainActivityRuntime.currentGame.value?.serial.orEmpty()
    }

    fun remoteRumble(): Int = remoteRumble(1)

    fun remoteRumble(slot: Int): Int {
        if (isPaused()) return 0
        if (slot in 0 until NativeApp.sRemotePlayerRumbles.length()) {
            return NativeApp.sRemotePlayerRumbles.get(slot)
        }
        return if (slot == 1) NativeApp.sRemotePlayer2Rumble else 0
    }

    fun isPaused(): Boolean = runCatching { NativeApp.remotePlayPaused() }.getOrDefault(false)

    fun playRemoteRumble(deviceId: Int, large: Int, small: Int) = NativeApp.playRemoteRumble(deviceId, large, small)
}
