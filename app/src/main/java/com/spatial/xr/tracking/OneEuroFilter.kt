package com.spatial.xr.tracking

import kotlin.math.PI
import kotlin.math.abs

/**
 * One-Euro velocity-adaptive low-pass filter (Casiez et al., CHI 2012)
 * with optional deadband and discontinuity snap guard.
 *
 * Replaces multi-stage stacked EMA filters with a single tunable smoothing stage:
 * - Low cutoff when hand is stationary (eliminates tremor)
 * - Higher cutoff proportional to speed when hand moves (minimal phase lag)
 * - Immediate snap when jump exceeds [snapThreshold] (no cross-workspace drag)
 */
class OneEuroFilter1D(
    var minCutoffHz: Float = 2.0f,
    var beta: Float = 12.0f,
    var dCutoffHz: Float = 2.0f,
    var deadband: Float = 0.0f,
    var snapThreshold: Float = 0.20f
) {
    private var initialized = false
    private var lastTimeSec = 0.0
    private var xPrev = 0f
    private var dxPrev = 0f

    fun reset() {
        initialized = false
        lastTimeSec = 0.0
        xPrev = 0f
        dxPrev = 0f
    }

    fun filter(value: Float, timestampSec: Double): Float {
        if (!initialized) {
            initialized = true
            lastTimeSec = timestampSec
            xPrev = value
            dxPrev = 0f
            return value
        }

        val diff = value - xPrev
        val absDiff = abs(diff)

        // Discontinuity snap guard: teleport/re-acquisition snaps immediately
        if (snapThreshold > 0f && absDiff > snapThreshold) {
            lastTimeSec = timestampSec
            xPrev = value
            dxPrev = 0f
            return value
        }

        // Optional micro-deadband
        if (deadband > 0f && absDiff < deadband) {
            lastTimeSec = timestampSec
            return xPrev
        }

        val dt = (timestampSec - lastTimeSec).coerceIn(1e-4, 0.25).toFloat()
        lastTimeSec = timestampSec

        val dx = diff / dt
        val aD = smoothingAlpha(dt, dCutoffHz)
        val dxHat = dxPrev + aD * (dx - dxPrev)
        dxPrev = dxHat

        val cutoff = (minCutoffHz + beta * abs(dxHat)).coerceAtLeast(0.01f)
        val aX = smoothingAlpha(dt, cutoff)
        val xHat = xPrev + aX * (value - xPrev)
        xPrev = xHat
        return xHat
    }

    companion object {
        private fun smoothingAlpha(dt: Float, cutoffHz: Float): Float {
            val tau = 1.0f / (2.0f * PI.toFloat() * cutoffHz)
            return 1.0f / (1.0f + tau / dt)
        }
    }
}

class OneEuroFilter3D(
    minCutoffHz: Float = 2.0f,
    beta: Float = 12.0f,
    dCutoffHz: Float = 2.0f,
    snapThreshold: Float = 0.20f
) {
    private val fx = OneEuroFilter1D(minCutoffHz, beta, dCutoffHz, 0f, snapThreshold)
    private val fy = OneEuroFilter1D(minCutoffHz, beta, dCutoffHz, 0f, snapThreshold)
    private val fz = OneEuroFilter1D(minCutoffHz, beta, dCutoffHz, 0f, snapThreshold)

    fun updateParams(minCutoffHz: Float, beta: Float, dCutoffHz: Float, snapThreshold: Float) {
        fx.minCutoffHz = minCutoffHz; fx.beta = beta; fx.dCutoffHz = dCutoffHz; fx.snapThreshold = snapThreshold
        fy.minCutoffHz = minCutoffHz; fy.beta = beta; fy.dCutoffHz = dCutoffHz; fy.snapThreshold = snapThreshold
        fz.minCutoffHz = minCutoffHz; fz.beta = beta; fz.dCutoffHz = dCutoffHz; fz.snapThreshold = snapThreshold
    }

    fun reset() {
        fx.reset()
        fy.reset()
        fz.reset()
    }

    fun filterInto(x: Float, y: Float, z: Float, timestampSec: Double, out: FloatArray, offset: Int) {
        out[offset] = fx.filter(x, timestampSec)
        out[offset + 1] = fy.filter(y, timestampSec)
        out[offset + 2] = fz.filter(z, timestampSec)
    }
}
