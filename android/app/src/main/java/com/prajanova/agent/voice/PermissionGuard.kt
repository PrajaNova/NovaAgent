package com.prajanova.agent.voice

const val PERMISSION_ARM_MS = 600L

/** Monotonic clock for the cards' tap guards, shared by the VM, bubble, and cards. */
fun permissionClockMs(): Long = System.nanoTime() / 1_000_000
