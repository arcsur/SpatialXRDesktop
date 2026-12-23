package com.spatial.xr.tracking

import kotlin.math.abs
import kotlin.math.hypot

/**
 * Pure-Kotlin egocentric L/R hand disambiguation with:
 * - MediaPipe selfie-to-egocentric handedness inversion ("Right" -> Left, "Left" -> Right)
 * - Horizontal FOV spatial assignment for normal separation
 * - Clasp-proximity temporal identity lock: when two hands are within [claspProximityNormThreshold]
 *   (e.g., two-hand clasp close), lock identities via minimum 2D displacement cost instead of X sorting
 *   so overlapping fists never swap Left/Right IDs.
 */
class HandAssignment(
    private val config: TrackingConfig = TrackingConfig()
) {
    data class HandCandidate(
        val handIndex: Int,
        val centerX: Float,
        val centerY: Float,
        val egocentricIsLeft: Boolean,
        val confidence: Float
    )

    data class AssignmentResult(
        val left: HandCandidate?,
        val right: HandCandidate?
    )

    private var prevLeftX: Float = 0.30f
    private var prevLeftY: Float = 0.50f
    private var prevRightX: Float = 0.70f
    private var prevRightY: Float = 0.50f
    private var wasLeftTracked: Boolean = false
    private var wasRightTracked: Boolean = false

    companion object {
        // Left-temple Carina camera sits left of nose bridge, so user's straight-ahead
        // centerline projects slightly right of image center (~0.58).
        const val CAMERA_CENTER_X = 0.58f
        const val LEFT_ZONE_MAX_X = 0.48f
        const val RIGHT_ZONE_MIN_X = 0.68f

        /**
         * On outward-facing unmirrored AR cameras viewing dorsal hands (back of hand facing user,
         * thumb on +X for Left hand and -X for Right hand), MediaPipe HandLandmarker v0.10.26
         * outputs "Left" for the user's dorsal Left hand and "Right" for the dorsal Right hand.
         * Verified empirically on 2,663 single-hand VITURE Luma Ultra trace frames.
         */
        fun mediaPipeLabelToEgocentricIsLeft(categoryName: String?): Boolean {
            return categoryName.equals("Left", ignoreCase = true)
        }
    }

    fun reset() {
        wasLeftTracked = false
        wasRightTracked = false
    }

    fun assign(candidates: List<HandCandidate>): AssignmentResult {
        if (candidates.isEmpty()) {
            wasLeftTracked = false
            wasRightTracked = false
            return AssignmentResult(null, null)
        }

        var leftCand: HandCandidate? = null
        var rightCand: HandCandidate? = null

        if (candidates.size == 1) {
            val cand = candidates[0]
            // Trust high-confidence MediaPipe dorsal handedness first (allows left hand to cross right
            // without swapping), then temporal continuity, falling back to camera-offset zones only on low confidence.
            val assignIsLeft = when {
                cand.confidence >= 0.75f -> cand.egocentricIsLeft
                wasLeftTracked && !wasRightTracked && hypot(cand.centerX - prevLeftX, cand.centerY - prevLeftY) < 0.22f -> true
                wasRightTracked && !wasLeftTracked && hypot(cand.centerX - prevRightX, cand.centerY - prevRightY) < 0.22f -> false
                cand.centerX < LEFT_ZONE_MAX_X -> true
                cand.centerX > RIGHT_ZONE_MIN_X -> false
                else -> cand.egocentricIsLeft
            }
            if (assignIsLeft) leftCand = cand else rightCand = cand
        } else {
            val sorted = candidates.sortedBy { it.centerX }
            val c0 = sorted[0]
            val c1 = sorted[1]
            val pairDist = hypot(c0.centerX - c1.centerX, c0.centerY - c1.centerY)

            if (wasLeftTracked && wasRightTracked) {
                val costNormal = hypot(c0.centerX - prevLeftX, c0.centerY - prevLeftY) +
                    hypot(c1.centerX - prevRightX, c1.centerY - prevRightY)
                val costSwapped = hypot(c1.centerX - prevLeftX, c1.centerY - prevLeftY) +
                    hypot(c0.centerX - prevRightX, c0.centerY - prevRightY)

                if (pairDist <= config.claspProximityNormThreshold) {
                    // Clasp proximity lock: strictly minimize temporal displacement (never swap due to X overlap)
                    if (costSwapped < costNormal) {
                        leftCand = c1
                        rightCand = c0
                    } else {
                        leftCand = c0
                        rightCand = c1
                    }
                } else if (costSwapped < costNormal * 0.55f) {
                    leftCand = c1
                    rightCand = c0
                } else {
                    leftCand = c0
                    rightCand = c1
                }
            } else {
                leftCand = c0
                rightCand = c1
            }
        }

        if (leftCand != null) {
            prevLeftX = leftCand.centerX
            prevLeftY = leftCand.centerY
            wasLeftTracked = true
        } else {
            wasLeftTracked = false
        }

        if (rightCand != null) {
            prevRightX = rightCand.centerX
            prevRightY = rightCand.centerY
            wasRightTracked = true
        } else {
            wasRightTracked = false
        }

        return AssignmentResult(leftCand, rightCand)
    }
}
