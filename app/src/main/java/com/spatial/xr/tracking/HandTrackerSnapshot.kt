package com.spatial.xr.tracking

import com.spatial.xr.window.SpatialWindowManager.Vector3
import kotlin.math.sqrt

/**
 * Immutable atomic snapshot of both hands from native `nativeGetHandSnapshot`
 * (or from synthetic/recorded trace replay).
 */
data class HandSnapshot(
    val isTracked: Boolean = false,
    val isPinching: Boolean = false,
    val isFist: Boolean = false,
    val isOpen: Boolean = false,
    val isLookingAtPalm: Boolean = false,
    val isThumbFacingUser: Boolean = false,
    val thumbTip: Vector3 = Vector3(0f, 0f, -0.5f),
    val indexTip: Vector3 = Vector3(0f, 0f, -0.5f),
    val palmCenter: Vector3 = Vector3(0f, 0f, -0.5f),
    val rayOrigin: Vector3 = Vector3(0f, 0f, -0.5f),
    val rayDirection: Vector3 = Vector3(0f, 0f, -1f),
    val confidence: Float = 0f
) {
    val pinchDistanceMeters: Float
        get() {
            val dx = indexTip.x - thumbTip.x
            val dy = indexTip.y - thumbTip.y
            val dz = indexTip.z - thumbTip.z
            return sqrt(dx * dx + dy * dy + dz * dz)
        }

    val pinchMidpoint: Vector3
        get() = Vector3(
            (thumbTip.x + indexTip.x) * 0.5f,
            (thumbTip.y + indexTip.y) * 0.5f,
            (thumbTip.z + indexTip.z) * 0.5f
        )
}

data class TrackedHandsFrame(
    val timestampMs: Long = 0L,
    val left: HandSnapshot = HandSnapshot(),
    val right: HandSnapshot = HandSnapshot()
) {
    val anyTracked: Boolean get() = left.isTracked || right.isTracked

    companion object {
        const val SNAPSHOT_FLOAT_COUNT = 32

        fun fromNativeBuffer(timestampMs: Long, flags: Int, buf: FloatArray): TrackedHandsFrame {
            if (buf.size < SNAPSHOT_FLOAT_COUNT) return TrackedHandsFrame(timestampMs)

            fun unpack(isLeft: Boolean, offset: Int): HandSnapshot {
                val trackedBit = if (isLeft) (1 shl 0) else (1 shl 1)
                if ((flags and trackedBit) == 0) return HandSnapshot(isTracked = false)

                val pinchBit = if (isLeft) (1 shl 2) else (1 shl 3)
                val fistBit = if (isLeft) (1 shl 4) else (1 shl 5)
                val openBit = if (isLeft) (1 shl 6) else (1 shl 7)
                val palmBit = if (isLeft) (1 shl 8) else (1 shl 9)
                val thumbBit = if (isLeft) (1 shl 10) else (1 shl 11)

                return HandSnapshot(
                    isTracked = true,
                    isPinching = (flags and pinchBit) != 0,
                    isFist = (flags and fistBit) != 0,
                    isOpen = (flags and openBit) != 0,
                    isLookingAtPalm = (flags and palmBit) != 0,
                    isThumbFacingUser = (flags and thumbBit) != 0,
                    thumbTip = Vector3(buf[offset + 0], buf[offset + 1], buf[offset + 2]),
                    indexTip = Vector3(buf[offset + 3], buf[offset + 4], buf[offset + 5]),
                    palmCenter = Vector3(buf[offset + 6], buf[offset + 7], buf[offset + 8]),
                    rayOrigin = Vector3(buf[offset + 9], buf[offset + 10], buf[offset + 11]),
                    rayDirection = Vector3(buf[offset + 12], buf[offset + 13], buf[offset + 14]),
                    confidence = buf[offset + 15]
                )
            }

            return TrackedHandsFrame(
                timestampMs = timestampMs,
                left = unpack(true, 0),
                right = unpack(false, 16)
            )
        }
    }
}
