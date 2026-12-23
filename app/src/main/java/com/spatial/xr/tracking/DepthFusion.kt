package com.spatial.xr.tracking

import kotlin.math.abs

/**
 * Fuses binocular stereo disparity depth with monocular palm-span depth while
 * rejecting unrectified fisheye SAD outliers and enforcing physically plausible
 * frame-to-frame depth velocity limits.
 */
class DepthFusion(
    private val config: TrackingConfig = TrackingConfig()
) {
    private val filter = OneEuroFilter1D(
        minCutoffHz = config.depthMinCutoffHz,
        beta = config.depthBeta,
        dCutoffHz = 1.5f,
        deadband = config.depthDeadbandMeters,
        snapThreshold = 0f // Never snap depth on stereo outliers while tracked
    )

    private var hasLastDepth = false
    private var lastDepth = -0.55f

    companion object {
        const val MIN_DEPTH_METERS = -1.30f
        const val MAX_DEPTH_METERS = -0.22f
        const val MAX_STEREO_MONO_DISAGREEMENT_METERS = 0.22f
        const val MAX_DELTA_PER_FRAME_METERS = 0.08f
    }

    fun reset() {
        filter.reset()
        hasLastDepth = false
        lastDepth = -0.55f
    }

    /**
     * Returns Pair(filteredDepthMeters, usedStereo).
     */
    fun update(stereoDepth: Float, monoDepth: Float, timestampSec: Double): Pair<Float, Boolean> {
        val clampedMono = monoDepth.coerceIn(MIN_DEPTH_METERS, MAX_DEPTH_METERS)
        val stereoPlausible = stereoDepth < -0.18f &&
            stereoDepth in MIN_DEPTH_METERS..MAX_DEPTH_METERS &&
            abs(stereoDepth - clampedMono) <= MAX_STEREO_MONO_DISAGREEMENT_METERS

        // Blend plausible stereo with monocular anchor to eliminate hard mode-switch steps
        val fusedRaw = if (stereoPlausible) {
            stereoDepth * 0.65f + clampedMono * 0.35f
        } else {
            clampedMono
        }

        // Slew-rate limiter: reject impossible single-frame depth teleports (> 8cm per frame)
        val rateLimited = if (hasLastDepth) {
            val delta = (fusedRaw - lastDepth).coerceIn(-MAX_DELTA_PER_FRAME_METERS, MAX_DELTA_PER_FRAME_METERS)
            lastDepth + delta
        } else {
            fusedRaw
        }

        filter.minCutoffHz = config.depthMinCutoffHz
        filter.beta = config.depthBeta
        filter.deadband = config.depthDeadbandMeters
        filter.snapThreshold = 0f

        val smoothed = filter.filter(rateLimited, timestampSec).coerceIn(MIN_DEPTH_METERS, MAX_DEPTH_METERS)
        lastDepth = smoothed
        hasLastDepth = true
        return Pair(smoothed, stereoPlausible)
    }
}
