package com.spatial.xr

import com.spatial.xr.bridge.NativeBridge
import com.spatial.xr.display.SpatialStereoRenderer
import com.spatial.xr.hardware.VitureCameraStreamer
import com.spatial.xr.tracking.DepthFusion
import com.spatial.xr.tracking.HandAssignment
import com.spatial.xr.tracking.HandTraceFormat
import com.spatial.xr.tracking.OneEuroFilter1D
import com.spatial.xr.tracking.OneEuroFilter3D
import com.spatial.xr.tracking.TraceRecorder
import com.spatial.xr.tracking.TrackedHandsFrame
import com.spatial.xr.tracking.TrackingConfig
import com.spatial.xr.window.SpatialWindowManager
import com.spatial.xr.window.WindowInputInjector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

class Phase3GestureTest {

    @Test
    fun testVitureCameraHardwareConstants() {
        assertEquals(3141, VitureCameraStreamer.SONIX_VENDOR_ID)
        assertEquals(25451, VitureCameraStreamer.SONIX_PRODUCT_ID)
        assertEquals(13770, VitureCameraStreamer.VITURE_VENDOR_ID)
        // Luma Ultra tracking PID 0x1104 must match; VITURE Microphone PID 0x1102 must NOT match
        assertTrue(0x1104 in VitureCameraStreamer.VITURE_PIDS)
        assertFalse(0x1102 in VitureCameraStreamer.VITURE_PIDS)
    }

    @Test
    fun testNativeBridgeGracefulFallbackWhenNotLoaded() {
        assertFalse(NativeBridge.isNativeLoaded())
    }

    @Test
    fun testHandAssignmentEgocentricInversionAndFlippedLabels() {
        // Dorsal egocentric hands on forward-facing Carina camera: "Left" -> Left, "Right" -> Right
        assertTrue(HandAssignment.mediaPipeLabelToEgocentricIsLeft("Left"))
        assertFalse(HandAssignment.mediaPipeLabelToEgocentricIsLeft("Right"))

        val assignment = HandAssignment()

        // Both hands mislabeled as "Right" by MediaPipe: spatial X ordering resolves L vs R
        val res1 = assignment.assign(
            listOf(
                HandAssignment.HandCandidate(0, centerX = 0.28f, centerY = 0.50f, egocentricIsLeft = false, confidence = 0.9f),
                HandAssignment.HandCandidate(1, centerX = 0.72f, centerY = 0.50f, egocentricIsLeft = false, confidence = 0.9f)
            )
        )
        assertEquals(0, res1.left?.handIndex)
        assertEquals(1, res1.right?.handIndex)

        // Reset and test single center-FOV hand (at Left-temple camera centerline ~0.58)
        assignment.reset()
        val centerLeft = assignment.assign(
            listOf(
                HandAssignment.HandCandidate(0, centerX = 0.58f, centerY = 0.50f, egocentricIsLeft = true, confidence = 0.9f)
            )
        )
        assertEquals(0, centerLeft.left?.handIndex)
        assertNull(centerLeft.right)

        assignment.reset()
        val centerRight = assignment.assign(
            listOf(
                HandAssignment.HandCandidate(0, centerX = 0.58f, centerY = 0.50f, egocentricIsLeft = false, confidence = 0.9f)
            )
        )
        assertNull(centerRight.left)
        assertEquals(0, centerRight.right?.handIndex)

        // High-confidence Left hand crossing into the right half of FOV stays Left (no swap!)
        assignment.reset()
        val crossedLeft = assignment.assign(
            listOf(HandAssignment.HandCandidate(0, centerX = 0.78f, centerY = 0.50f, egocentricIsLeft = true, confidence = 0.92f))
        )
        assertEquals("High-confidence Left hand crossing right must remain Left", 0, crossedLeft.left?.handIndex)
        assertNull(crossedLeft.right)

        // Low-confidence single hand on left half (<0.48) falls back to camera-compensated spatial zone
        assignment.reset()
        assignment.assign(listOf(HandAssignment.HandCandidate(0, 0.75f, 0.50f, false, 0.95f)))
        val switchedToLeft = assignment.assign(listOf(HandAssignment.HandCandidate(1, 0.40f, 0.50f, false, 0.50f)))
        assertEquals("Low-confidence single hand on left half of FOV must be Left", 1, switchedToLeft.left?.handIndex)
        assertNull(switchedToLeft.right)
    }

    @Test
    fun testDepthFusionRejectsStereoOutliersAndPreventsZJerks() {
        val fusion = DepthFusion()
        var t = 1.0
        val (z0, _) = fusion.update(stereoDepth = 0f, monoDepth = -0.60f, timestampSec = t)
        assertEquals(-0.60f, z0, 0.02f)

        // Inject wild stereo glitches (-0.22m, -1.15m, 0f) like real unrectified Carina frames in live_T1
        val glitches = floatArrayOf(-0.22f, -1.15f, -0.25f, 0f, -0.23f, -1.10f)
        var prevZ = z0
        for (g in glitches) {
            t += 0.04
            val (z, usedStereo) = fusion.update(stereoDepth = g, monoDepth = -0.61f, timestampSec = t)
            assertFalse("Outlier stereo $g vs mono -0.61 must be rejected", usedStereo)
            assertTrue("No large Z jerk allowed (delta=${abs(z - prevZ)})", abs(z - prevZ) < 0.05f)
            prevZ = z
        }

        // Plausible stereo within 22cm of mono (-0.54 vs -0.60) is smoothly accepted
        t += 0.04
        val (zPlausible, usedStereo) = fusion.update(stereoDepth = -0.54f, monoDepth = -0.60f, timestampSec = t)
        assertTrue("Plausible stereo depth should be fused", usedStereo)
        assertTrue(abs(zPlausible - prevZ) < 0.05f)
    }

    @Test
    fun testHandAssignmentClaspProximityIdentityLockPreventsSwap() {
        val assignment = HandAssignment(TrackingConfig(claspProximityNormThreshold = 0.18f))

        // Frame 1: Left fist holding window at (0.46, 0.52); Right fist closing in above at (0.50, 0.46)
        val f1 = assignment.assign(
            listOf(
                HandAssignment.HandCandidate(0, centerX = 0.46f, centerY = 0.52f, egocentricIsLeft = true, confidence = 0.95f),
                HandAssignment.HandCandidate(1, centerX = 0.50f, centerY = 0.46f, egocentricIsLeft = false, confidence = 0.95f)
            )
        )
        assertEquals(0, f1.left?.handIndex)
        assertEquals(1, f1.right?.handIndex)

        // Frame 2: Right fist clasps over Left fist (horizontal X crosses slightly: Right at 0.45, Left at 0.47)
        val f2 = assignment.assign(
            listOf(
                HandAssignment.HandCandidate(10, centerX = 0.45f, centerY = 0.45f, egocentricIsLeft = false, confidence = 0.9f),
                HandAssignment.HandCandidate(11, centerX = 0.47f, centerY = 0.52f, egocentricIsLeft = true, confidence = 0.9f)
            )
        )
        // Temporal proximity lock keeps hand 11 as Left and 10 as Right despite X crossover!
        assertEquals("Left hand must not swap with clasping Right fist", 11, f2.left?.handIndex)
        assertEquals("Right hand must remain Right during close clasp", 10, f2.right?.handIndex)
    }

    @Test
    fun testOneEuroFilterJitterSuppressionResponsivenessAndSnapGuard() {
        val cfg = TrackingConfig()
        val filter = OneEuroFilter1D(
            minCutoffHz = cfg.jointMinCutoffHz,
            beta = cfg.jointBeta,
            dCutoffHz = cfg.jointDCutoffHz,
            deadband = 0f,
            snapThreshold = cfg.snapJumpMeters
        )

        // 1. Stationary jitter suppression: +/- 6mm alternating noise at 60 Hz should be damped heavily
        var t = 0.0
        var maxDeviation = 0f
        for (i in 0 until 60) {
            val noisy = 0.50f + if (i % 2 == 0) 0.006f else -0.006f
            val out = filter.filter(noisy, t)
            if (i >= 10) {
                maxDeviation = maxOf(maxDeviation, abs(out - 0.50f))
            }
            t += 1.0 / 60.0
        }
        assertTrue("Stationary jitter should be damped below 2.5mm, was $maxDeviation", maxDeviation < 0.0025f)

        // 2. Fast intentional move (16cm over 10 frames at ~1m/s): beta adapts cutoff for low lag
        var latest = 0.50f
        for (i in 1..10) {
            val target = 0.50f + i * 0.016f
            latest = filter.filter(target, t)
            t += 1.0 / 60.0
        }
        assertTrue("Fast motion must stay responsive (got $latest vs 0.66)", latest > 0.62f)

        // 3. Discontinuity snap guard (> 20cm teleport snaps immediately, zero cross-drag)
        val snapped = filter.filter(0.95f, t)
        assertEquals(0.95f, snapped, 1e-5f)
    }

    @Test
    fun testOneEuroFilter3DIntoArray() {
        val f3 = OneEuroFilter3D(snapThreshold = 0.20f)
        val out = FloatArray(6)
        f3.filterInto(0.1f, 0.2f, -0.5f, 1.0, out, 3)
        assertEquals(0.1f, out[3], 1e-5f)
        assertEquals(0.2f, out[4], 1e-5f)
        assertEquals(-0.5f, out[5], 1e-5f)

        // Teleport > 20cm snaps immediately
        f3.filterInto(0.5f, -0.3f, -0.8f, 1.016, out, 3)
        assertEquals(0.5f, out[3], 1e-5f)
        assertEquals(-0.3f, out[4], 1e-5f)
        assertEquals(-0.8f, out[5], 1e-5f)
    }

    @Test
    fun testTrackingConfigLiveTuningOverrides() {
        val cfg = TrackingConfig()
        val applied = cfg.applyOverrides(
            mapOf(
                "jointMinCutoffHz" to "3.5",
                "jointBeta" to "0.25",
                "stereoMaxAvgSad" to "22.0",
                "invalidKey" to "999"
            )
        )
        assertEquals(3, applied.size)
        assertEquals(3.5f, cfg.jointMinCutoffHz, 1e-4f)
        assertEquals(0.25f, cfg.jointBeta, 1e-4f)
        assertEquals(22.0f, cfg.stereoMaxAvgSad, 1e-4f)
    }

    @Test
    fun testTrackedHandsFrameUnpacksAtomicNativeBuffer() {
        val buf = FloatArray(TrackedHandsFrame.SNAPSHOT_FLOAT_COUNT)
        // Left hand at offset 0: thumb(-0.1,0.1,-0.5), index(-0.09,0.1,-0.5), palm(-0.12,0.05,-0.52)
        buf[0] = -0.10f; buf[1] = 0.10f; buf[2] = -0.50f
        buf[3] = -0.09f; buf[4] = 0.10f; buf[5] = -0.50f
        buf[6] = -0.12f; buf[7] = 0.05f; buf[8] = -0.52f
        buf[15] = 0.94f

        // Right hand at offset 16: fist + thumb facing user
        buf[16] = 0.10f; buf[17] = 0.10f; buf[18] = -0.48f
        buf[19] = 0.15f; buf[20] = 0.12f; buf[21] = -0.48f
        buf[22] = 0.12f; buf[23] = 0.06f; buf[24] = -0.49f
        buf[31] = 0.91f

        val flags = (1 shl 0) or (1 shl 1) or // both tracked
            (1 shl 2) or                       // left pinch
            (1 shl 5) or                       // right fist
            (1 shl 8) or                       // left looking at palm
            (1 shl 11)                         // right thumb facing user

        val frame = TrackedHandsFrame.fromNativeBuffer(2000L, flags, buf)
        assertTrue(frame.left.isTracked)
        assertTrue(frame.left.isPinching)
        assertTrue(frame.left.isLookingAtPalm)
        assertFalse(frame.left.isFist)
        assertEquals(0.010f, frame.left.pinchDistanceMeters, 1e-4f)

        assertTrue(frame.right.isTracked)
        assertTrue(frame.right.isFist)
        assertTrue(frame.right.isThumbFacingUser)
        assertFalse(frame.right.isPinching)
        assertEquals(0.12f, frame.right.palmCenter.x, 1e-4f)
    }

    @Test
    fun testHandTraceFormatRoundTripAndRecorder() {
        val leftJoints = FloatArray(63) { i -> (i - 30) * 0.01f }
        val headPose = floatArrayOf(0.01f, 0.02f, 0.03f, 1.0f, 0f, 0f, 0f)
        val record = HandTraceFormat.HandTraceRecord(
            timestampMs = 12345L,
            frameSeq = 42,
            leftJoints63 = leftJoints,
            rightJoints63 = null,
            leftConfidence = 0.95f,
            leftStereoDepth = -0.52f,
            headPose7 = headPose
        )

        val line = HandTraceFormat.serialize(record)
        val parsed = HandTraceFormat.deserialize(line)

        assertEquals(12345L, parsed.timestampMs)
        assertEquals(42, parsed.frameSeq)
        assertNotNull(parsed.leftJoints63)
        assertNull(parsed.rightJoints63)
        assertEquals(63, parsed.leftJoints63!!.size)
        assertEquals(leftJoints[12], parsed.leftJoints63!![12], 1e-3f)
        assertEquals(-0.52f, parsed.leftStereoDepth, 1e-3f)
        assertNotNull(parsed.headPose7)
        assertEquals(1.0f, parsed.headPose7!![3], 1e-3f)

        val tmpFile = File.createTempFile("axr_trace_test", ".jsonl")
        try {
            val recorder = TraceRecorder()
            recorder.start(tmpFile)
            assertTrue(recorder.isRecording())
            recorder.record(record)
            val (savedPath, count) = recorder.stop()
            assertFalse(recorder.isRecording())
            assertEquals(tmpFile.absolutePath, savedPath)
            assertEquals(1, count)
            assertEquals(1, tmpFile.readLines().size)
        } finally {
            tmpFile.delete()
        }
    }

    @Test
    fun testWindowGrabOnlyArmsAtTopOfWindow() {
        val winW = 1.0f
        val winH = 0.6f

        assertTrue(
            "Aiming at top of window arms grab",
            WindowInputInjector.isTopGrabBarHitWithSlack(0.0f, 0.28f, winW, winH, 0.16f, 0.20f)
        )
        assertTrue(
            "Aiming within slack above window top arms grab",
            WindowInputInjector.isTopGrabBarHitWithSlack(0.1f, 0.38f, winW, winH, 0.16f, 0.20f)
        )
        assertFalse(
            "Aiming at center of window body must NOT arm grab",
            WindowInputInjector.isTopGrabBarHitWithSlack(0.0f, 0.0f, winW, winH, 0.16f, 0.20f)
        )
        assertFalse(
            "Aiming at bottom of window must NOT arm grab",
            WindowInputInjector.isTopGrabBarHitWithSlack(0.0f, -0.25f, winW, winH, 0.16f, 0.20f)
        )
    }

    private fun createMockSurfaceHolder(): android.view.SurfaceHolder {
        return java.lang.reflect.Proxy.newProxyInstance(
            android.view.SurfaceHolder::class.java.classLoader,
            arrayOf(android.view.SurfaceHolder::class.java)
        ) { _, _, _ -> null } as android.view.SurfaceHolder
    }

    @Test
    fun testTwoHandClaspCloseConfirmationAndExecution() {
        val wm = SpatialWindowManager()
        wm.createWindow(1, "com.example.app", 101).apply {
            position = SpatialWindowManager.Vector3(0f, 0.05f, -1.2f)
        }
        val clock = com.spatial.xr.util.FakeClock(1000L)
        val camera = com.spatial.xr.spatial.SpatialCamera()
        val engine = com.spatial.xr.window.SpatialInteractionEngine(wm, clock = clock)

        // Arm & grab Window 1 with Left hand over top edge
        val topLeftOpen = com.spatial.xr.tracking.HandSnapshot(
            isTracked = true, isOpen = true,
            palmCenter = SpatialWindowManager.Vector3(0f, 0.145f, -0.50f),
            indexTip = SpatialWindowManager.Vector3(0f, 0.145f, -0.50f)
        )
        engine.step(TrackedHandsFrame(clock.nowMs(), left = topLeftOpen), camera)
        clock.advanceMs(16L)

        val leftFist = topLeftOpen.copy(isOpen = false, isFist = true, isThumbFacingUser = true)
        val grabSnap = engine.step(TrackedHandsFrame(clock.nowMs(), left = leftFist), camera)
        assertEquals(1, grabSnap.leftGrabbedWindowId)

        // Secondary right fist clasps within 5cm (< 14cm)
        val rightFistClose = com.spatial.xr.tracking.HandSnapshot(
            isTracked = true, isFist = true,
            palmCenter = SpatialWindowManager.Vector3(0.03f, 0.155f, -0.48f),
            indexTip = SpatialWindowManager.Vector3(0.03f, 0.155f, -0.48f)
        )
        clock.advanceMs(16L)
        val startClose = engine.step(TrackedHandsFrame(clock.nowMs(), left = leftFist, right = rightFistClose), camera)
        assertTrue("Clasp close confirmation starts", startClose.isWindowCloseConfirming)
        assertEquals(1, startClose.windowCloseTargetWindowId)
        assertEquals(0f, startClose.windowCloseProgress, 1e-4f)
        assertNotNull(wm.getWindow(1))

        // 200ms elapsed: progress ~ 50%, window still open
        clock.advanceMs(200L)
        val midClose = engine.step(TrackedHandsFrame(clock.nowMs(), left = leftFist, right = rightFistClose), camera)
        assertEquals(0.5f, midClose.windowCloseProgress, 0.02f)
        assertNotNull(wm.getWindow(1))

        // Early release at 300ms: secondary hand opens -> aborted!
        clock.advanceMs(100L)
        val aborted = engine.step(TrackedHandsFrame(clock.nowMs(), left = leftFist, right = rightFistClose.copy(isFist = false, isOpen = true)), camera)
        assertFalse("Opening secondary hand aborts close", aborted.isWindowCloseConfirming)
        assertEquals(0f, aborted.windowCloseProgress, 1e-4f)
        assertNotNull("Window remains open after abort", wm.getWindow(1))

        // Re-clasp and complete full 400ms hold -> Window closes!
        clock.advanceMs(100L)
        engine.step(TrackedHandsFrame(clock.nowMs(), left = leftFist, right = rightFistClose), camera)
        clock.advanceMs(400L)
        val done = engine.step(TrackedHandsFrame(clock.nowMs(), left = leftFist, right = rightFistClose), camera)
        assertFalse("Confirmation completes on 400ms threshold", done.isWindowCloseConfirming)
        assertNull("Window 1 is closed and removed from windowManager", wm.getWindow(1))
        assertNull("Grab session on hand is ended", done.leftGrabbedWindowId)
    }

    @Test
    fun testTwoHandClaspCloseInvertedThumbAndSeparationRejection() {
        val wm = SpatialWindowManager()
        wm.createWindow(2, "com.example.doc", 102).apply {
            position = SpatialWindowManager.Vector3(0f, 0.05f, -1.2f)
        }
        val clock = com.spatial.xr.util.FakeClock(1000L)
        val camera = com.spatial.xr.spatial.SpatialCamera()
        val engine = com.spatial.xr.window.SpatialInteractionEngine(wm, clock = clock)

        // Grab with Right hand
        val topRightOpen = com.spatial.xr.tracking.HandSnapshot(
            isTracked = true, isOpen = true,
            palmCenter = SpatialWindowManager.Vector3(0f, 0.145f, -0.50f),
            indexTip = SpatialWindowManager.Vector3(0f, 0.145f, -0.50f)
        )
        engine.step(TrackedHandsFrame(clock.nowMs(), right = topRightOpen), camera)
        clock.advanceMs(16L)
        val rightFistBadThumb = topRightOpen.copy(isOpen = false, isFist = true, isThumbFacingUser = false)
        val leftFistClose = com.spatial.xr.tracking.HandSnapshot(
            isTracked = true, isFist = true,
            palmCenter = SpatialWindowManager.Vector3(0.02f, 0.155f, -0.49f),
            indexTip = SpatialWindowManager.Vector3(0.02f, 0.155f, -0.49f)
        )

        engine.requireThumbFacingForClaspClose = true
        engine.step(TrackedHandsFrame(clock.nowMs(), right = rightFistBadThumb), camera)
        clock.advanceMs(16L)
        val rejectedThumb = engine.step(TrackedHandsFrame(clock.nowMs(), left = leftFistClose, right = rightFistBadThumb), camera)
        assertFalse("Clasp close rejected when strict thumb orientation is enabled and thumb faces away", rejectedThumb.isWindowCloseConfirming)

        // Default occlusion-tolerant mode still rejects fists separated > 22cm
        engine.requireThumbFacingForClaspClose = false
        val rightFistGoodThumb = rightFistBadThumb.copy(isThumbFacingUser = true)
        val leftFistFar = leftFistClose.copy(palmCenter = SpatialWindowManager.Vector3(-0.30f, 0.155f, -0.50f))
        clock.advanceMs(16L)
        val rejectedFar = engine.step(TrackedHandsFrame(clock.nowMs(), left = leftFistFar, right = rightFistGoodThumb), camera)
        assertFalse("Clasp close rejected when fists separated > 22cm", rejectedFar.isWindowCloseConfirming)
    }
}
