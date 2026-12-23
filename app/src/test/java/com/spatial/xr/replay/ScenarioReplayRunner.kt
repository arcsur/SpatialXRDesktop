package com.spatial.xr.replay

import com.spatial.xr.spatial.SpatialCamera
import com.spatial.xr.tracking.HandSnapshot
import com.spatial.xr.tracking.TrackedHandsFrame
import com.spatial.xr.util.FakeClock
import com.spatial.xr.window.AppLauncherRepository
import com.spatial.xr.window.SpatialInteractionEngine
import com.spatial.xr.window.SpatialWindowManager
import com.spatial.xr.window.SpatialWindowManager.Vector3
import java.util.Random

/**
 * Deterministic 60 Hz headless replay harness for verifying full multi-second
 * gesture & windowing sequences without hardware.
 */
class ScenarioReplayRunner(
    val windowManager: SpatialWindowManager = SpatialWindowManager(),
    val launcherRepository: AppLauncherRepository = AppLauncherRepository(),
    val camera: SpatialCamera = SpatialCamera(),
    val clock: FakeClock = FakeClock(1000L)
) {
    val engine = SpatialInteractionEngine(windowManager, launcherRepository, clock)

    data class StepResult(
        val timestampMs: Long,
        val interaction: SpatialInteractionEngine.InteractionSnapshot
    )

    fun runFrames(frames: List<TrackedHandsFrame>): List<StepResult> {
        val results = ArrayList<StepResult>(frames.size)
        for (f in frames) {
            clock.setMs(f.timestampMs)
            val snap = engine.step(f, camera)
            results.add(StepResult(f.timestampMs, snap))
        }
        return results
    }
}

/**
 * Fluent builder for synthetic 60 Hz hand gesture timelines with optional
 * Gaussian sensor jitter and MediaPipe frame dropout injection.
 */
class SyntheticTraceBuilder(
    private var currentMs: Long = 1000L,
    private val frameStepMs: Long = 16L,
    seed: Long = 42L
) {
    private val rng = Random(seed)
    private val frames = mutableListOf<TrackedHandsFrame>()

    /**
     * Helper: compute view-space hand point at [handDepthZ] whose head-to-hand ray
     * intersects a flat window at [windowPos] at local offset (localX, localY).
     */
    fun aimAtWindowPoint(
        windowPos: Vector3,
        localX: Float,
        localY: Float,
        handDepthZ: Float = -0.50f
    ): Vector3 {
        val targetX = windowPos.x + localX
        val targetY = windowPos.y + localY
        val targetZ = windowPos.z
        val scale = handDepthZ / targetZ
        return Vector3(targetX * scale, targetY * scale, handDepthZ)
    }

    fun addHold(
        durationMs: Long,
        left: HandSnapshot = HandSnapshot(),
        right: HandSnapshot = HandSnapshot(),
        jitterMeters: Float = 0f,
        dropProbability: Float = 0f
    ): SyntheticTraceBuilder {
        val steps = (durationMs / frameStepMs).toInt().coerceAtLeast(1)
        for (i in 0 until steps) {
            val l = maybeJitterAndDrop(left, jitterMeters, dropProbability)
            val r = maybeJitterAndDrop(right, jitterMeters, dropProbability)
            frames.add(TrackedHandsFrame(currentMs, l, r))
            currentMs += frameStepMs
        }
        return this
    }

    fun addLinearMove(
        durationMs: Long,
        leftStart: HandSnapshot = HandSnapshot(),
        leftEnd: HandSnapshot = leftStart,
        rightStart: HandSnapshot = HandSnapshot(),
        rightEnd: HandSnapshot = rightStart,
        jitterMeters: Float = 0f
    ): SyntheticTraceBuilder {
        val steps = (durationMs / frameStepMs).toInt().coerceAtLeast(1)
        for (i in 0 until steps) {
            val t = if (steps == 1) 1f else i.toFloat() / (steps - 1).toFloat()
            val l = maybeJitterAndDrop(lerpHand(leftStart, leftEnd, t), jitterMeters, 0f)
            val r = maybeJitterAndDrop(lerpHand(rightStart, rightEnd, t), jitterMeters, 0f)
            frames.add(TrackedHandsFrame(currentMs, l, r))
            currentMs += frameStepMs
        }
        return this
    }

    fun build(): List<TrackedHandsFrame> = frames.toList()

    private fun lerpVec(a: Vector3, b: Vector3, t: Float) = Vector3(
        a.x + (b.x - a.x) * t,
        a.y + (b.y - a.y) * t,
        a.z + (b.z - a.z) * t
    )

    private fun lerpHand(a: HandSnapshot, b: HandSnapshot, t: Float): HandSnapshot {
        if (!a.isTracked && !b.isTracked) return HandSnapshot()
        return b.copy(
            thumbTip = lerpVec(a.thumbTip, b.thumbTip, t),
            indexTip = lerpVec(a.indexTip, b.indexTip, t),
            palmCenter = lerpVec(a.palmCenter, b.palmCenter, t),
            rayOrigin = lerpVec(a.rayOrigin, b.rayOrigin, t)
        )
    }

    private fun maybeJitterAndDrop(h: HandSnapshot, jitter: Float, dropProb: Float): HandSnapshot {
        if (!h.isTracked) return h
        if (dropProb > 0f && rng.nextFloat() < dropProb) {
            return HandSnapshot(isTracked = false)
        }
        if (jitter <= 0f) return h
        fun jv(v: Vector3) = Vector3(
            v.x + (rng.nextGaussian() * jitter).toFloat(),
            v.y + (rng.nextGaussian() * jitter).toFloat(),
            v.z + (rng.nextGaussian() * jitter).toFloat()
        )
        return h.copy(
            thumbTip = jv(h.thumbTip),
            indexTip = jv(h.indexTip),
            palmCenter = jv(h.palmCenter)
        )
    }
}
