package com.spatial.xr

import com.spatial.xr.replay.ScenarioReplayRunner
import com.spatial.xr.replay.SyntheticTraceBuilder
import com.spatial.xr.tracking.HandSnapshot
import com.spatial.xr.window.AppLauncherRepository
import com.spatial.xr.window.SpatialInteractionEngine
import com.spatial.xr.window.SpatialWindowManager
import com.spatial.xr.window.SpatialWindowManager.Quaternion
import com.spatial.xr.window.SpatialWindowManager.TwoHandGestureType
import com.spatial.xr.window.SpatialWindowManager.Vector3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Tier 2 deterministic multi-frame replay test suite exercising the complete
 * SpatialCamera -> SpatialInteractionEngine -> SpatialWindowManager pipeline.
 */
class InteractionScenarioReplayTest {

    private fun handAt(
        pos: Vector3,
        open: Boolean = false,
        fist: Boolean = false,
        pinch: Boolean = false,
        palm: Boolean = false,
        thumbUser: Boolean = false
    ): HandSnapshot = HandSnapshot(
        isTracked = true,
        isOpen = open,
        isFist = fist,
        isPinching = pinch,
        isLookingAtPalm = palm,
        isThumbFacingUser = thumbUser,
        thumbTip = pos,
        indexTip = pos,
        palmCenter = pos,
        rayOrigin = pos,
        confidence = 0.96f
    )

    @Test
    fun scenarioTopEdgeFistGrabMovesWindowIn3DWithLockedOrientation() {
        val runner = ScenarioReplayRunner()
        val win = runner.windowManager.createWindow(1, "com.spatial.main", 101, widthMeters = 1.0f, heightMeters = 0.6f).apply {
            position = Vector3(0f, 0.05f, -1.2f)
        }
        val initialQ = win.orientation

        val trace = SyntheticTraceBuilder()
        val topAimStart = trace.aimAtWindowPoint(win.position, localX = 0f, localY = 0.28f, handDepthZ = -0.50f)
        val movedHand = Vector3(topAimStart.x + 0.20f, topAimStart.y + 0.12f, -0.70f)

        trace
            .addHold(160L, right = handAt(topAimStart, open = true), jitterMeters = 0.002f)
            .addLinearMove(400L, rightStart = handAt(topAimStart, fist = true), rightEnd = handAt(movedHand, fist = true), jitterMeters = 0.002f)
            .addHold(120L, right = handAt(movedHand, fist = true), jitterMeters = 0.002f)
            .addHold(100L, right = handAt(movedHand, open = true))

        val results = runner.runFrames(trace.build())
        assertTrue("Fist grab should become active", results.any { it.interaction.rightGrabbedWindowId == 1 })
        assertNull("Grab releases on open hand", results.last().interaction.rightGrabbedWindowId)

        assertTrue("Window moved +X (was ${win.position.x})", win.position.x > 0.20f)
        assertTrue("Window moved +Y (was ${win.position.y})", win.position.y > 0.10f)
        assertTrue("Window moved deeper -Z (was ${win.position.z})", win.position.z < -1.36f)
        assertEquals(initialQ.w, win.orientation.w, 1e-4f)
        assertEquals(initialQ.x, win.orientation.x, 1e-4f)
        assertEquals(initialQ.y, win.orientation.y, 1e-4f)
        assertEquals(initialQ.z, win.orientation.z, 1e-4f)
    }

    @Test
    fun scenarioClosedFistSweepAndCenterBodyFistNeverTriggerGrab() {
        val runner = ScenarioReplayRunner()
        val win = runner.windowManager.createWindow(1, "com.spatial.main", 101, widthMeters = 1.0f, heightMeters = 0.6f).apply {
            position = Vector3(0f, 0.05f, -1.2f)
        }
        val origPos = win.position

        val trace = SyntheticTraceBuilder()
        val centerAim = trace.aimAtWindowPoint(win.position, localX = 0f, localY = 0f, handDepthZ = -0.50f)
        val topAim = trace.aimAtWindowPoint(win.position, localX = 0f, localY = 0.28f, handDepthZ = -0.50f)

        // 1. Open over center, close fist -> MUST NOT grab
        // 2. Sweep already-closed fist up over top edge -> MUST NOT grab
        trace
            .addHold(120L, right = handAt(centerAim, open = true))
            .addHold(120L, right = handAt(centerAim, fist = true))
            .addLinearMove(240L, rightStart = handAt(centerAim, fist = true), rightEnd = handAt(topAim, fist = true))

        val results = runner.runFrames(trace.build())
        assertTrue("No grab should trigger", results.none { it.interaction.rightGrabbedWindowId != null })
        assertEquals(origPos.x, win.position.x, 1e-4f)
        assertEquals(origPos.y, win.position.y, 1e-4f)
        assertEquals(origPos.z, win.position.z, 1e-4f)
    }

    @Test
    fun scenarioTwoHandCornerPinchClassifiesFromArmDepthAndResizesWithoutDrift() {
        val runner = ScenarioReplayRunner()
        val win = runner.windowManager.createWindow(1, "com.spatial.resize", 101, widthMeters = 1.0f, heightMeters = 0.6f).apply {
            position = Vector3(0f, 0f, -1.2f)
        }
        val origPos = win.position
        val origQ = win.orientation

        val trace = SyntheticTraceBuilder()
        // Hands physically at Z = -0.50m (arm's length) visually aligned with TL (-0.5, +0.3) and BR (+0.5, -0.3) corners!
        val leftCornerStart = trace.aimAtWindowPoint(win.position, localX = -0.48f, localY = 0.28f, handDepthZ = -0.50f)
        val rightCornerStart = trace.aimAtWindowPoint(win.position, localX = 0.48f, localY = -0.28f, handDepthZ = -0.50f)
        val leftCornerOut = Vector3(leftCornerStart.x * 1.4f, leftCornerStart.y * 1.4f, -0.50f)
        val rightCornerOut = Vector3(rightCornerStart.x * 1.4f, rightCornerStart.y * 1.4f, -0.50f)

        trace
            .addHold(112L, left = handAt(leftCornerStart, pinch = true), right = handAt(rightCornerStart, pinch = true))
            .addLinearMove(
                320L,
                leftStart = handAt(leftCornerStart, pinch = true),
                leftEnd = handAt(leftCornerOut, pinch = true),
                rightStart = handAt(rightCornerStart, pinch = true),
                rightEnd = handAt(rightCornerOut, pinch = true)
            )
            .addHold(120L, left = handAt(leftCornerOut, pinch = true), right = handAt(rightCornerOut, pinch = true))
            .addHold(160L, left = handAt(leftCornerOut, open = true), right = handAt(rightCornerOut, open = true))

        val results = runner.runFrames(trace.build())
        assertTrue(
            "Ray-projected arm-depth corners must classify as CORNER_RESIZE",
            results.any { it.interaction.twoHandGestureType == TwoHandGestureType.CORNER_RESIZE }
        )
        assertTrue("Window width scaled up (got ${win.widthMeters})", win.widthMeters > 1.3f)
        assertTrue("Window height scaled up (got ${win.heightMeters})", win.heightMeters > 0.78f)
        // Strict position and orientation lock
        assertEquals(origPos.x, win.position.x, 1e-4f)
        assertEquals(origPos.y, win.position.y, 1e-4f)
        assertEquals(origPos.z, win.position.z, 1e-4f)
        assertEquals(origQ.w, win.orientation.w, 1e-4f)
    }

    @Test
    fun scenarioTwoHandSideEdgeYawRotatesSmoothlyWithoutTeleportingToArmDepth() {
        val runner = ScenarioReplayRunner()
        val win = runner.windowManager.createWindow(1, "com.spatial.rotate", 101, widthMeters = 1.0f, heightMeters = 0.6f).apply {
            position = Vector3(0f, 0f, -1.2f)
        }

        val trace = SyntheticTraceBuilder()
        // Hands at arm's length Z = -0.50m aligned visually with Left (-0.5, 0) and Right (+0.5, 0) mid-edges
        val leftEdge = trace.aimAtWindowPoint(win.position, localX = -0.50f, localY = 0f, handDepthZ = -0.50f)
        val rightEdge = trace.aimAtWindowPoint(win.position, localX = 0.50f, localY = 0f, handDepthZ = -0.50f)
        // Push right hand 16cm deeper (-0.66m)
        val rightEdgePushed = Vector3(rightEdge.x, rightEdge.y, -0.66f)

        trace
            .addHold(112L, left = handAt(leftEdge, pinch = true), right = handAt(rightEdge, pinch = true))
            .addLinearMove(
                320L,
                leftStart = handAt(leftEdge, pinch = true),
                leftEnd = handAt(leftEdge, pinch = true),
                rightStart = handAt(rightEdge, pinch = true),
                rightEnd = handAt(rightEdgePushed, pinch = true)
            )
            .addHold(120L, left = handAt(leftEdge, pinch = true), right = handAt(rightEdgePushed, pinch = true))

        val results = runner.runFrames(trace.build())
        assertTrue(
            "Left/Right mid-edges must classify as HORIZONTAL_ROTATION",
            results.any { it.interaction.twoHandGestureType == TwoHandGestureType.HORIZONTAL_ROTATION }
        )
        // Pure rotation: window position remains strictly locked at -1.20m (zero depth drift!)
        assertEquals(-1.20f, win.position.z, 1e-4f)

        val rotatedRight = runner.windowManager.rotateVector(Vector3(1f, 0f, 0f), win.orientation)
        assertTrue("Right side must angle deeper into -Z (got ${rotatedRight.z})", rotatedRight.z < -0.15f)
    }

    @Test
    fun scenarioTwoHandClaspCloseFreezesWindowDriftAndClosesAt400ms() {
        val runner = ScenarioReplayRunner()
        val win = runner.windowManager.createWindow(1, "com.spatial.close", 101, widthMeters = 1.0f, heightMeters = 0.6f).apply {
            position = Vector3(0f, 0.05f, -1.2f)
        }

        val trace = SyntheticTraceBuilder()
        val topAim = trace.aimAtWindowPoint(win.position, localX = 0f, localY = 0.28f, handDepthZ = -0.50f)
        val topAimSlightJitter = Vector3(topAim.x + 0.04f, topAim.y, topAim.z)
        val claspSecondPos = Vector3(topAim.x + 0.03f, topAim.y + 0.01f, topAim.z + 0.01f)

        trace
            .addHold(80L, left = handAt(topAim, open = true))
            .addHold(80L, left = handAt(topAim, fist = true, thumbUser = true))
            // Clasp hold for 450ms while primary hand jitters slightly -> window must freeze during hold then close!
            .addLinearMove(
                480L,
                leftStart = handAt(topAim, fist = true, thumbUser = true),
                leftEnd = handAt(topAimSlightJitter, fist = true, thumbUser = true),
                rightStart = handAt(claspSecondPos, fist = true),
                rightEnd = handAt(claspSecondPos, fist = true)
            )

        val results = runner.runFrames(trace.build())
        assertTrue("Confirmation state should be entered", results.any { it.interaction.isWindowCloseConfirming })
        assertNull("Window 1 must be closed after 400ms clasp hold", runner.windowManager.getWindow(1))
    }

    @Test
    fun scenarioSingleHandCornerPinchNeverResizesWindowAndEmitsCleanInteriorPointer() {
        val runner = ScenarioReplayRunner()
        val win = runner.windowManager.createWindow(1, "com.spatial.app", 101, widthMeters = 1.0f, heightMeters = 0.6f).apply {
            position = Vector3(0f, 0f, -1.2f)
        }

        val trace = SyntheticTraceBuilder()
        // Pinch near bottom-right corner and drag outward with a SINGLE hand -> MUST NOT resize!
        val brStart = trace.aimAtWindowPoint(win.position, localX = 0.45f, localY = -0.25f, handDepthZ = -0.50f)
        val brDrag = Vector3(brStart.x + 0.15f, brStart.y - 0.10f, -0.50f)

        trace
            .addHold(64L, right = handAt(brStart, open = true))
            .addLinearMove(240L, rightStart = handAt(brStart, pinch = true), rightEnd = handAt(brDrag, pinch = true))
            .addHold(64L, right = handAt(brDrag, open = true))

        val results = runner.runFrames(trace.build())
        assertEquals("Single-hand pinch must never change width", 1.0f, win.widthMeters, 1e-4f)
        assertEquals("Single-hand pinch must never change height", 0.6f, win.heightMeters, 1e-4f)
        assertTrue(
            "Single-hand pinch emits clean interior DOWN event",
            results.any { it.interaction.interiorEvent?.action == SpatialInteractionEngine.PointerAction.DOWN }
        )
    }

    @Test
    fun scenarioOrientedRotatedWindowRaycastsAccurately() {
        val runner = ScenarioReplayRunner()
        val win = runner.windowManager.createWindow(1, "com.spatial.rotated", 101, widthMeters = 1.0f, heightMeters = 0.6f).apply {
            position = Vector3(0f, 0f, -1.2f)
            // Rotate window 40 degrees yaw around Y axis
            orientation = Quaternion.fromAxisAngle(Vector3(0f, 1f, 0f), Math.toRadians(40.0).toFloat())
        }

        // Compute true world position of rotated top-center edge (local 0, +0.28, 0)
        val topLocal = Vector3(0f, 0.28f, 0f)
        val topWorld = win.position + runner.camera.rotateVector(topLocal, win.orientation)
        val ray = runner.camera.handPointToWorldRay(Vector3(topWorld.x * 0.4f, topWorld.y * 0.4f, topWorld.z * 0.4f))

        val hit = runner.camera.raycastTopGrabEdge(ray, runner.windowManager.getAllWindows())
        assertNotNull("Oriented top edge must be hit by 3D raycast", hit)
        assertEquals(1, hit?.window?.windowId)
        assertEquals(0f, hit!!.localX, 0.02f)
        assertEquals(0.28f, hit.localY, 0.02f)
    }

    @Test
    fun scenarioLookAtPalmDebounceAndCooldownPreventsFlicker() {
        val runner = ScenarioReplayRunner()
        runner.launcherRepository.setAppsForTesting(
            listOf(AppLauncherRepository.AppItem("com.example.browser", "Browser", ".Main"))
        )

        val trace = SyntheticTraceBuilder()
        val p = Vector3(-0.15f, -0.05f, -0.45f)

        // 1. Short 320ms glance (< 550ms) -> must NOT open dock
        // 2. Drop palm gaze
        // 3. Deliberate 620ms palm hold -> opens dock ONCE
        // 4. Continued palm gaze for 2000ms (past cooldown) -> edge latch keeps dock stably open!
        trace
            .addHold(320L, left = handAt(p, open = true, palm = true))
            .addHold(80L, left = handAt(p, open = true, palm = false))
            .addHold(620L, left = handAt(p, open = true, palm = true))
            .addHold(2000L, left = handAt(p, open = true, palm = true))

        val results = runner.runFrames(trace.build())
        assertFalse("Short palm glance (<550ms) must not open dock", results[20].interaction.isDockExpanded)
        assertTrue("Deliberate 550ms hold opens dock and edge-latch prevents flicker", results.last().interaction.isDockExpanded)
    }

    @Test
    fun scenarioTopEdgeArmingGraceAndReleaseDebouncePreventDropouts() {
        val runner = ScenarioReplayRunner()
        val win = runner.windowManager.createWindow(1, "com.spatial.grab", 101, widthMeters = 1.0f, heightMeters = 0.6f).apply {
            position = Vector3(0f, 0.05f, -1.2f)
        }
        val trace = SyntheticTraceBuilder()
        val topAim = trace.aimAtWindowPoint(win.position, localX = 0f, localY = 0.28f, handDepthZ = -0.50f)
        val moved = Vector3(topAim.x + 0.15f, topAim.y, topAim.z)

        // Open over top -> 120ms transitional half-closed pose (neither open nor fist) -> fist grabs!
        // During grab, a brief 48ms (3 frames < 140ms debounce) non-fist glitch must NOT drop the grab.
        trace
            .addHold(80L, left = handAt(topAim, open = true))
            .addHold(120L, left = handAt(topAim, open = false, fist = false))
            .addHold(80L, left = handAt(topAim, fist = true))
            .addHold(48L, left = handAt(topAim, open = false, fist = false))
            .addLinearMove(240L, leftStart = handAt(topAim, fist = true), leftEnd = handAt(moved, fist = true))

        val results = runner.runFrames(trace.build())
        assertTrue("Grab activates after transitional closing frames", results.any { it.interaction.leftGrabbedWindowId == 1 })
        assertEquals("Grab survives brief non-fist glitch", 1, results.last().interaction.leftGrabbedWindowId)
        assertTrue("Window translated smoothly", win.position.x > 0.10f)
    }

    @Test
    fun scenarioOpenAirTwoHandPinchNeverTriggersCornerResize() {
        val runner = ScenarioReplayRunner()
        val win = runner.windowManager.createWindow(1, "com.spatial.narrow", 101, widthMeters = 0.6f, heightMeters = 0.4f).apply {
            position = Vector3(0f, 0f, -1.2f)
        }
        val trace = SyntheticTraceBuilder()
        // Both hands pinching far off to the right in open air (localX ~ +1.4m, well outside 0.3m + 0.28m pad)
        val lFar = trace.aimAtWindowPoint(win.position, localX = 1.2f, localY = 0.2f, handDepthZ = -0.50f)
        val rFar = trace.aimAtWindowPoint(win.position, localX = 1.5f, localY = -0.2f, handDepthZ = -0.50f)

        trace.addHold(320L, left = handAt(lFar, pinch = true), right = handAt(rFar, pinch = true))

        val results = runner.runFrames(trace.build())
        assertTrue("Open-air two-hand pinch must not activate two-hand transform", results.none { it.interaction.twoHandActiveWindowId != null })
        assertEquals(0.6f, win.widthMeters, 1e-4f)
    }

    @Test
    fun scenarioClaspCloseSurvivesSideBySideDistanceAndBriefOcclusion() {
        val runner = ScenarioReplayRunner()
        val win = runner.windowManager.createWindow(1, "com.spatial.occlude", 101, widthMeters = 1.0f, heightMeters = 0.6f).apply {
            position = Vector3(0f, 0.05f, -1.2f)
        }
        val trace = SyntheticTraceBuilder()
        val topAim = trace.aimAtWindowPoint(win.position, localX = 0f, localY = 0.28f, handDepthZ = -0.50f)
        // Second fist positioned side-by-side 18cm away (within 22cm radius, no need to stack on top)
        val sideBySide = Vector3(topAim.x + 0.18f, topAim.y, topAim.z)

        trace
            .addHold(64L, left = handAt(topAim, open = true))
            .addHold(64L, left = handAt(topAim, fist = true))
            .addHold(200L, left = handAt(topAim, fist = true), right = handAt(sideBySide, fist = true))
            // Primary hand briefly occluded for 96ms (< 200ms grace) while secondary stays a fist
            .addHold(96L, left = HandSnapshot(isTracked = false), right = handAt(sideBySide, fist = true))
            .addHold(160L, left = handAt(topAim, fist = true), right = handAt(sideBySide, fist = true))

        val results = runner.runFrames(trace.build())
        assertTrue("Side-by-side clasp enters close confirmation", results.any { it.interaction.isWindowCloseConfirming })
        assertNull("Window closes cleanly despite brief 96ms occlusion", runner.windowManager.getWindow(1))
    }

    @Test
    fun scenario6DoFWorldLockedWindowStaysAnchoredAndInteractableWhenHeadTurns() {
        val runner = ScenarioReplayRunner()
        val win = runner.windowManager.createWindow(
            1, "com.spatial.world", 101,
            anchorMode = SpatialWindowManager.AnchorMode.WORLD_LOCKED,
            widthMeters = 1.0f, heightMeters = 0.6f
        ).apply {
            position = Vector3(0f, 0.05f, -1.2f)
        }
        val origPos = win.position

        // User turns head +25 deg yaw right and translates +0.18m right, +0.05m up in 6DoF world space
        val headYaw = Quaternion.fromAxisAngle(Vector3(0f, 1f, 0f), Math.toRadians(-25.0).toFloat())
        val pose7 = floatArrayOf(0.18f, 0.05f, 0.02f, headYaw.w, headYaw.x, headYaw.y, headYaw.z)
        assertTrue(runner.camera.applyCarinaPose(pose7))
        assertTrue("Window in front of turned head stays visible", runner.camera.isWorldPointInFront(win.position))

        // World-locked window position does NOT move with head
        assertEquals(origPos.x, win.position.x, 1e-5f)
        assertEquals(origPos.y, win.position.y, 1e-5f)
        assertEquals(origPos.z, win.position.z, 1e-5f)

        // Compute view-space hand point at arm's reach aimed directly at window's top edge from the turned head
        val topWorld = Vector3(win.position.x, win.position.y + 0.28f, win.position.z)
        val topInView = runner.camera.worldToView(topWorld)
        val scale = -0.50f / topInView.z
        val viewHandTop = Vector3(topInView.x * scale, topInView.y * scale - 0.025f, -0.50f)
        val viewHandMoved = Vector3(viewHandTop.x + 0.14f, viewHandTop.y, viewHandTop.z)

        val trace = SyntheticTraceBuilder()
            .addHold(80L, right = handAt(viewHandTop, open = true))
            .addLinearMove(320L, rightStart = handAt(viewHandTop, fist = true), rightEnd = handAt(viewHandMoved, fist = true))
            .addHold(100L, right = handAt(viewHandMoved, open = true))

        val results = runner.runFrames(trace.build())
        assertTrue("Top-edge fist grab must work seamlessly under 6DoF head rotation", results.any { it.interaction.rightGrabbedWindowId == 1 })
        assertTrue("Window moved in world space from turned-head drag", abs(win.position.x - origPos.x) > 0.08f)

        // Turning head 180 deg away culls the window cleanly (prevents behind-head mirror projection)
        val yaw180 = Quaternion.fromAxisAngle(Vector3(0f, 1f, 0f), Math.PI.toFloat())
        runner.camera.applyCarinaPose(floatArrayOf(0f, 0f, 0f, yaw180.w, yaw180.x, yaw180.y, yaw180.z))
        assertFalse("Window behind turned head must be culled", runner.camera.isWorldPointInFront(win.position))
    }

    @Test
    fun scenario6DoFFloatingFollowerConvergesAndDoesNotFightActiveGrab() {
        val runner = ScenarioReplayRunner()
        val win = runner.windowManager.createWindow(
            1, "com.spatial.float", 101,
            anchorMode = SpatialWindowManager.AnchorMode.FLOATING,
            widthMeters = 1.0f, heightMeters = 0.6f
        ).apply {
            position = Vector3(0f, 0.05f, -1.2f)
        }

        // Turn head 45 deg left and step floating follower for 1 second -> window converges toward head gaze
        val yaw45 = Quaternion.fromAxisAngle(Vector3(0f, 1f, 0f), Math.toRadians(45.0).toFloat())
        runner.camera.applyCarinaPose(floatArrayOf(0f, 0f, 0f, yaw45.w, yaw45.x, yaw45.y, yaw45.z))
        repeat(60) {
            runner.windowManager.updateFollowerWindows(runner.camera.headPosition, runner.camera.headOrientation, 0.016f, followAllWindows = true)
        }
        assertTrue("Floating window followed head turn into -X (was ${win.position.x})", win.position.x < -0.50f)

        // Now start a grab session and turn head another 45 deg -> follower must NOT override active grab!
        val grabbedPos = win.position
        assertTrue(runner.windowManager.startWindowGrabReposition(1, Vector3(0f, 0f, -0.5f)))
        val yaw90 = Quaternion.fromAxisAngle(Vector3(0f, 1f, 0f), Math.toRadians(90.0).toFloat())
        runner.windowManager.updateFollowerWindows(Vector3(0f, 0f, 0f), yaw90, 0.016f, followAllWindows = true)
        assertEquals("Follower must yield during active fist grab", grabbedPos.x, win.position.x, 1e-5f)
        assertEquals(grabbedPos.z, win.position.z, 1e-5f)
        runner.windowManager.endWindowGrabReposition(1)

        // Recenter pulls window right in front of current head gaze
        runner.windowManager.recenterWindowsInFrontOfHead(Vector3(0f, 0f, 0f), yaw90)
        assertEquals(-1.2f, win.position.x, 0.02f)
        assertEquals(0f, win.position.z, 0.02f)
    }

    @Test
    fun scenarioCarinaPoseValidationRejectsCorruptSamplesAndNormalizes() {
        val runner = ScenarioReplayRunner()
        // Unnormalized quaternion (2, 0, 0, 0) normalizes cleanly
        assertTrue(runner.camera.applyCarinaPose(floatArrayOf(0.1f, -0.2f, 0.3f, 2.0f, 0f, 0f, 0f)))
        assertEquals(1.0f, runner.camera.headOrientation.w, 1e-5f)
        assertEquals(0.1f, runner.camera.headPosition.x, 1e-5f)

        // NaN and zero quaternion are rejected without corrupting last valid head pose
        assertFalse(runner.camera.applyCarinaPose(floatArrayOf(Float.NaN, 0f, 0f, 1f, 0f, 0f, 0f)))
        assertFalse(runner.camera.applyCarinaPose(floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f)))
        assertEquals(0.1f, runner.camera.headPosition.x, 1e-5f)
    }

    @Test
    fun scenarioGhostDuplicateHandsWithin20cmNeverSpinWindow() {
        val runner = ScenarioReplayRunner()
        val win = runner.windowManager.createWindow(1, "com.spatial.noghost", 101, widthMeters = 1.0f, heightMeters = 0.6f).apply {
            position = Vector3(0f, 0.05f, -1.2f)
        }
        val origQ = win.orientation
        val p1 = Vector3(0.10f, 0.0f, -0.50f)
        val p2 = Vector3(0.12f, 0.0f, -0.53f) // 3.6cm apart (single-hand ghost duplicate!)

        val trace = SyntheticTraceBuilder()
            .addHold(300L, left = handAt(p1, pinch = true), right = handAt(p2, pinch = true))

        val results = runner.runFrames(trace.build())
        assertTrue("Hands < 20cm apart must NEVER trigger two-hand transform", results.none { it.interaction.twoHandActiveWindowId != null })
        assertEquals(origQ.y, win.orientation.y, 1e-5f)
        assertEquals(origQ.x, win.orientation.x, 1e-5f)
    }

    @Test
    fun scenarioCalmHalfSecondFistCloseOverTopEdgeTriggersGrab() {
        val runner = ScenarioReplayRunner()
        val win = runner.windowManager.createWindow(1, "com.spatial.calmgrab", 101, widthMeters = 1.0f, heightMeters = 0.6f).apply {
            position = Vector3(0f, 0.05f, -1.2f)
        }
        val trace = SyntheticTraceBuilder()
        val topAim = trace.aimAtWindowPoint(win.position, localX = 0f, localY = 0.28f, handDepthZ = -0.50f)
        val moved = Vector3(topAim.x + 0.16f, topAim.y, topAim.z)

        // Exact reproduction of live_round4 +478.56s->+479.09s: 530ms closing transition between open and fist!
        trace
            .addHold(160L, left = handAt(topAim, open = true))
            .addHold(530L, left = handAt(topAim, open = false, fist = false))
            .addLinearMove(320L, leftStart = handAt(topAim, fist = true), leftEnd = handAt(moved, fist = true))

        val results = runner.runFrames(trace.build())
        assertTrue("Calm 530ms close over top edge must trigger FIST_GRAB", results.any { it.interaction.leftGrabbedWindowId == 1 })
        assertTrue("Window moved right cleanly", win.position.x > 0.10f)
    }

    @Test
    fun scenarioTwoHandScrunchCrumplePaperClosesWindowWithoutOcclusion() {
        val runner = ScenarioReplayRunner()
        val win = runner.windowManager.createWindow(1, "com.spatial.scrunch", 101, widthMeters = 1.0f, heightMeters = 0.6f).apply {
            position = Vector3(0f, 0.05f, -1.2f)
        }
        val trace = SyntheticTraceBuilder()
        // Both hands start OPEN on opposite sides of Window #1 (40cm apart, zero occlusion)
        val leftWide = Vector3(-0.20f, 0.02f, -0.50f)
        val rightWide = Vector3(0.20f, 0.02f, -0.50f)
        // Clench into fists and squeeze inward to 20cm apart (50% squeeze > 36% threshold, hands still 20cm apart!)
        val leftIn = Vector3(-0.10f, 0.02f, -0.50f)
        val rightIn = Vector3(0.10f, 0.02f, -0.50f)

        trace
            .addHold(80L, left = handAt(leftWide, open = true), right = handAt(rightWide, open = true))
            .addLinearMove(
                280L,
                leftStart = handAt(leftWide, fist = true),
                leftEnd = handAt(leftIn, fist = true),
                rightStart = handAt(rightWide, fist = true),
                rightEnd = handAt(rightIn, fist = true)
            )

        val results = runner.runFrames(trace.build())
        assertTrue("Scrunch enters crumple confirmation", results.any { it.interaction.activeGesture == "SCRUNCH_CLOSE" })
        assertNull("Window #1 crumpled shut cleanly", runner.windowManager.getWindow(1))
    }

    @Test
    fun scenarioTwoHandScrunchAbortWhenPullingHandsApartOrOpening() {
        val runner = ScenarioReplayRunner()
        val win = runner.windowManager.createWindow(1, "com.spatial.scrunch_abort", 101, widthMeters = 1.0f, heightMeters = 0.6f).apply {
            position = Vector3(0f, 0.05f, -1.2f)
        }
        val trace = SyntheticTraceBuilder()
        val leftWide = Vector3(-0.20f, 0.02f, -0.50f)
        val rightWide = Vector3(0.20f, 0.02f, -0.50f)
        val leftMid = Vector3(-0.16f, 0.02f, -0.50f)
        val rightMid = Vector3(0.16f, 0.02f, -0.50f)

        // Start scrunch halfway (20% squeeze), then open both hands -> must abort cleanly!
        trace
            .addHold(80L, left = handAt(leftWide, open = true), right = handAt(rightWide, open = true))
            .addLinearMove(
                160L,
                leftStart = handAt(leftWide, fist = true),
                leftEnd = handAt(leftMid, fist = true),
                rightStart = handAt(rightWide, fist = true),
                rightEnd = handAt(rightMid, fist = true)
            )
            .addHold(80L, left = handAt(leftMid, open = true), right = handAt(rightMid, open = true))

        val results = runner.runFrames(trace.build())
        assertTrue("Entered crumple confirmation mid-squeeze", results.any { it.interaction.isWindowCloseConfirming })
        assertFalse("Aborted cleanly on open hands", results.last().interaction.isWindowCloseConfirming)
        assertNotNull("Window stays open after abort", runner.windowManager.getWindow(1))
    }

    @Test
    fun scenarioFistGrabAntiZCreepPreventsFingerCurlPushAway() {
        val runner = ScenarioReplayRunner()
        val win = runner.windowManager.createWindow(1, "com.spatial.no_creep", 101, widthMeters = 1.0f, heightMeters = 0.6f).apply {
            position = Vector3(0f, 0.05f, -1.2f)
        }
        val trace = SyntheticTraceBuilder()
        val topAim = trace.aimAtWindowPoint(win.position, localX = 0f, localY = 0.28f, handDepthZ = -0.50f)
        // Simulate monocular fist-closing foreshortening: Z drifts -0.14m deeper during first 96ms settle window,
        // while hand stays on the exact same visual ray -> window Z must stay anchored at -1.20m!
        val curledDrift = Vector3(topAim.x * (0.64f / 0.50f), topAim.y * (0.64f / 0.50f), -0.64f)

        trace
            .addHold(80L, left = handAt(topAim, open = true))
            .addLinearMove(96L, leftStart = handAt(topAim, fist = true), leftEnd = handAt(curledDrift, fist = true))
            .addHold(200L, left = handAt(curledDrift, fist = true))

        runner.runFrames(trace.build())
        assertEquals("Fist-close Z settle must prevent depth creep", -1.20f, win.position.z, 0.02f)
    }
}
