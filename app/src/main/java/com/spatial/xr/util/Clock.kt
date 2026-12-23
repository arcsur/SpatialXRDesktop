package com.spatial.xr.util

/**
 * Deterministic time source allowing state machines and gesture timers
 * to run identically on live hardware and headless replay tests.
 */
interface Clock {
    fun nowMs(): Long
    fun nowNs(): Long
}

object SystemClockImpl : Clock {
    override fun nowMs(): Long = System.currentTimeMillis()
    override fun nowNs(): Long = System.nanoTime()
}

class FakeClock(initialMs: Long = 1000L) : Clock {
    private var currentNs: Long = initialMs * 1_000_000L

    override fun nowMs(): Long = currentNs / 1_000_000L

    override fun nowNs(): Long = currentNs

    fun advanceMs(deltaMs: Long) {
        currentNs += deltaMs * 1_000_000L
    }

    fun advanceNs(deltaNs: Long) {
        currentNs += deltaNs
    }

    fun setMs(ms: Long) {
        currentNs = ms * 1_000_000L
    }
}
