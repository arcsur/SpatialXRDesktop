package com.spatial.xr.window

import android.view.MotionEvent
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Seam between a 3D [SpatialWindowManager.SpatialWindow] and its rendered/interactive content.
 * Live Android apps bind via [VirtualDisplayContentSurface]; windowing QA uses
 * [InteractiveTestCanvasSurface] to validate interior UV->pixel click and drag accuracy.
 */
interface WindowContentSurface {
    val surfaceId: Int
    val pixelWidth: Int
    val pixelHeight: Int

    fun uvToPixels(u: Float, v: Float): Pair<Float, Float> {
        val px = (u.coerceIn(0f, 1f) * pixelWidth).coerceIn(0f, (pixelWidth - 1).coerceAtLeast(0).toFloat())
        val py = (v.coerceIn(0f, 1f) * pixelHeight).coerceIn(0f, (pixelHeight - 1).coerceAtLeast(0).toFloat())
        return Pair(px, py)
    }

    fun onPointerEvent(
        action: SpatialInteractionEngine.PointerAction,
        u: Float,
        v: Float,
        timestampMs: Long
    )

    fun onResize(newWidthPx: Int, newHeightPx: Int)

    fun release()
}

/**
 * Pure-Kotlin interactive 2x2 button grid + pinch-drag ink canvas surface.
 * Executes identically in headless JVM replay tests and live on VITURE glasses.
 */
class InteractiveTestCanvasSurface(
    override val surfaceId: Int,
    initialWidthPx: Int = VirtualDisplayHost.DEFAULT_WIDTH,
    initialHeightPx: Int = VirtualDisplayHost.DEFAULT_HEIGHT
) : WindowContentSurface {

    data class TestButton(
        val id: String,
        val label: String,
        val uMin: Float,
        val vMin: Float,
        val uMax: Float,
        val vMax: Float
    ) {
        fun contains(u: Float, v: Float): Boolean = u in uMin..uMax && v in vMin..vMax
    }

    companion object {
        const val MAX_INK_POINTS = 120
        val DEFAULT_BUTTONS: List<TestButton> = listOf(
            TestButton("A", "BTN A", 0.08f, 0.24f, 0.46f, 0.54f),
            TestButton("B", "BTN B", 0.54f, 0.24f, 0.92f, 0.54f),
            TestButton("C", "BTN C", 0.08f, 0.60f, 0.46f, 0.90f),
            TestButton("D", "BTN D", 0.54f, 0.60f, 0.92f, 0.90f)
        )
    }

    override var pixelWidth: Int = initialWidthPx
        private set
    override var pixelHeight: Int = initialHeightPx
        private set

    val buttons: List<TestButton> = DEFAULT_BUTTONS

    @Volatile var hoveredButtonId: String? = null
        private set
    @Volatile var pressedButtonId: String? = null
        private set
    @Volatile var lastClickButtonId: String? = null
        private set
    @Volatile var totalClicks: Int = 0
        private set
    @Volatile var isReleased: Boolean = false
        private set
    @Volatile var isHovering: Boolean = false
        private set
    @Volatile var lastPointerU: Float = 0.5f
        private set
    @Volatile var lastPointerV: Float = 0.5f
        private set
    @Volatile var lastPointerPixelX: Float = initialWidthPx * 0.5f
        private set
    @Volatile var lastPointerPixelY: Float = initialHeightPx * 0.5f
        private set

    private val counts = HashMap<String, Int>().apply {
        for (b in buttons) put(b.id, 0)
    }
    private val inkPoints = CopyOnWriteArrayList<Pair<Float, Float>>()

    @Synchronized
    fun getClickCount(buttonId: String): Int = counts[buttonId] ?: 0

    fun getInkStrokeUv(): List<Pair<Float, Float>> = inkPoints.toList()

    fun clearInk() {
        inkPoints.clear()
    }

    @Synchronized
    override fun onPointerEvent(
        action: SpatialInteractionEngine.PointerAction,
        u: Float,
        v: Float,
        timestampMs: Long
    ) {
        if (isReleased) return
        val cu = u.coerceIn(0f, 1f)
        val cv = v.coerceIn(0f, 1f)
        val (px, py) = uvToPixels(cu, cv)
        lastPointerU = cu
        lastPointerV = cv
        lastPointerPixelX = px
        lastPointerPixelY = py
        isHovering = true

        val hitButton = buttons.firstOrNull { it.contains(cu, cv) }?.id
        hoveredButtonId = hitButton

        when (action) {
            SpatialInteractionEngine.PointerAction.HOVER -> Unit
            SpatialInteractionEngine.PointerAction.DOWN -> {
                pressedButtonId = hitButton
                // Start a fresh stroke on each pinch-down so separate taps never draw connecting lines
                inkPoints.clear()
                inkPoints.add(Pair(cu, cv))
            }
            SpatialInteractionEngine.PointerAction.MOVE -> {
                if (inkPoints.size < MAX_INK_POINTS) {
                    inkPoints.add(Pair(cu, cv))
                }
            }
            SpatialInteractionEngine.PointerAction.UP -> {
                if (pressedButtonId != null && pressedButtonId == hitButton) {
                    val id = pressedButtonId!!
                    counts[id] = (counts[id] ?: 0) + 1
                    totalClicks++
                    lastClickButtonId = id
                }
                pressedButtonId = null
            }
        }
    }

    override fun onResize(newWidthPx: Int, newHeightPx: Int) {
        pixelWidth = newWidthPx.coerceIn(320, 3840)
        pixelHeight = newHeightPx.coerceIn(240, 2160)
    }

    override fun release() {
        isReleased = true
        hoveredButtonId = null
        pressedButtonId = null
        isHovering = false
        inkPoints.clear()
    }
}

/**
 * Production adapter binding a [SpatialWindowManager.SpatialWindow] to a live Android
 * [VirtualDisplayHost] session and synthesizing [MotionEvent]s for app input injection.
 */
class VirtualDisplayContentSurface(
    override val surfaceId: Int,
    private val virtualDisplayHost: VirtualDisplayHost?,
    initialWidthPx: Int = VirtualDisplayHost.DEFAULT_WIDTH,
    initialHeightPx: Int = VirtualDisplayHost.DEFAULT_HEIGHT,
    private val onMotionEvent: ((MotionEvent) -> Unit)? = null
) : WindowContentSurface {

    override var pixelWidth: Int = initialWidthPx
        private set
    override var pixelHeight: Int = initialHeightPx
        private set

    private var activeDownTimeMs: Long = 0L

    override fun onPointerEvent(
        action: SpatialInteractionEngine.PointerAction,
        u: Float,
        v: Float,
        timestampMs: Long
    ) {
        val dispatcher = onMotionEvent ?: return
        val (px, py) = uvToPixels(u, v)
        val androidAction = when (action) {
            SpatialInteractionEngine.PointerAction.HOVER -> MotionEvent.ACTION_HOVER_MOVE
            SpatialInteractionEngine.PointerAction.DOWN -> {
                activeDownTimeMs = timestampMs
                MotionEvent.ACTION_DOWN
            }
            SpatialInteractionEngine.PointerAction.MOVE -> MotionEvent.ACTION_MOVE
            SpatialInteractionEngine.PointerAction.UP -> MotionEvent.ACTION_UP
        }
        val downTime = if (activeDownTimeMs > 0L) activeDownTimeMs else timestampMs
        val ev = WindowInputInjector.createMotionEvent(
            action = androidAction,
            pixelX = px,
            pixelY = py,
            downTime = downTime,
            eventTime = timestampMs
        )
        try {
            dispatcher.invoke(ev)
        } finally {
            ev.recycle()
        }
    }

    override fun onResize(newWidthPx: Int, newHeightPx: Int) {
        pixelWidth = newWidthPx.coerceIn(320, 3840)
        pixelHeight = newHeightPx.coerceIn(240, 2160)
        virtualDisplayHost?.resizeDisplaySession(surfaceId, pixelWidth, pixelHeight)
    }

    override fun release() {
        virtualDisplayHost?.releaseDisplaySession(surfaceId)
    }
}
