package com.spatial.xr

import com.spatial.xr.debug.DebugCommandReceiver
import com.spatial.xr.debug.SpatialTelemetry
import com.spatial.xr.util.FakeClock
import com.spatial.xr.window.SpatialWindowManager
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase0HarnessTest {

    @Test
    fun testFakeClockDeterminism() {
        val clock = FakeClock(initialMs = 5000L)
        assertEquals(5000L, clock.nowMs())
        assertEquals(5_000_000_000L, clock.nowNs())

        clock.advanceMs(350L)
        assertEquals(5350L, clock.nowMs())

        clock.setMs(1000L)
        assertEquals(1000L, clock.nowMs())
    }

    @Test
    fun testMonotonicWindowIdAllocationNeverCollidesAfterClose() {
        val wm = SpatialWindowManager()

        val id1 = wm.allocateWindowId()
        wm.createWindow(id1, "com.example.one", 100 + id1)

        val id2 = wm.allocateWindowId()
        wm.createWindow(id2, "com.example.two", 100 + id2)

        assertEquals(1, id1)
        assertEquals(2, id2)

        // Close window 1; next allocated ID MUST be 3, never overwriting window 2!
        wm.removeWindow(id1)
        val id3 = wm.allocateWindowId()
        assertEquals(3, id3)
        wm.createWindow(id3, "com.example.three", 100 + id3)

        assertNotNull(wm.getWindow(2))
        assertNotNull(wm.getWindow(3))
        assertEquals("com.example.two", wm.getWindow(2)?.packageName)
        assertEquals("com.example.three", wm.getWindow(3)?.packageName)

        // Explicit higher ID advances monotonic counter
        wm.createWindow(10, "com.example.ten", 110)
        assertEquals(11, wm.allocateWindowId())

        // clearAllWindows empties scene cleanly
        wm.clearAllWindows()
        assertTrue(wm.getAllWindows().isEmpty())
        assertNull(wm.getFocusedWindow())
    }

    @Test
    fun testFollowerThresholdCosMatchesAngleConstant() {
        val expectedCos = kotlin.math.cos(Math.toRadians(SpatialWindowManager.FOLLOWER_THRESHOLD_ANGLE_DEG.toDouble())).toFloat()
        assertEquals(expectedCos, SpatialWindowManager.FOLLOWER_THRESHOLD_COS, 1e-5f)
    }

    @Test
    fun testSpatialTelemetryThrottlingAndJsonPayload() {
        val clock = FakeClock(initialMs = 1000L)
        val lines = mutableListOf<String>()
        val telemetry = SpatialTelemetry(clock = clock, minIntervalMs = 100L) { lines.add(it) }

        val wm = SpatialWindowManager()
        wm.createWindow(1, "com.spatial.test", 101)

        val frame = SpatialTelemetry.FrameTelemetry(
            renderFps = 60.0f,
            cameraFps = 30.0f,
            mpLatencyMs = 14.2f,
            stereoHitPct = 92.5f,
            activeGesture = "FIST_GRAB",
            isDockExpanded = false,
            isArMode = true,
            isGestureVisualsEnabled = false,
            isStereoSbs = true,
            leftHand = SpatialTelemetry.HandTelemetry(tracked = true, fist = true, x = -0.1f, y = 0.2f, z = -0.5f, stereoDepthUsed = true),
            windows = wm.getAllWindows(),
            focusedWindowId = 1
        )

        val first = telemetry.emit(frame)
        assertNotNull(first)
        assertEquals(1, lines.size)

        // Within 100ms throttle window -> suppressed unless forced
        clock.advanceMs(50L)
        assertNull(telemetry.emit(frame))
        assertEquals(1, lines.size)

        // Forced emit bypasses throttle
        assertNotNull(telemetry.emit(frame, force = true))
        assertEquals(2, lines.size)

        // Verify JSON structure
        val json = JSONObject(first!!)
        assertEquals(1000L, json.getLong("t"))
        assertEquals("FIST_GRAB", json.getString("gesture"))
        assertEquals(true, json.getBoolean("ar"))
        assertEquals(false, json.getBoolean("vis"))
        assertEquals(1, json.getInt("focus"))
        assertTrue(json.getJSONObject("L").getBoolean("fist"))
        assertFalse(json.getJSONObject("R").getBoolean("tr"))
        assertEquals(1, json.getJSONArray("wins").length())
    }

    @Test
    fun testDebugCommandReceiverRouting() {
        var resetCount = -1
        var lastMode: String? = null
        var lastPreview: String? = null
        var dumped = false
        var capturedPath: String? = null

        val receiver = DebugCommandReceiver(object : DebugCommandReceiver.DebugCommandHandler {
            override fun onResetScene(windowCount: Int) {
                resetCount = windowCount
            }

            override fun onSetOptions(mode: String?, visuals: String?, stereo: String?, preview: String?, poseMode: String?) {
                lastMode = mode
                lastPreview = preview
            }

            override fun onDumpState() {
                dumped = true
            }

            override fun onCaptureFrame(outputPath: String?) {
                capturedPath = outputPath
            }
        })

        assertTrue(receiver.dispatch("reset_scene", mapOf("windows" to "2")))
        assertEquals(2, resetCount)

        assertTrue(receiver.dispatch("set_options", mapOf("mode" to "ar", "preview" to "on")))
        assertEquals("ar", lastMode)
        assertEquals("on", lastPreview)

        assertTrue(receiver.dispatch("dump_state"))
        assertTrue(dumped)

        assertTrue(receiver.dispatch("capture_frame", mapOf("path" to "/tmp/test.png")))
        assertEquals("/tmp/test.png", capturedPath)

        assertFalse(receiver.dispatch("unknown_cmd"))
    }
}
