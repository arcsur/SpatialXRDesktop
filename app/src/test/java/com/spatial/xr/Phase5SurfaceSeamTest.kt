package com.spatial.xr

import com.spatial.xr.replay.ScenarioReplayRunner
import com.spatial.xr.replay.SyntheticTraceBuilder
import com.spatial.xr.tracking.HandSnapshot
import com.spatial.xr.window.InteractiveTestCanvasSurface
import com.spatial.xr.window.SpatialWindowManager
import com.spatial.xr.window.SpatialWindowManager.Quaternion
import com.spatial.xr.window.SpatialWindowManager.Vector3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class Phase5SurfaceSeamTest {

    private fun handAt(pos: Vector3, open: Boolean = false, pinch: Boolean = false) = HandSnapshot(
        isTracked = true,
        isOpen = open,
        isPinching = pinch,
        thumbTip = pos,
        indexTip = pos,
        palmCenter = pos,
        rayOrigin = pos,
        confidence = 0.96f
    )

    @Test
    fun testInteriorPinchClicksTargetButtonsOn3DRotatedWindowWithoutMovingOrResizing() {
        val runner = ScenarioReplayRunner()
        val win = runner.windowManager.createWindow(1, "com.spatial.canvas", 101, widthMeters = 1.0f, heightMeters = 0.6f).apply {
            position = Vector3(0f, 0f, -1.2f)
            orientation = Quaternion.fromAxisAngle(Vector3(0f, 1f, 0f), Math.toRadians(20.0).toFloat())
        }
        val surface = win.contentSurface as InteractiveTestCanvasSurface
        val origPos = win.position

        // Helper: view-space hand point whose ray hits (u, v) on the 3D-rotated window
        fun aimAtUv(u: Float, v: Float): Vector3 {
            val localX = (u - 0.5f) * win.widthMeters
            val localY = (0.5f - v) * win.heightMeters
            val worldPt = win.position + runner.camera.rotateVector(Vector3(localX, localY, 0f), win.orientation)
            val viewPt = runner.camera.worldToView(worldPt)
            val s = -0.50f / viewPt.z
            return Vector3(viewPt.x * s, viewPt.y * s, -0.50f)
        }

        // Button A center: u=0.27, v=0.39; Button D center: u=0.73, v=0.75
        val btnAAim = aimAtUv(0.27f, 0.39f)
        val btnDAim = aimAtUv(0.73f, 0.75f)

        val trace = SyntheticTraceBuilder()
            .addHold(64L, right = handAt(btnAAim, open = true))
            .addHold(64L, right = handAt(btnAAim, pinch = true))
            .addHold(64L, right = handAt(btnAAim, open = true))
            .addHold(64L, right = handAt(btnDAim, open = true))
            .addHold(64L, right = handAt(btnDAim, pinch = true))
            .addHold(64L, right = handAt(btnDAim, open = true))

        val results = runner.runFrames(trace.build())
        assertEquals("Button A clicked once", 1, surface.getClickCount("A"))
        assertEquals("Button D clicked once", 1, surface.getClickCount("D"))
        assertEquals("Total clicks == 2", 2, surface.totalClicks)
        assertEquals("D", surface.lastClickButtonId)

        // Pixel accuracy for final target (0.73 * 1280 = 934.4, 0.75 * 720 = 540.0) within 15px
        assertTrue("Pixel X accurate (got ${surface.lastPointerPixelX})", abs(surface.lastPointerPixelX - 934.4f) < 15f)
        assertTrue("Pixel Y accurate (got ${surface.lastPointerPixelY})", abs(surface.lastPointerPixelY - 540.0f) < 15f)

        // Window never grabbed, moved, or resized during interior clicks
        assertTrue(results.none { it.interaction.rightGrabbedWindowId != null || it.interaction.twoHandActiveWindowId != null })
        assertEquals(origPos.x, win.position.x, 1e-4f)
        assertEquals(1.0f, win.widthMeters, 1e-4f)
        assertEquals(0.6f, win.heightMeters, 1e-4f)
    }

    @Test
    fun testInteriorPinchDragRecordsContinuousInkStroke() {
        val runner = ScenarioReplayRunner()
        val win = runner.windowManager.createWindow(1, "com.spatial.ink", 101, widthMeters = 1.0f, heightMeters = 0.6f).apply {
            position = Vector3(0f, 0f, -1.2f)
        }
        val surface = win.contentSurface as InteractiveTestCanvasSurface
        val trace = SyntheticTraceBuilder()
        val startAim = trace.aimAtWindowPoint(win.position, localX = -0.30f, localY = 0.0f, handDepthZ = -0.50f)
        val endAim = trace.aimAtWindowPoint(win.position, localX = 0.30f, localY = -0.15f, handDepthZ = -0.50f)

        trace
            .addHold(48L, right = handAt(startAim, open = true))
            .addLinearMove(240L, rightStart = handAt(startAim, pinch = true), rightEnd = handAt(endAim, pinch = true))
            .addHold(48L, right = handAt(endAim, open = true))

        runner.runFrames(trace.build())
        val stroke = surface.getInkStrokeUv()
        assertTrue("Pinch drag recorded ink stroke points (got ${stroke.size})", stroke.size >= 10)
        assertTrue("Stroke starts left of center (u=${stroke.first().first})", stroke.first().first < 0.35f)
        assertTrue("Stroke ends right of center (u=${stroke.last().first})", stroke.last().first > 0.65f)
    }

    @Test
    fun testWindowRemovalReleasesBoundContentSurface() {
        val wm = SpatialWindowManager()
        val win = wm.createWindow(1, "com.spatial.cleanup", 101)
        val surface = win.contentSurface as InteractiveTestCanvasSurface
        assertFalse(surface.isReleased)

        wm.removeWindow(1)
        assertTrue("Content surface must be released when window closes", surface.isReleased)
    }
}
