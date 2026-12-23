package com.spatial.xr.tracking

/**
 * Single centralized configuration for hand tracking filtering, depth estimation,
 * and identity disambiguation. Supports live hot-tuning via ADB `tune_tracking`.
 */
data class TrackingConfig(
    @Volatile var jointMinCutoffHz: Float = 2.0f,
    @Volatile var jointBeta: Float = 12.0f,
    @Volatile var jointDCutoffHz: Float = 2.0f,
    @Volatile var depthMinCutoffHz: Float = 1.2f,
    @Volatile var depthBeta: Float = 5.0f,
    @Volatile var depthDeadbandMeters: Float = 0.012f,
    @Volatile var snapJumpMeters: Float = 0.20f,
    @Volatile var stereoMaxAvgSad: Float = 28.0f,
    @Volatile var claspProximityNormThreshold: Float = 0.18f
) {
    fun applyOverrides(params: Map<String, String>): Map<String, Float> {
        val applied = mutableMapOf<String, Float>()
        params["jointMinCutoffHz"]?.toFloatOrNull()?.coerceIn(0.1f, 30f)?.let {
            jointMinCutoffHz = it; applied["jointMinCutoffHz"] = it
        }
        params["jointBeta"]?.toFloatOrNull()?.coerceIn(0f, 50f)?.let {
            jointBeta = it; applied["jointBeta"] = it
        }
        params["jointDCutoffHz"]?.toFloatOrNull()?.coerceIn(0.1f, 30f)?.let {
            jointDCutoffHz = it; applied["jointDCutoffHz"] = it
        }
        params["depthMinCutoffHz"]?.toFloatOrNull()?.coerceIn(0.1f, 30f)?.let {
            depthMinCutoffHz = it; applied["depthMinCutoffHz"] = it
        }
        params["depthBeta"]?.toFloatOrNull()?.coerceIn(0f, 50f)?.let {
            depthBeta = it; applied["depthBeta"] = it
        }
        params["depthDeadbandMeters"]?.toFloatOrNull()?.coerceIn(0f, 0.10f)?.let {
            depthDeadbandMeters = it; applied["depthDeadbandMeters"] = it
        }
        params["snapJumpMeters"]?.toFloatOrNull()?.coerceIn(0.05f, 1.0f)?.let {
            snapJumpMeters = it; applied["snapJumpMeters"] = it
        }
        params["stereoMaxAvgSad"]?.toFloatOrNull()?.coerceIn(5f, 100f)?.let {
            stereoMaxAvgSad = it; applied["stereoMaxAvgSad"] = it
        }
        params["claspProximityNormThreshold"]?.toFloatOrNull()?.coerceIn(0.05f, 0.50f)?.let {
            claspProximityNormThreshold = it; applied["claspProximityNormThreshold"] = it
        }
        return applied
    }
}
