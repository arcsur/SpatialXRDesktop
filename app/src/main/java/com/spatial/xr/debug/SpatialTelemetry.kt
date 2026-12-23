package com.spatial.xr.debug

import android.util.Log
import com.spatial.xr.util.Clock
import com.spatial.xr.util.SystemClockImpl
import com.spatial.xr.window.SpatialWindowManager
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque

/**
 * Compact structured telemetry emitter for live hardware QA over ADB logcat
 * (`adb logcat -s SpatialTelemetry`) and in-memory inspection in tests.
 */
class SpatialTelemetry(
    private val clock: Clock = SystemClockImpl,
    private val minIntervalMs: Long = 100L,
    private val maxHistory: Int = 50,
    private val sink: (String) -> Unit = { line ->
        try {
            Log.i(TAG, line)
        } catch (_: Throwable) {
            // Headless JVM unit test environment where android.util.Log is stubbed
        }
    }
) {
    companion object {
        const val TAG = "SpatialTelemetry"
    }

    data class HandTelemetry(
        val tracked: Boolean = false,
        val pinching: Boolean = false,
        val fist: Boolean = false,
        val open: Boolean = false,
        val x: Float = 0f,
        val y: Float = 0f,
        val z: Float = 0f,
        val pinchDistMeters: Float = 0.1f,
        val stereoDepthUsed: Boolean = false
    )

    data class FrameTelemetry(
        val renderFps: Float = 0f,
        val cameraFps: Float = 0f,
        val mpLatencyMs: Float = 0f,
        val stereoHitPct: Float = 0f,
        val activeGesture: String = "NONE",
        val isDockExpanded: Boolean = false,
        val isArMode: Boolean = false,
        val isGestureVisualsEnabled: Boolean = true,
        val isStereoSbs: Boolean = true,
        val poseMode: String = "HEAD_LOCKED",
        val headPosition: SpatialWindowManager.Vector3 = SpatialWindowManager.Vector3(0f, 0f, 0f),
        val headOrientation: SpatialWindowManager.Quaternion = SpatialWindowManager.Quaternion.IDENTITY,
        val leftHand: HandTelemetry = HandTelemetry(),
        val rightHand: HandTelemetry = HandTelemetry(),
        val windows: Collection<SpatialWindowManager.SpatialWindow> = emptyList(),
        val focusedWindowId: Int? = null,
        val extraEvent: String? = null
    )

    private var lastEmitMs: Long = Long.MIN_VALUE
    private val history = ArrayDeque<String>(maxHistory)

    @Synchronized
    fun emit(frame: FrameTelemetry, force: Boolean = false): String? {
        val now = clock.nowMs()
        if (!force && lastEmitMs != Long.MIN_VALUE && (now - lastEmitMs) < minIntervalMs) {
            return null
        }
        lastEmitMs = now
        val json = toJson(frame, now)
        recordAndSink(json)
        return json
    }

    @Synchronized
    fun emitEvent(eventName: String, details: Map<String, Any?> = emptyMap()): String {
        val root = JSONObject().apply {
            put("t", clock.nowMs())
            put("event", eventName)
            for ((k, v) in details) {
                put(k, v ?: JSONObject.NULL)
            }
        }
        val json = root.toString()
        recordAndSink(json)
        return json
    }

    @Synchronized
    fun getHistory(): List<String> = history.toList()

    @Synchronized
    fun clearHistory() {
        history.clear()
        lastEmitMs = Long.MIN_VALUE
    }

    private fun recordAndSink(json: String) {
        if (history.size >= maxHistory) {
            history.removeFirst()
        }
        history.addLast(json)
        sink(json)
    }

    private fun round3(v: Float): Double = Math.round(v * 1000.0) / 1000.0
    private fun round1(v: Float): Double = Math.round(v * 10.0) / 10.0

    private fun handToJson(h: HandTelemetry): JSONObject = JSONObject().apply {
        put("tr", h.tracked)
        if (h.tracked) {
            put("pinch", h.pinching)
            put("fist", h.fist)
            put("open", h.open)
            put("x", round3(h.x))
            put("y", round3(h.y))
            put("z", round3(h.z))
            put("pd", round3(h.pinchDistMeters))
            put("st", h.stereoDepthUsed)
        }
    }

    private fun toJson(frame: FrameTelemetry, timestampMs: Long): String {
        val winArray = JSONArray()
        for (w in frame.windows) {
            winArray.put(JSONObject().apply {
                put("id", w.windowId)
                put("pkg", w.packageName)
                put("x", round3(w.position.x))
                put("y", round3(w.position.y))
                put("z", round3(w.position.z))
                put("w", round3(w.widthMeters))
                put("h", round3(w.heightMeters))
                put("qw", round3(w.orientation.w))
                put("qx", round3(w.orientation.x))
                put("qy", round3(w.orientation.y))
                put("qz", round3(w.orientation.z))
                val testSurf = w.contentSurface as? com.spatial.xr.window.InteractiveTestCanvasSurface
                if (testSurf != null) {
                    put("clicks", testSurf.totalClicks)
                    put("ink", testSurf.getInkStrokeUv().size)
                    if (testSurf.lastClickButtonId != null) {
                        put("lastBtn", testSurf.lastClickButtonId)
                    }
                }
            })
        }

        return JSONObject().apply {
            put("t", timestampMs)
            put("fps", round1(frame.renderFps))
            put("camFps", round1(frame.cameraFps))
            put("mpMs", round1(frame.mpLatencyMs))
            put("stPct", round1(frame.stereoHitPct))
            put("gesture", frame.activeGesture)
            put("dock", frame.isDockExpanded)
            put("ar", frame.isArMode)
            put("vis", frame.isGestureVisualsEnabled)
            put("sbs", frame.isStereoSbs)
            put("pose", frame.poseMode)
            put("head", JSONObject().apply {
                put("x", round3(frame.headPosition.x))
                put("y", round3(frame.headPosition.y))
                put("z", round3(frame.headPosition.z))
                put("qw", round3(frame.headOrientation.w))
                put("qx", round3(frame.headOrientation.x))
                put("qy", round3(frame.headOrientation.y))
                put("qz", round3(frame.headOrientation.z))
            })
            put("focus", frame.focusedWindowId ?: JSONObject.NULL)
            put("L", handToJson(frame.leftHand))
            put("R", handToJson(frame.rightHand))
            put("wins", winArray)
            if (frame.extraEvent != null) {
                put("event", frame.extraEvent)
            }
        }.toString()
    }
}
