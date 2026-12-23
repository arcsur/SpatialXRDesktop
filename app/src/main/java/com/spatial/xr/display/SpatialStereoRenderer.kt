package com.spatial.xr.display

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.view.SurfaceHolder
import com.spatial.xr.bridge.NativeBridge
import com.spatial.xr.debug.SpatialTelemetry
import com.spatial.xr.window.AppLauncherRepository
import com.spatial.xr.window.SpatialWindowManager
import com.spatial.xr.window.WindowInputInjector
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.cos
import kotlin.math.sin

class SpatialStereoRenderer(
    private val context: Context? = null,
    private val surfaceHolder: SurfaceHolder,
    private val windowManager: SpatialWindowManager,
    private val launcherRepository: AppLauncherRepository = AppLauncherRepository(),
    private val telemetry: SpatialTelemetry? = null
) : Thread("SpatialStereoRenderer") {

    @Volatile
    private var isRunning = true

    @Volatile
    var isStereoSideBySide = true

    @Volatile
    var isDockExpanded = false

    @Volatile
    var pointerX: Float = 0f

    @Volatile
    var pointerY: Float = 0f

    @Volatile
    var isPointerActive: Boolean = false

    @Volatile
    var isPinching: Boolean = false

    @Volatile
    var isHandsTracked: Boolean = false

    @Volatile
    var isBackgroundVisible: Boolean = true

    @Volatile
    var isGestureVisualsEnabled: Boolean = true

    @Volatile
    var isPreviewEnabled: Boolean = false

    @Volatile
    var onPreviewFrameListener: ((Bitmap) -> Unit)? = null

    private data class CaptureRequest(
        val outputPath: String,
        val onSaved: ((Boolean, String) -> Unit)?
    )

    private val pendingCapture = AtomicReference<CaptureRequest?>(null)
    private var previewBitmap: Bitmap? = null
    private var captureBitmap: Bitmap? = null
    private var lastPreviewTimestampMs: Long = 0L
    private var fpsWindowStartMs: Long = 0L
    private var fpsWindowFrames: Int = 0
    @Volatile
    private var measuredRenderFps: Float = 0f

    data class HandRenderInfo(
        var isTracked: Boolean = false,
        var thumbScreenX: Float = 0.5f,
        var thumbScreenY: Float = 0.5f,
        var indexScreenX: Float = 0.5f,
        var indexScreenY: Float = 0.5f,
        var pinchDistanceMeters: Float = 0.1f,
        var isPinching: Boolean = false,
        var isOpen: Boolean = false,
        var isFist: Boolean = false,
        var aimScreenX: Float = 0.5f,
        var aimScreenY: Float = 0.5f
    )

    val leftHandInfo = HandRenderInfo()
    val rightHandInfo = HandRenderInfo()
    private val leftDots = FloatArray(8)
    private val rightDots = FloatArray(8)

    private val leftRay = FloatArray(6)
    private val rightRay = FloatArray(6)
    private val leftPinchPos = FloatArray(3)
    private val rightPinchPos = FloatArray(3)

    private val leftHandPos = FloatArray(3)
    private val rightHandPos = FloatArray(3)
    val smoothLeftHandPos = FloatArray(3)
    val smoothRightHandPos = FloatArray(3)
    private var wasLeftHandPosValid = false
    private var wasRightHandPosValid = false

    // Interpolated 60 FPS tracking states
    private val smoothLeftPinchPos = FloatArray(3)
    private val smoothRightPinchPos = FloatArray(3)
    private var wasLeftPinchValid = false
    private var wasRightPinchValid = false
    private var wasLeftTracked = false
    private var wasRightTracked = false

    data class HandFistGrabState(
        var wasOpenOverWindowId: Int? = null,
        var isGrabbingWindow: Boolean = false,
        var grabbedWindowId: Int? = null,
        var grabStartHandPos: SpatialWindowManager.Vector3 = SpatialWindowManager.Vector3(0f, 0f, 0f),
        var grabStartWindowPos: SpatialWindowManager.Vector3 = SpatialWindowManager.Vector3(0f, 0f, 0f)
    )

    val leftGrabState = HandFistGrabState()
    val rightGrabState = HandFistGrabState()

    private fun smoothScreen(current: Float, target: Float, deadband: Float = 0.001f): Float {
        val diff = target - current
        val absDiff = Math.abs(diff)
        if (absDiff < deadband) return current
        if (absDiff > 0.30f) {
            // Jump > 30% screen: snap immediately, never drag across screen
            return target
        }
        val alpha = when {
            absDiff < 0.008f -> 0.30f // small tremor (< 8px): responsive suppression
            absDiff < 0.040f -> 0.55f // fluid interactive motion, low trailing
            absDiff < 0.150f -> 0.82f // fast follow
            else -> 0.98f             // instantaneous snap
        }
        return current + diff * alpha
    }

    private fun smoothMetric(current: Float, target: Float, deadband: Float = 0.002f): Float {
        val diff = target - current
        val absDiff = Math.abs(diff)
        if (absDiff < deadband) return current
        if (absDiff > 0.20f) {
            // Jump > 20cm: snap immediately, never drag across hands
            return target
        }
        val alpha = when {
            absDiff < 0.005f -> 0.30f // < 5mm
            absDiff < 0.035f -> 0.60f // 5mm - 35mm: tight follow
            absDiff < 0.120f -> 0.85f // 35mm - 120mm: immediate response
            else -> 0.98f             // fast arm movement
        }
        return current + diff * alpha
    }

    var isWindowCloseConfirming = false
    var windowCloseProgress = 0f
    var windowCloseTargetWindowId: Int? = null
    var windowCloseStartTimestamp = 0L
    var thumbFacingMockLeft = true
    var thumbFacingMockRight = true

    companion object {
        const val WINDOW_CLOSE_CONFIRM_DELAY_MS = 400L
        const val WINDOW_CLASP_MAX_DISTANCE_METERS = 0.14f
    }

    private var twoHandTransformActive = false
    private var activeTwoHandWindowId: Int = 1
    private var palmLookStartTime = 0L
    private var palmLookCooldownUntil = 0L
    private var wasPinchingLastFrame = false

    private var singleHandResizeActive = false
    private var singleHandResizeWindowId: Int = 1
    private var activeResizeCorner: SpatialWindowManager.ResizeCorner? = null
    private var grabStartScreenX = 0f
    private var grabStartScreenY = 0f
    private var grabStartWindowWidth = 0.96f
    private var grabStartWindowHeight = 0.54f

    private var hoveredResizeCorner: SpatialWindowManager.ResizeCorner? = null
    private var hoveredWindowId: Int? = null

    private var currentViewportW: Float = 960f
    private var currentViewportH: Float = 1080f

    var dockAutoCloseTimeoutMs: Long = 12000L
    private var dockOpenTimestamp: Long = 0L

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 28f
        textAlign = Paint.Align.CENTER
    }

    private var frameCount = 0L

    fun stopRendering() {
        isRunning = false
        interrupt()
    }

    fun openDock() {
        isDockExpanded = true
        dockOpenTimestamp = System.currentTimeMillis()
        windowManager.setWristDockVisible(true)
    }

    fun closeDock() {
        isDockExpanded = false
        windowManager.setWristDockVisible(false)
    }

    fun toggleDock() {
        if (isDockExpanded) {
            closeDock()
        } else {
            openDock()
        }
    }

    fun resetDockTimeout() {
        if (isDockExpanded) {
            dockOpenTimestamp = System.currentTimeMillis()
        }
    }

    fun setPointer(x: Float, y: Float, active: Boolean, pinching: Boolean = false) {
        pointerX = x
        pointerY = y
        isPointerActive = active
        isPinching = pinching
    }

    fun requestFrameCapture(outputPath: String, onSaved: ((Boolean, String) -> Unit)? = null) {
        pendingCapture.set(CaptureRequest(outputPath, onSaved))
    }

    fun emitTelemetrySnapshot(force: Boolean = false): String? {
        val sink = telemetry ?: return null
        val activeGesture = when {
            isWindowCloseConfirming -> "CLASP_CLOSE"
            twoHandTransformActive -> "TWO_HAND_TRANSFORM"
            leftGrabState.isGrabbingWindow || rightGrabState.isGrabbingWindow -> "FIST_GRAB"
            singleHandResizeActive -> "SINGLE_HAND_RESIZE"
            isPinching -> "PINCH"
            else -> "NONE"
        }
        return sink.emit(
            SpatialTelemetry.FrameTelemetry(
                renderFps = measuredRenderFps,
                activeGesture = activeGesture,
                isDockExpanded = isDockExpanded,
                isArMode = !isBackgroundVisible,
                isGestureVisualsEnabled = isGestureVisualsEnabled,
                isStereoSbs = isStereoSideBySide,
                leftHand = SpatialTelemetry.HandTelemetry(
                    tracked = leftHandInfo.isTracked,
                    pinching = leftHandInfo.isPinching,
                    fist = leftHandInfo.isFist,
                    open = leftHandInfo.isOpen,
                    x = smoothLeftHandPos[0],
                    y = smoothLeftHandPos[1],
                    z = smoothLeftHandPos[2],
                    pinchDistMeters = leftHandInfo.pinchDistanceMeters
                ),
                rightHand = SpatialTelemetry.HandTelemetry(
                    tracked = rightHandInfo.isTracked,
                    pinching = rightHandInfo.isPinching,
                    fist = rightHandInfo.isFist,
                    open = rightHandInfo.isOpen,
                    x = smoothRightHandPos[0],
                    y = smoothRightHandPos[1],
                    z = smoothRightHandPos[2],
                    pinchDistMeters = rightHandInfo.pinchDistanceMeters
                ),
                windows = windowManager.getAllWindows(),
                focusedWindowId = windowManager.getFocusedWindow()?.windowId
            ),
            force = force
        )
    }

    fun renderSingleEyePreviewBitmap(width: Int = 640, height: Int = 360): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        render2DOverviewToCanvas(c, "2D PREVIEW")
        return bmp
    }

    private fun render2DOverviewToCanvas(canvas: Canvas, eyeLabel: String) {
        val w = canvas.width.toFloat()
        val h = canvas.height.toFloat()
        if (w <= 0f || h <= 0f) return
        if (isBackgroundVisible) {
            canvas.drawColor(Color.parseColor("#080B18"))
        } else {
            canvas.drawColor(Color.BLACK)
        }
        renderEyeView(canvas, 0f, 0f, w, h, ipdOffset = 0f, eyeName = eyeLabel)
    }

    private fun handlePreviewAndCapture() {
        val now = System.currentTimeMillis()

        // 1. Handle one-shot ADB PNG frame capture if requested
        val captureReq = pendingCapture.getAndSet(null)
        if (captureReq != null) {
            var ok = false
            try {
                val bmp = captureBitmap ?: Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888).also {
                    captureBitmap = it
                }
                val c = Canvas(bmp)
                render2DOverviewToCanvas(c, "ADB CAPTURE")
                val target = File(captureReq.outputPath)
                target.parentFile?.mkdirs()
                val tmp = File("${captureReq.outputPath}.tmp")
                FileOutputStream(tmp).use { out ->
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
                ok = tmp.renameTo(target)
            } catch (_: Exception) {
                ok = false
            }
            telemetry?.emitEvent(
                "frame_captured",
                mapOf("ok" to ok, "path" to captureReq.outputPath)
            )
            captureReq.onSaved?.invoke(ok, captureReq.outputPath)
        }

        // 2. Throttled 15 Hz on-phone 2D glasses preview mirror
        val listener = onPreviewFrameListener
        if (isPreviewEnabled && listener != null && (now - lastPreviewTimestampMs) >= 66L) {
            lastPreviewTimestampMs = now
            try {
                val bmp = previewBitmap ?: Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888).also {
                    previewBitmap = it
                }
                val c = Canvas(bmp)
                render2DOverviewToCanvas(c, "PHONE MIRROR")
                val copy = bmp.copy(Bitmap.Config.ARGB_8888, false)
                if (copy != null) {
                    listener.invoke(copy)
                }
            } catch (_: Exception) {
                // Ignore preview rendering errors so glasses rendering is never disrupted
            }
        }
    }

    override fun run() {
        // Pre-load apps if empty
        if (launcherRepository.getApps().isEmpty()) {
            launcherRepository.loadLaunchableApps()
        }

        // Ensure at least one default holographic window exists
        if (windowManager.getAllWindows().isEmpty()) {
            windowManager.createWindow(
                windowId = 1,
                packageName = "com.spatial.xr.desktop",
                displaySessionId = 101,
                widthMeters = 1.0f,
                heightMeters = 0.6f
            ).apply {
                position = SpatialWindowManager.Vector3(0f, 0.05f, -1.2f)
            }
        }

        while (isRunning) {
            updateHandTracking()

            val canvas = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    surfaceHolder.lockHardwareCanvas()
                } else {
                    surfaceHolder.lockCanvas()
                }
            } catch (e: Exception) {
                null
            }

            if (canvas != null) {
                try {
                    renderSpatialScene(canvas)
                    frameCount++
                    fpsWindowFrames++
                    val nowMs = System.currentTimeMillis()
                    if (fpsWindowStartMs == 0L) {
                        fpsWindowStartMs = nowMs
                    } else if (nowMs - fpsWindowStartMs >= 500L) {
                        measuredRenderFps = fpsWindowFrames * 1000f / (nowMs - fpsWindowStartMs).toFloat()
                        fpsWindowStartMs = nowMs
                        fpsWindowFrames = 0
                    }
                    handlePreviewAndCapture()
                    emitTelemetrySnapshot(force = false)
                } catch (e: Exception) {
                    // Suppress render exceptions during surface reconfiguration
                } finally {
                    try {
                        surfaceHolder.unlockCanvasAndPost(canvas)
                    } catch (e: Exception) {
                        // Surface might have been destroyed
                    }
                }
            }

            try {
                sleep(16) // ~60 FPS
            } catch (e: InterruptedException) {
                break
            }
        }
    }

    private fun renderSpatialScene(canvas: Canvas) {
        val totalW = canvas.width
        val totalH = canvas.height
        if (totalW <= 0 || totalH <= 0) return

        // Clear background: solid black for transparent see-through OLED in AR mode
        if (isBackgroundVisible) {
            canvas.drawColor(Color.parseColor("#080B18"))
        } else {
            canvas.drawColor(Color.BLACK)
        }

        if (isStereoSideBySide) {
            val eyeW = totalW / 2
            val eyeH = totalH
            currentViewportW = eyeW.toFloat()
            currentViewportH = eyeH.toFloat()

            // Left Eye: IPD offset -10px
            canvas.save()
            canvas.clipRect(0, 0, eyeW, eyeH)
            renderEyeView(canvas, 0f, 0f, eyeW.toFloat(), eyeH.toFloat(), ipdOffset = -10f, eyeName = "LEFT EYE")
            canvas.restore()

            // Right Eye: IPD offset +10px
            canvas.save()
            canvas.translate(eyeW.toFloat(), 0f)
            canvas.clipRect(0, 0, eyeW, eyeH)
            renderEyeView(canvas, 0f, 0f, eyeW.toFloat(), eyeH.toFloat(), ipdOffset = 10f, eyeName = "RIGHT EYE")
            canvas.restore()

            // Draw center dividing divider line for SBS calibration only in VR mode
            if (isBackgroundVisible) {
                paint.color = Color.parseColor("#30FFFFFF")
                paint.strokeWidth = 2f
                canvas.drawLine(eyeW.toFloat(), 0f, eyeW.toFloat(), eyeH.toFloat(), paint)
            }
        } else {
            // Monoscopic 2D output
            currentViewportW = totalW.toFloat()
            currentViewportH = totalH.toFloat()
            renderEyeView(canvas, 0f, 0f, totalW.toFloat(), totalH.toFloat(), ipdOffset = 0f, eyeName = "2D OVERVIEW")
        }
    }

    private fun renderEyeView(
        canvas: Canvas,
        ox: Float,
        oy: Float,
        w: Float,
        h: Float,
        ipdOffset: Float,
        eyeName: String
    ) {
        val cx = ox + w * 0.5f + ipdOffset
        val cy = oy + h * 0.5f

        // 1. Draw 3D Perspective Floor Grid
        if (isBackgroundVisible) {
            drawPerspectiveFloor(canvas, cx, cy, w, h)
        }

        // 2. Draw Center Crosshair Alignment Reticle
        if (isBackgroundVisible) {
            drawCenterReticle(canvas, cx, cy)
        }

        // 3. Draw Spatial Windows
        drawSpatialWindows(canvas, cx, cy, w, h, ipdOffset)

        // 4. Draw 3D Curved App Dock or Floating Wrist Anchor
        if (isDockExpanded || windowManager.isWristDockVisible()) {
            drawCurvedAppDock(canvas, cx, cy, w, h)
        } else {
            drawWristDockAnchor(canvas, cx, cy, w, h)
        }

        // 5. Draw Dual-Hand Tracking Dots & Gesture Feedback
        if (isHandsTracked || isPointerActive) {
            drawHandTrackingVisuals(canvas, cx, cy, w, h)
        }

        // 6. Draw HUD Info Header
        if (isBackgroundVisible) {
            drawHudHeader(canvas, ox, oy, w, h, eyeName)
        }
    }

    private fun drawPerspectiveFloor(canvas: Canvas, cx: Float, cy: Float, w: Float, h: Float) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.5f
        paint.color = Color.parseColor("#1A00E5FF") // Subtle glowing cyan grid

        val horizonY = cy + h * 0.12f
        val bottomY = h

        // Longitudinal perspective lines vanishing to horizon
        val numLines = 14
        for (i in -numLines..numLines) {
            val bottomX = cx + (i * w / (numLines * 0.9f))
            canvas.drawLine(cx, horizonY, bottomX, bottomY, paint)
        }

        // Transverse horizontal depth lines with logarithmic spacing
        for (i in 1..8) {
            val progress = (i.toFloat() / 8f)
            val y = horizonY + (bottomY - horizonY) * (progress * progress)
            paint.alpha = (progress * 60).toInt()
            canvas.drawLine(0f, y, w, y, paint)
        }

        // Glowing horizon beam
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2f
        paint.color = Color.parseColor("#4000E5FF")
        canvas.drawLine(0f, horizonY, w, horizonY, paint)
    }

    private fun drawCenterReticle(canvas: Canvas, cx: Float, cy: Float) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2f
        paint.color = Color.parseColor("#6000E5FF")

        // Outer ring
        canvas.drawCircle(cx, cy, 14f, paint)

        // Cardinal reticle ticks
        canvas.drawLine(cx - 24f, cy, cx - 16f, cy, paint)
        canvas.drawLine(cx + 16f, cy, cx + 24f, cy, paint)
        canvas.drawLine(cx, cy - 24f, cx, cy - 16f, paint)
        canvas.drawLine(cx, cy + 16f, cx, cy + 24f, paint)

        // Center dot
        paint.style = Paint.Style.FILL
        canvas.drawCircle(cx, cy, 3f, paint)
    }

    private fun drawSpatialWindows(canvas: Canvas, cx: Float, cy: Float, w: Float, h: Float, ipdOffset: Float) {
        val focal = h * 0.95f

        for (win in windowManager.getAllWindows()) {
            val hw = win.widthMeters * 0.5f
            val hh = win.heightMeters * 0.5f

            // 4 corners in window local coordinates (Z = 0)
            val vTL = SpatialWindowManager.Vector3(-hw, hh, 0f)
            val vTR = SpatialWindowManager.Vector3(hw, hh, 0f)
            val vBR = SpatialWindowManager.Vector3(hw, -hh, 0f)
            val vBL = SpatialWindowManager.Vector3(-hw, -hh, 0f)

            // Rotate each corner vector by window orientation in 3D
            val rTL = windowManager.rotateVector(vTL, win.orientation)
            val rTR = windowManager.rotateVector(vTR, win.orientation)
            val rBR = windowManager.rotateVector(vBR, win.orientation)
            val rBL = windowManager.rotateVector(vBL, win.orientation)

            // True 3D world coordinates of all 4 corners
            val cTL = SpatialWindowManager.Vector3(win.position.x + rTL.x, win.position.y + rTL.y, win.position.z + rTL.z)
            val cTR = SpatialWindowManager.Vector3(win.position.x + rTR.x, win.position.y + rTR.y, win.position.z + rTR.z)
            val cBR = SpatialWindowManager.Vector3(win.position.x + rBR.x, win.position.y + rBR.y, win.position.z + rBR.z)
            val cBL = SpatialWindowManager.Vector3(win.position.x + rBL.x, win.position.y + rBL.y, win.position.z + rBL.z)

            // Perspective project each 3D corner according to its individual depth and stereoscopic parallax
            fun projectCorner(pt: SpatialWindowManager.Vector3): Pair<Float, Float> {
                val zDepth = Math.abs(pt.z).coerceAtLeast(0.35f)
                val parallax = (ipdOffset * 1.2f) / zDepth
                val sx = cx + (pt.x / zDepth) * focal + parallax
                val sy = cy - (pt.y / zDepth) * focal
                return Pair(sx, sy)
            }

            val pTL = projectCorner(cTL)
            val pTR = projectCorner(cTR)
            val pBR = projectCorner(cBR)
            val pBL = projectCorner(cBL)

            val winCx = (pTL.first + pTR.first + pBR.first + pBL.first) * 0.25f
            val winCy = (pTL.second + pTR.second + pBR.second + pBL.second) * 0.25f
            val distZ = Math.abs(win.position.z).coerceAtLeast(0.4f)

            val windowPath = Path().apply {
                moveTo(pTL.first, pTL.second)
                lineTo(pTR.first, pTR.second)
                lineTo(pBR.first, pBR.second)
                lineTo(pBL.first, pBL.second)
                close()
            }

            // Window Glass Body
            paint.style = Paint.Style.FILL
            paint.color = Color.parseColor("#E0151828")
            canvas.drawPath(windowPath, paint)

            val isWinFistGrabbed = (leftGrabState.isGrabbingWindow && leftGrabState.grabbedWindowId == win.windowId) ||
                    (rightGrabState.isGrabbingWindow && rightGrabState.grabbedWindowId == win.windowId)
            val isWinHoveredByOpenHand = (leftGrabState.wasOpenOverWindowId == win.windowId) ||
                    (rightGrabState.wasOpenOverWindowId == win.windowId)
            val isWinHovered = (win.windowId == hoveredWindowId)
            val isWinActive = singleHandResizeActive && win.windowId == singleHandResizeWindowId
            val isWinClosing = isWindowCloseConfirming && windowCloseTargetWindowId == win.windowId

            // Window Frame
            paint.style = Paint.Style.STROKE
            when {
                isWinClosing -> {
                    paint.strokeWidth = 5.0f
                    paint.color = Color.parseColor("#FFFF3B30") // Danger Red when clasp close is confirming
                }
                isWinFistGrabbed -> {
                    paint.strokeWidth = 4.5f
                    paint.color = Color.parseColor("#FF00FFFF") // Vivid active cyan glow when grabbed
                }
                isWinActive -> {
                    paint.strokeWidth = 4.0f
                    paint.color = Color.parseColor("#FF00E5FF")
                }
                isWinHoveredByOpenHand -> {
                    paint.strokeWidth = 3.5f
                    paint.color = Color.parseColor("#FF00E5FF") // Ready to grab
                }
                else -> {
                    paint.strokeWidth = 2.5f
                    paint.color = Color.parseColor("#9000E5FF")
                }
            }
            canvas.drawPath(windowPath, paint)

            // Closing confirmation progress arc
            if (isWinClosing && windowCloseProgress > 0f) {
                val midTopX = (pTL.first + pTR.first) * 0.5f
                val midTopY = (pTL.second + pTR.second) * 0.5f
                val arcRadius = 26f
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 4.5f
                paint.color = Color.parseColor("#80FF3B30")
                canvas.drawCircle(midTopX, midTopY, arcRadius, paint)
                paint.color = Color.parseColor("#FFFF3B30")
                val sweepAngle = windowCloseProgress * 360f
                val oval = RectF(midTopX - arcRadius, midTopY - arcRadius, midTopX + arcRadius, midTopY + arcRadius)
                canvas.drawArc(oval, -90f, sweepAngle, false, paint)
            }

            if (isGestureVisualsEnabled) {
                // Diagonal corner-to-corner stretch guideline (Iron Man gesture)
                paint.strokeWidth = 1.5f
                paint.color = Color.parseColor("#80FF007F")
                paint.pathEffect = DashPathEffect(floatArrayOf(10f, 10f), 0f)
                canvas.drawLine(pTL.first, pTL.second, pBR.first, pBR.second, paint)
                paint.pathEffect = null

                // 4 Glowing Corner Grab Handles with generous snap rings
                val cornerList = listOf(
                    Pair(SpatialWindowManager.ResizeCorner.TOP_LEFT, pTL),
                    Pair(SpatialWindowManager.ResizeCorner.TOP_RIGHT, pTR),
                    Pair(SpatialWindowManager.ResizeCorner.BOTTOM_LEFT, pBL),
                    Pair(SpatialWindowManager.ResizeCorner.BOTTOM_RIGHT, pBR)
                )
                for ((cornerEnum, pt) in cornerList) {
                    val (cornerX, cornerY) = pt
                    val isHovered = (isWinHovered && hoveredResizeCorner == cornerEnum) ||
                            (isWinActive && singleHandResizeActive && activeResizeCorner == cornerEnum)
                    val baseRadius = if (isHovered) 13f else 8f
                    val ringRadius = if (isHovered) 18f else 11f

                    paint.style = Paint.Style.FILL
                    paint.color = if (isHovered) Color.parseColor("#FF00E5FF") else Color.parseColor("#FFFFD700") // Cyan when hovered, Gold otherwise
                    canvas.drawCircle(cornerX, cornerY, baseRadius, paint)

                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = if (isHovered) 3f else 2f
                    paint.color = Color.WHITE
                    canvas.drawCircle(cornerX, cornerY, ringRadius, paint)

                    // Outer proximity tolerance ring
                    paint.strokeWidth = 1f
                    paint.color = if (isHovered) Color.argb(120, 0, 229, 255) else Color.argb(40, 255, 255, 255)
                    canvas.drawCircle(cornerX, cornerY, ringRadius + 10f, paint)
                }

                // Two-hand corner pinch indicators
                paint.style = Paint.Style.FILL
                paint.color = Color.parseColor("#E0FF007F")
                canvas.drawCircle(pTL.first, pTL.second, 14f, paint)
                canvas.drawCircle(pBR.first, pBR.second, 14f, paint)
                paint.style = Paint.Style.STROKE
                paint.color = Color.WHITE
                paint.strokeWidth = 2.5f
                canvas.drawCircle(pTL.first, pTL.second, 14f, paint)
                canvas.drawCircle(pBR.first, pBR.second, 14f, paint)
            }

            // Holographic Window Content
            textPaint.textSize = 24f
            textPaint.color = Color.parseColor("#FF00E5FF")
            canvas.drawText("SPATIAL HOLOGRAM WINDOW [ID #${win.windowId}]", winCx, winCy - 20f, textPaint)

            textPaint.textSize = 18f
            textPaint.color = Color.parseColor("#FFA0B0D0")
            canvas.drawText(
                "Size: ${String.format("%.2f", win.widthMeters)}m × ${String.format("%.2f", win.heightMeters)}m | Depth: ${String.format("%.2f", distZ)}m",
                winCx,
                winCy + 15f,
                textPaint
            )
            if (isGestureVisualsEnabled) {
                textPaint.textSize = 16f
                textPaint.color = Color.parseColor("#80FFFFFF")
                canvas.drawText("Pinch corners with 2 hands to resize & angle in 3D", winCx, winCy + 42f, textPaint)
            }
        }
    }

    private fun drawCurvedAppDock(canvas: Canvas, cx: Float, cy: Float, w: Float, h: Float) {
        val dockItems = launcherRepository.computeCurvedDockLayout(arcRadiusMeters = 0.9f, yOffsetMeters = -0.22f)
        if (dockItems.isEmpty()) return

        val focal = h * 0.95f
        val dockY = cy + h * 0.28f

        // Draw curved backdrop arc pill
        paint.style = Paint.Style.FILL
        paint.color = Color.parseColor("#D0101426")
        val dockW = (w * 0.75f).coerceAtMost(700f)
        val dockRect = RectF(cx - dockW * 0.5f, dockY - 45f, cx + dockW * 0.5f, dockY + 55f)
        canvas.drawRoundRect(dockRect, 30f, 30f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2f
        paint.color = Color.parseColor("#8000E5FF")
        canvas.drawRoundRect(dockRect, 30f, 30f, paint)

        // Draw auto-close timeout indicator line at bottom of dock pill
        val elapsed = (System.currentTimeMillis() - dockOpenTimestamp).coerceAtLeast(0L)
        val remainingFraction = (1.0f - elapsed.toFloat() / dockAutoCloseTimeoutMs.coerceAtLeast(1L)).coerceIn(0f, 1f)
        if (remainingFraction > 0f) {
            paint.strokeWidth = 2.5f
            paint.color = Color.parseColor("#4000E5FF")
            val barY = dockRect.bottom - 4f
            val halfBarW = (dockW * 0.45f) * remainingFraction
            canvas.drawLine(cx - halfBarW, barY, cx + halfBarW, barY, paint)
        }

        // Draw individual dock app icons
        val maxIcons = dockItems.size.coerceAtMost(7)
        val spacing = dockW / (maxIcons + 1)
        val startX = cx - dockW * 0.5f + spacing

        for (i in 0 until maxIcons) {
            val item = dockItems[i]
            val iconX = startX + i * spacing
            val iconY = dockY

            // Icon background circle
            paint.style = Paint.Style.FILL
            paint.color = Color.parseColor("#FF1E2648")
            canvas.drawCircle(iconX, iconY, 24f, paint)

            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2f
            paint.color = Color.parseColor("#FF00E5FF")
            canvas.drawCircle(iconX, iconY, 24f, paint)

            // App Label initial / icon letter
            textPaint.textSize = 20f
            textPaint.color = Color.WHITE
            val initial = if (item.appItem.label.isNotEmpty()) item.appItem.label.take(1).uppercase() else "A"
            canvas.drawText(initial, iconX, iconY + 7f, textPaint)

            // Short app name below icon
            textPaint.textSize = 12f
            textPaint.color = Color.parseColor("#CCFFFFFF")
            val shortName = if (item.appItem.label.length > 7) item.appItem.label.take(6) + "…" else item.appItem.label
            canvas.drawText(shortName, iconX, iconY + 40f, textPaint)
        }
    }

    private fun drawWristDockAnchor(canvas: Canvas, cx: Float, cy: Float, w: Float, h: Float) {
        val anchorY = cy + h * 0.32f
        val pillW = 260f
        val pillH = 44f
        val rect = RectF(cx - pillW * 0.5f, anchorY - pillH * 0.5f, cx + pillW * 0.5f, anchorY + pillH * 0.5f)

        // Pulsing glow background
        val pulse = (sin(frameCount * 0.1f) * 0.2f + 0.8f).toFloat()
        paint.style = Paint.Style.FILL
        paint.color = Color.parseColor("#C01A237E")
        canvas.drawRoundRect(rect, 22f, 22f, paint)

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2.5f * pulse
        paint.color = Color.parseColor("#FF00E5FF")
        canvas.drawRoundRect(rect, 22f, 22f, paint)

        textPaint.textSize = 16f
        textPaint.color = Color.WHITE
        canvas.drawText("🖐️ LOOK AT PALM FOR APPS", cx, anchorY + 5f, textPaint)
    }

    private fun project3DToScreen(x: Float, y: Float, z: Float): Pair<Float, Float> {
        val absZ = if (Math.abs(z) > 1e-4f) Math.abs(z) else 0.5f
        val fovFactor = 0.55f * absZ
        val nx = (x / fovFactor + 0.5f).coerceIn(0f, 1f)
        val ny = (-y / (fovFactor * 0.75f) + 0.5f).coerceIn(0f, 1f)
        return Pair(nx, ny)
    }

    private fun drawHandTrackingVisuals(canvas: Canvas, cx: Float, cy: Float, w: Float, h: Float) {
        // 1. Two-Hand 3D Transformation Beam (Iron Man Gesture) - only when gesture visuals enabled
        if (isGestureVisualsEnabled && leftHandInfo.isTracked && rightHandInfo.isTracked && leftHandInfo.isPinching && rightHandInfo.isPinching) {
            val lpx = cx + (leftHandInfo.indexScreenX - 0.5f) * w
            val lpy = cy + (leftHandInfo.indexScreenY - 0.5f) * h
            val rpx = cx + (rightHandInfo.indexScreenX - 0.5f) * w
            val rpy = cy + (rightHandInfo.indexScreenY - 0.5f) * h

            // 3D dimension line connecting the two pinch points
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3.5f
            paint.color = Color.parseColor("#FFFF007F")
            canvas.drawLine(lpx, lpy, rpx, rpy, paint)

            paint.strokeWidth = 1.5f
            paint.color = Color.WHITE
            canvas.drawLine(lpx, lpy, rpx, rpy, paint)

            val midX = (lpx + rpx) * 0.5f
            val midY = (lpy + rpy) * 0.5f
            textPaint.textSize = 13f
            textPaint.color = Color.parseColor("#FFFF007F")
            canvas.drawText("⚡ 3D TWO-HAND TRANSFORM", midX, midY - 18f, textPaint)
        }

        // 2. Individual Tracking Dots for Thumb and Forefinger per Hand
        val hands = listOf(leftHandInfo, rightHandInfo)
        for (hand in hands) {
            if (!hand.isTracked) continue

            val isLeft = (hand === leftHandInfo)
            val handLabel = if (isLeft) "L" else "R"
            val accentColor = if (isLeft) Color.parseColor("#FF00E5FF") else Color.parseColor("#FFFF9100") // Electric Cyan (L) vs Vivid Amber (R)
            val badgeBgColor = Color.parseColor("#D00A0E17")

            val tpx = cx + (hand.thumbScreenX - 0.5f) * w
            val tpy = cy + (hand.thumbScreenY - 0.5f) * h
            val ipx = cx + (hand.indexScreenX - 0.5f) * w
            val ipy = cy + (hand.indexScreenY - 0.5f) * h

            val dist = hand.pinchDistanceMeters

            // When gesture visuals are disabled: minimally distracting functional dots
            if (!isGestureVisualsEnabled) {
                if (hand.isPinching || dist < 0.020f) {
                    val midPx = (tpx + ipx) * 0.5f
                    val midPy = (tpy + ipy) * 0.5f
                    paint.style = Paint.Style.FILL
                    paint.color = accentColor
                    canvas.drawCircle(midPx, midPy, 6f, paint)
                    paint.color = Color.WHITE
                    canvas.drawCircle(midPx, midPy, 2.5f, paint)
                } else {
                    paint.style = Paint.Style.FILL
                    paint.color = accentColor
                    canvas.drawCircle(ipx, ipy, 5f, paint)
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 1f
                    paint.color = Color.WHITE
                    canvas.drawCircle(ipx, ipy, 5f, paint)

                    paint.style = Paint.Style.FILL
                    paint.color = Color.WHITE
                    canvas.drawCircle(tpx, tpy, 4f, paint)
                }
                continue
            }

            if (hand.isPinching || dist < 0.020f) {
                // PINCHED: Dots magnetically fuse into a single glowing pinch reticle
                val midPx = (tpx + ipx) * 0.5f
                val midPy = (tpy + ipy) * 0.5f

                // Outer pulsing glow ring
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 2.5f
                paint.color = Color.WHITE
                canvas.drawCircle(midPx, midPy, 15f, paint)

                paint.style = Paint.Style.FILL
                paint.color = accentColor
                canvas.drawCircle(midPx, midPy, 9f, paint)

                paint.color = Color.WHITE
                canvas.drawCircle(midPx, midPy, 4f, paint)

                // L / R Badge above fused pinch reticle
                val badgeY = midPy - 26f
                paint.style = Paint.Style.FILL
                paint.color = badgeBgColor
                canvas.drawCircle(midPx, badgeY, 11f, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 2f
                paint.color = accentColor
                canvas.drawCircle(midPx, badgeY, 11f, paint)

                textPaint.textAlign = Paint.Align.CENTER
                textPaint.textSize = 12f
                textPaint.isFakeBoldText = true
                textPaint.color = Color.WHITE
                val textOffset = (textPaint.descent() + textPaint.ascent()) / 2f
                canvas.drawText(handLabel, midPx, badgeY - textOffset, textPaint)
            } else if (dist < 0.045f) {
                // PROXIMITY APPROACH: Magnetic attraction arc between thumb & forefinger
                val closeness = ((0.045f - dist) / 0.025f).coerceIn(0f, 1f)
                val alpha = (closeness * 220 + 35).toInt()

                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 2.5f * closeness + 1f
                val r = Color.red(accentColor)
                val g = Color.green(accentColor)
                val b = Color.blue(accentColor)
                paint.color = Color.argb(alpha, r, g, b)
                canvas.drawLine(tpx, tpy, ipx, ipy, paint)

                // Forefinger tip dot
                paint.style = Paint.Style.FILL
                paint.color = accentColor
                canvas.drawCircle(ipx, ipy, 7f, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1.5f
                paint.color = Color.WHITE
                canvas.drawCircle(ipx, ipy, 11f, paint)

                // L / R Badge above forefinger tip dot
                val fBadgeY = ipy - 22f
                paint.style = Paint.Style.FILL
                paint.color = badgeBgColor
                canvas.drawCircle(ipx, fBadgeY, 9.5f, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1.8f
                paint.color = accentColor
                canvas.drawCircle(ipx, fBadgeY, 9.5f, paint)

                textPaint.textAlign = Paint.Align.CENTER
                textPaint.textSize = 11f
                textPaint.isFakeBoldText = true
                textPaint.color = Color.WHITE
                val fTextOffset = (textPaint.descent() + textPaint.ascent()) / 2f
                canvas.drawText(handLabel, ipx, fBadgeY - fTextOffset, textPaint)

                // Thumb tip dot
                paint.style = Paint.Style.FILL
                paint.color = Color.WHITE
                canvas.drawCircle(tpx, tpy, 6f, paint)

                // Small L / R badge above thumb tip
                val tBadgeY = tpy - 16f
                paint.style = Paint.Style.FILL
                paint.color = badgeBgColor
                canvas.drawCircle(tpx, tBadgeY, 7.5f, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1.2f
                paint.color = Color.argb(180, 255, 255, 255)
                canvas.drawCircle(tpx, tBadgeY, 7.5f, paint)

                textPaint.textSize = 8.5f
                textPaint.isFakeBoldText = true
                textPaint.color = Color.WHITE
                val tTextOffset = (textPaint.descent() + textPaint.ascent()) / 2f
                canvas.drawText(handLabel, tpx, tBadgeY - tTextOffset, textPaint)
            } else {
                // OPEN HAND: Distinct tracking dots for thumb and forefinger
                // Forefinger tip dot (Precision aim dot)
                paint.style = Paint.Style.FILL
                paint.color = accentColor
                canvas.drawCircle(ipx, ipy, 6.5f, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1.5f
                paint.color = Color.argb(180, 255, 255, 255)
                canvas.drawCircle(ipx, ipy, 10f, paint)

                // L / R Badge above forefinger tip dot
                val fBadgeY = ipy - 20f
                paint.style = Paint.Style.FILL
                paint.color = badgeBgColor
                canvas.drawCircle(ipx, fBadgeY, 9.5f, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1.8f
                paint.color = accentColor
                canvas.drawCircle(ipx, fBadgeY, 9.5f, paint)

                textPaint.textAlign = Paint.Align.CENTER
                textPaint.textSize = 11f
                textPaint.isFakeBoldText = true
                textPaint.color = Color.WHITE
                val fTextOffset = (textPaint.descent() + textPaint.ascent()) / 2f
                canvas.drawText(handLabel, ipx, fBadgeY - fTextOffset, textPaint)

                // Thumb tip dot (Soft white anchor dot)
                paint.style = Paint.Style.FILL
                paint.color = Color.argb(200, 255, 255, 255)
                canvas.drawCircle(tpx, tpy, 5f, paint)

                // Small L / R badge above thumb tip
                val tBadgeY = tpy - 15f
                paint.style = Paint.Style.FILL
                paint.color = badgeBgColor
                canvas.drawCircle(tpx, tBadgeY, 7.5f, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1.2f
                paint.color = Color.argb(160, 255, 255, 255)
                canvas.drawCircle(tpx, tBadgeY, 7.5f, paint)

                textPaint.textSize = 8.5f
                textPaint.isFakeBoldText = true
                textPaint.color = Color.argb(220, 255, 255, 255)
                val tTextOffset = (textPaint.descent() + textPaint.ascent()) / 2f
                canvas.drawText(handLabel, tpx, tBadgeY - tTextOffset, textPaint)
            }

            // Subtle aiming reticle on workspace focal plane
            val apx = cx + (hand.aimScreenX - 0.5f) * w
            val apy = cy + (hand.aimScreenY - 0.5f) * h
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.5f
            val r = Color.red(accentColor)
            val g = Color.green(accentColor)
            val b = Color.blue(accentColor)
            paint.color = Color.argb(90, r, g, b)
            canvas.drawCircle(apx, apy, 8f, paint)
        }
    }

    private fun drawHudHeader(canvas: Canvas, ox: Float, oy: Float, w: Float, h: Float, eyeName: String) {
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.textSize = 15f
        textPaint.isFakeBoldText = false
        textPaint.color = Color.parseColor("#9000E5FF")
        val lStatus = if (leftHandInfo.isTracked) {
            when {
                leftHandInfo.isFist -> "L:✊"
                leftHandInfo.isPinching -> "L:🤏"
                else -> "L:🖐️"
            }
        } else "L:--"
        val rStatus = if (rightHandInfo.isTracked) {
            when {
                rightHandInfo.isFist -> "R:✊"
                rightHandInfo.isPinching -> "R:🤏"
                else -> "R:🖐️"
            }
        } else "R:--"
        val closeInfo = if (isWindowCloseConfirming) " • ⚠️ CLOSING ${(windowCloseProgress * 100).toInt()}%" else ""
        val grabInfo = if (leftGrabState.isGrabbingWindow || rightGrabState.isGrabbingWindow) " • ✊ 3D MOVE" else ""
        val handInfo = if (isHandsTracked) "🖐️ [$lStatus  $rStatus]" else "🖐️ OPTICAL TRACKING: ON"
        val pinchInfo = if (isPinching) " • 🤏 PINCH" else ""
        canvas.drawText("● SPATIAL XR DESKTOP [$eyeName] • $handInfo$pinchInfo$grabInfo$closeInfo", ox + 24f, oy + 32f, textPaint)

        textPaint.textAlign = Paint.Align.RIGHT
        textPaint.color = Color.parseColor("#70FFFFFF")
        canvas.drawText("VITURE LUMA ULTRA 6DOF • DISPLAY #6", ox + w - 24f, oy + 32f, textPaint)

        textPaint.textAlign = Paint.Align.CENTER
    }

    private fun updateHandTracking() {
        if (!NativeBridge.isNativeLoaded()) return

        val dotsMask = NativeBridge.nativeGetHandTrackingDots(leftDots, rightDots)
        val handMask = NativeBridge.nativeGetHandPointers(leftRay, rightRay)
        val pinchMask = NativeBridge.nativeGetPinchState()
        val pinchPosMask = NativeBridge.nativeGetPinchPositions(leftPinchPos, rightPinchPos)
        val fistMask = NativeBridge.nativeGetFistState()
        val openMask = NativeBridge.nativeGetOpenHandState()
        val handPosMask = NativeBridge.nativeGetHandPositions(leftHandPos, rightHandPos)
        isHandsTracked = (dotsMask != 0 || handMask != 0 || fistMask != 0 || openMask != 0)

        val now = System.currentTimeMillis()

        // Auto-close app drawer if open and no item selected after timeout (10-15s)
        if (isDockExpanded && (now - dockOpenTimestamp >= dockAutoCloseTimeoutMs)) {
            closeDock()
        }

        // 1. Debounced Look-at-Palm Gesture (Open/Close Apps Dock)
        // Requires holding palm facing eyes for at least 350ms continuously
        val leftPalm = (handMask and 1 != 0) && NativeBridge.nativeIsLookingAtPalm(true)
        val rightPalm = (handMask and 2 != 0) && NativeBridge.nativeIsLookingAtPalm(false)
        val isLookingAtPalmNow = leftPalm || rightPalm

        if (isLookingAtPalmNow) {
            if (palmLookStartTime == 0L) {
                palmLookStartTime = now
            } else if (now - palmLookStartTime >= 350L && now > palmLookCooldownUntil) {
                toggleDock()
                palmLookCooldownUntil = now + 1200L // 1.2s cooldown
                palmLookStartTime = 0L
            }
        } else {
            palmLookStartTime = 0L
        }

        // Update Left Hand Info
        val isLeftNowTracked = (dotsMask and 1 != 0)
        leftHandInfo.isTracked = isLeftNowTracked
        if (isLeftNowTracked) {
            val tx = leftDots[0]; val ty = leftDots[1]; val tz = leftDots[2]
            val ix = leftDots[3]; val iy = leftDots[4]; val iz = leftDots[5]
            val (rawTnx, rawTny) = project3DToScreen(tx, ty, tz)
            val (rawInx, rawIny) = project3DToScreen(ix, iy, iz)
            val dx = ix - tx; val dy = iy - ty; val dz = iz - tz
            val rawDist = Math.sqrt((dx * dx + dy * dy + dz * dz).toDouble()).toFloat()

            val rawAimX: Float
            val rawAimY: Float
            if (handMask and 1 != 0) {
                val ox = leftRay[0]; val oy = leftRay[1]; val oz = leftRay[2]
                val rdx = leftRay[3]; val rdy = leftRay[4]; val rdz = leftRay[5]
                val t = if (Math.abs(rdz) > 1e-4f) (-1.2f - oz) / rdz else 1.0f
                rawAimX = ((ox + rdx * t) / 0.70f + 0.5f).coerceIn(0f, 1f)
                rawAimY = (-(oy + rdy * t) / 0.50f + 0.5f).coerceIn(0f, 1f)
            } else {
                rawAimX = rawInx
                rawAimY = rawIny
            }

            if (!wasLeftTracked) {
                leftHandInfo.thumbScreenX = rawTnx
                leftHandInfo.thumbScreenY = rawTny
                leftHandInfo.indexScreenX = rawInx
                leftHandInfo.indexScreenY = rawIny
                leftHandInfo.aimScreenX = rawAimX
                leftHandInfo.aimScreenY = rawAimY
                leftHandInfo.pinchDistanceMeters = rawDist
                wasLeftTracked = true
            } else {
                leftHandInfo.thumbScreenX = smoothScreen(leftHandInfo.thumbScreenX, rawTnx)
                leftHandInfo.thumbScreenY = smoothScreen(leftHandInfo.thumbScreenY, rawTny)
                leftHandInfo.indexScreenX = smoothScreen(leftHandInfo.indexScreenX, rawInx)
                leftHandInfo.indexScreenY = smoothScreen(leftHandInfo.indexScreenY, rawIny)
                leftHandInfo.aimScreenX = smoothScreen(leftHandInfo.aimScreenX, rawAimX)
                leftHandInfo.aimScreenY = smoothScreen(leftHandInfo.aimScreenY, rawAimY)
                leftHandInfo.pinchDistanceMeters = leftHandInfo.pinchDistanceMeters * 0.70f + rawDist * 0.30f
            }
            leftHandInfo.isPinching = (leftDots[6] > 0.5f) || (pinchMask and 1 != 0)
            leftHandInfo.isOpen = (openMask and 1 != 0)
            leftHandInfo.isFist = (fistMask and 1 != 0)
        } else {
            leftHandInfo.isPinching = false
            leftHandInfo.isOpen = false
            leftHandInfo.isFist = false
            wasLeftTracked = false
        }

        // Update Right Hand Info
        val isRightNowTracked = (dotsMask and 2 != 0)
        rightHandInfo.isTracked = isRightNowTracked
        if (isRightNowTracked) {
            val tx = rightDots[0]; val ty = rightDots[1]; val tz = rightDots[2]
            val ix = rightDots[3]; val iy = rightDots[4]; val iz = rightDots[5]
            val (rawTnx, rawTny) = project3DToScreen(tx, ty, tz)
            val (rawInx, rawIny) = project3DToScreen(ix, iy, iz)
            val dx = ix - tx; val dy = iy - ty; val dz = iz - tz
            val rawDist = Math.sqrt((dx * dx + dy * dy + dz * dz).toDouble()).toFloat()

            val rawAimX: Float
            val rawAimY: Float
            if (handMask and 2 != 0) {
                val ox = rightRay[0]; val oy = rightRay[1]; val oz = rightRay[2]
                val rdx = rightRay[3]; val rdy = rightRay[4]; val rdz = rightRay[5]
                val t = if (Math.abs(rdz) > 1e-4f) (-1.2f - oz) / rdz else 1.0f
                rawAimX = ((ox + rdx * t) / 0.70f + 0.5f).coerceIn(0f, 1f)
                rawAimY = (-(oy + rdy * t) / 0.50f + 0.5f).coerceIn(0f, 1f)
            } else {
                rawAimX = rawInx
                rawAimY = rawIny
            }

            if (!wasRightTracked) {
                rightHandInfo.thumbScreenX = rawTnx
                rightHandInfo.thumbScreenY = rawTny
                rightHandInfo.indexScreenX = rawInx
                rightHandInfo.indexScreenY = rawIny
                rightHandInfo.aimScreenX = rawAimX
                rightHandInfo.aimScreenY = rawAimY
                rightHandInfo.pinchDistanceMeters = rawDist
                wasRightTracked = true
            } else {
                rightHandInfo.thumbScreenX = smoothScreen(rightHandInfo.thumbScreenX, rawTnx)
                rightHandInfo.thumbScreenY = smoothScreen(rightHandInfo.thumbScreenY, rawTny)
                rightHandInfo.indexScreenX = smoothScreen(rightHandInfo.indexScreenX, rawInx)
                rightHandInfo.indexScreenY = smoothScreen(rightHandInfo.indexScreenY, rawIny)
                rightHandInfo.aimScreenX = smoothScreen(rightHandInfo.aimScreenX, rawAimX)
                rightHandInfo.aimScreenY = smoothScreen(rightHandInfo.aimScreenY, rawAimY)
                rightHandInfo.pinchDistanceMeters = rightHandInfo.pinchDistanceMeters * 0.70f + rawDist * 0.30f
            }
            rightHandInfo.isPinching = (rightDots[6] > 0.5f) || (pinchMask and 2 != 0)
            rightHandInfo.isOpen = (openMask and 2 != 0)
            rightHandInfo.isFist = (fistMask and 2 != 0)
        } else {
            rightHandInfo.isPinching = false
            rightHandInfo.isOpen = false
            rightHandInfo.isFist = false
            wasRightTracked = false
        }

        // Interpolate 3D Pinch Positions at 60 FPS
        val leftPinchValid = (pinchPosMask and 1 != 0)
        if (leftPinchValid) {
            if (!wasLeftPinchValid) {
                smoothLeftPinchPos[0] = leftPinchPos[0]
                smoothLeftPinchPos[1] = leftPinchPos[1]
                smoothLeftPinchPos[2] = leftPinchPos[2]
                wasLeftPinchValid = true
            } else {
                smoothLeftPinchPos[0] = smoothMetric(smoothLeftPinchPos[0], leftPinchPos[0])
                smoothLeftPinchPos[1] = smoothMetric(smoothLeftPinchPos[1], leftPinchPos[1])
                smoothLeftPinchPos[2] = smoothMetric(smoothLeftPinchPos[2], leftPinchPos[2])
            }
        } else {
            wasLeftPinchValid = false
        }

        val rightPinchValid = (pinchPosMask and 2 != 0)
        if (rightPinchValid) {
            if (!wasRightPinchValid) {
                smoothRightPinchPos[0] = rightPinchPos[0]
                smoothRightPinchPos[1] = rightPinchPos[1]
                smoothRightPinchPos[2] = rightPinchPos[2]
                wasRightPinchValid = true
            } else {
                smoothRightPinchPos[0] = smoothMetric(smoothRightPinchPos[0], rightPinchPos[0])
                smoothRightPinchPos[1] = smoothMetric(smoothRightPinchPos[1], rightPinchPos[1])
                smoothRightPinchPos[2] = smoothMetric(smoothRightPinchPos[2], rightPinchPos[2])
            }
        } else {
            wasRightPinchValid = false
        }

        // Interpolate 3D Hand Positions at 60 FPS
        val leftHandValid = (handPosMask and 1 != 0)
        if (leftHandValid) {
            if (!wasLeftHandPosValid) {
                smoothLeftHandPos[0] = leftHandPos[0]
                smoothLeftHandPos[1] = leftHandPos[1]
                smoothLeftHandPos[2] = leftHandPos[2]
                wasLeftHandPosValid = true
            } else {
                smoothLeftHandPos[0] = smoothMetric(smoothLeftHandPos[0], leftHandPos[0])
                smoothLeftHandPos[1] = smoothMetric(smoothLeftHandPos[1], leftHandPos[1])
                smoothLeftHandPos[2] = smoothMetric(smoothLeftHandPos[2], leftHandPos[2])
            }
        } else {
            wasLeftHandPosValid = false
        }

        val rightHandValid = (handPosMask and 2 != 0)
        if (rightHandValid) {
            if (!wasRightHandPosValid) {
                smoothRightHandPos[0] = rightHandPos[0]
                smoothRightHandPos[1] = rightHandPos[1]
                smoothRightHandPos[2] = rightHandPos[2]
                wasRightHandPosValid = true
            } else {
                smoothRightHandPos[0] = smoothMetric(smoothRightHandPos[0], rightHandPos[0])
                smoothRightHandPos[1] = smoothMetric(smoothRightHandPos[1], rightHandPos[1])
                smoothRightHandPos[2] = smoothMetric(smoothRightHandPos[2], rightHandPos[2])
            }
        } else {
            wasRightHandPosValid = false
        }

        // 2. Fist Grab 3D Window Repositioning (either hand)
        // Transition from open hand over window to closed fist on same hand moves window in X, Y, Z without rotation
        processHandFistGrab(leftHandInfo, leftGrabState, rightGrabState, smoothLeftHandPos)
        processHandFistGrab(rightHandInfo, rightGrabState, leftGrabState, smoothRightHandPos)

        // 2.5 Two-Hand Clasp Window Close Mechanism
        processTwoHandClaspClose(System.currentTimeMillis())

        // 3. Two-Hand Corner Resize or Side Edge Rotation/Tilt
        val bothPinching = (leftHandInfo.isTracked && rightHandInfo.isTracked && leftHandInfo.isPinching && rightHandInfo.isPinching) ||
                ((pinchMask and 3) == 3 && wasLeftPinchValid && wasRightPinchValid)

        if (bothPinching) {
            val h1 = SpatialWindowManager.Vector3(smoothLeftPinchPos[0], smoothLeftPinchPos[1], smoothLeftPinchPos[2])
            val h2 = SpatialWindowManager.Vector3(smoothRightPinchPos[0], smoothRightPinchPos[1], smoothRightPinchPos[2])
            if (!twoHandTransformActive) {
                val midX = (h1.x + h2.x) * 0.5f
                val midY = (h1.y + h2.y) * 0.5f
                val midZ = (h1.z + h2.z) * 0.5f
                val targetWin = windowManager.findClosestWindow(midX, midY, midZ) ?: windowManager.getAllWindows().firstOrNull()
                if (targetWin != null) {
                    activeTwoHandWindowId = targetWin.windowId
                    twoHandTransformActive = true
                    windowManager.setFocusedWindow(activeTwoHandWindowId)
                    windowManager.startTwoHandGesture(activeTwoHandWindowId, h1, h2)
                    isPinching = true
                }
            } else {
                windowManager.updateTwoHandGesture(activeTwoHandWindowId, h1, h2)
                isPinching = true
            }
        } else {
            if (twoHandTransformActive) {
                windowManager.endTwoHandGesture(activeTwoHandWindowId)
                twoHandTransformActive = false
            }

            val isFistGrabbing = leftGrabState.isGrabbingWindow || rightGrabState.isGrabbingWindow
            if (isFistGrabbing) {
                // Window is being physically translated by fist; suppress pointer rays
                setPointer(0.5f, 0.5f, active = false, pinching = false)
                wasPinchingLastFrame = false
            } else {
                // 4. Single-Hand Pointer Ray & Interactions
                val primaryHand = if (rightHandInfo.isTracked) rightHandInfo else if (leftHandInfo.isTracked) leftHandInfo else null
                if (primaryHand != null) {
                    val isCurrentHandPinching = primaryHand.isPinching
                    // During pinch hold/manipulation, track direct index finger tip position to eliminate ray angular leverage
                    val normX = if (isCurrentHandPinching) primaryHand.indexScreenX else primaryHand.aimScreenX
                    val normY = if (isCurrentHandPinching) primaryHand.indexScreenY else primaryHand.aimScreenY

                    setPointer(normX, normY, active = true, pinching = isCurrentHandPinching)

                    val pinchDown = isCurrentHandPinching && !wasPinchingLastFrame
                    val pinchUp = !isCurrentHandPinching && wasPinchingLastFrame

                    handlePointerInteractions(normX, normY, pinchDown, isCurrentHandPinching, pinchUp)
                    wasPinchingLastFrame = isCurrentHandPinching
                } else {
                    wasPinchingLastFrame = false
                    isPointerActive = false
                    isPinching = false
                    hoveredWindowId = null
                    hoveredResizeCorner = null
                    if (singleHandResizeActive) {
                        singleHandResizeActive = false
                        activeResizeCorner = null
                    }
                }
            }
        }
    }

    data class WindowHitCandidate(
        val window: SpatialWindowManager.SpatialWindow,
        val localX: Float,
        val localY: Float,
        val worldHitX: Float,
        val worldHitY: Float,
        val worldHitZ: Float,
        val nearestCorner: SpatialWindowManager.ResizeCorner?,
        val isOverWindowBody: Boolean,
        val handleDistance: Float
    )

    private fun isScreenPointOverWindow(win: SpatialWindowManager.SpatialWindow, screenX: Float, screenY: Float): Boolean {
        val cx = currentViewportW * 0.5f
        val cy = currentViewportH * 0.5f
        val focal = currentViewportH * 0.95f
        val distZ = Math.abs(win.position.z).coerceAtLeast(0.4f)
        val winScreenX = cx + (win.position.x / distZ) * focal
        val winScreenY = cy - (win.position.y / distZ) * focal

        val deltaScreenX = screenX - winScreenX
        val deltaScreenY = screenY - winScreenY

        val localX = (deltaScreenX / focal) * distZ
        val localY = -(deltaScreenY / focal) * distZ

        val halfW = win.widthMeters * 0.5f
        val halfH = win.heightMeters * 0.5f
        return Math.abs(localX) <= (halfW + 0.05f) && Math.abs(localY) <= (halfH + 0.05f)
    }

    fun isScreenPointOverWindowTop(win: SpatialWindowManager.SpatialWindow, screenX: Float, screenY: Float): Boolean {
        val cx = currentViewportW * 0.5f
        val cy = currentViewportH * 0.5f
        val focal = currentViewportH * 0.95f
        val distZ = Math.abs(win.position.z).coerceAtLeast(0.4f)
        val winScreenX = cx + (win.position.x / distZ) * focal
        val winScreenY = cy - (win.position.y / distZ) * focal

        val deltaScreenX = screenX - winScreenX
        val deltaScreenY = screenY - winScreenY

        val localX = (deltaScreenX / focal) * distZ
        val localY = -(deltaScreenY / focal) * distZ

        return WindowInputInjector.isTopGrabBarHitWithSlack(
            localX, localY, win.widthMeters, win.heightMeters,
            barThicknessMeters = 0.16f,
            slackMeters = 0.20f
        )
    }

    fun findWindowUnderHand(handInfo: HandRenderInfo, smoothHandPos: FloatArray): SpatialWindowManager.SpatialWindow? {
        val cx = currentViewportW * 0.5f
        val cy = currentViewportH * 0.5f
        val aimScreenX = cx + (handInfo.aimScreenX - 0.5f) * currentViewportW
        val aimScreenY = cy + (handInfo.aimScreenY - 0.5f) * currentViewportH
        val (hnx, hny) = project3DToScreen(smoothHandPos[0], smoothHandPos[1], smoothHandPos[2])
        val handScreenX = cx + (hnx - 0.5f) * currentViewportW
        val handScreenY = cy + (hny - 0.5f) * currentViewportH

        val matchingWindows = windowManager.getAllWindows().filter { win ->
            isScreenPointOverWindowTop(win, aimScreenX, aimScreenY) ||
            isScreenPointOverWindowTop(win, handScreenX, handScreenY)
        }
        return matchingWindows.maxByOrNull { it.position.z }
    }

    fun isThumbFacingUserFallback(isLeft: Boolean): Boolean {
        return if (isLeft) thumbFacingMockLeft else thumbFacingMockRight
    }

    fun processTwoHandClaspClose(currentTime: Long = System.currentTimeMillis()) {
        val leftGrabbing = leftGrabState.isGrabbingWindow && leftGrabState.grabbedWindowId != null
        val rightGrabbing = rightGrabState.isGrabbingWindow && rightGrabState.grabbedWindowId != null

        // Must have exactly one hand grabbing a window
        if (!leftGrabbing && !rightGrabbing) {
            isWindowCloseConfirming = false
            windowCloseProgress = 0f
            windowCloseTargetWindowId = null
            windowCloseStartTimestamp = 0L
            return
        }

        val primaryIsLeft = leftGrabbing
        val activeGrabState = if (primaryIsLeft) leftGrabState else rightGrabState
        val targetWinId = activeGrabState.grabbedWindowId ?: return
        val primaryHand = if (primaryIsLeft) leftHandInfo else rightHandInfo
        val secondaryHand = if (primaryIsLeft) rightHandInfo else leftHandInfo
        val primaryPos = if (primaryIsLeft) smoothLeftHandPos else smoothRightHandPos
        val secondaryPos = if (primaryIsLeft) smoothRightHandPos else smoothLeftHandPos

        // Both hands must be tracked and in fists
        val bothTracked = primaryHand.isTracked && secondaryHand.isTracked
        val bothFists = primaryHand.isFist && secondaryHand.isFist

        val dx = primaryPos[0] - secondaryPos[0]
        val dy = primaryPos[1] - secondaryPos[1]
        val dz = primaryPos[2] - secondaryPos[2]
        val handDist = Math.sqrt((dx * dx + dy * dy + dz * dz).toDouble()).toFloat()
        val withinClaspDist = handDist <= WINDOW_CLASP_MAX_DISTANCE_METERS

        val thumbFacingViewpoint = if (NativeBridge.isNativeLoaded()) {
            NativeBridge.nativeIsThumbFacingViewpoint(primaryIsLeft)
        } else {
            isThumbFacingUserFallback(primaryIsLeft)
        }

        val isClaspValid = bothTracked && bothFists && withinClaspDist && thumbFacingViewpoint

        if (isClaspValid) {
            if (!isWindowCloseConfirming || windowCloseTargetWindowId != targetWinId) {
                isWindowCloseConfirming = true
                windowCloseTargetWindowId = targetWinId
                windowCloseStartTimestamp = currentTime
                windowCloseProgress = 0f
            } else {
                val elapsed = currentTime - windowCloseStartTimestamp
                windowCloseProgress = (elapsed.toFloat() / WINDOW_CLOSE_CONFIRM_DELAY_MS).coerceIn(0f, 1f)

                if (elapsed >= WINDOW_CLOSE_CONFIRM_DELAY_MS) {
                    // Gesture confirmed: close the window!
                    windowManager.removeWindow(targetWinId)
                    windowManager.endWindowGrabReposition(targetWinId)
                    activeGrabState.isGrabbingWindow = false
                    activeGrabState.grabbedWindowId = null
                    isWindowCloseConfirming = false
                    windowCloseProgress = 0f
                    windowCloseTargetWindowId = null
                    windowCloseStartTimestamp = 0L
                }
            }
        } else {
            if (isWindowCloseConfirming) {
                isWindowCloseConfirming = false
                windowCloseProgress = 0f
                windowCloseTargetWindowId = null
                windowCloseStartTimestamp = 0L
            }
        }
    }

    private fun processHandFistGrab(
        handInfo: HandRenderInfo,
        grabState: HandFistGrabState,
        otherGrabState: HandFistGrabState,
        smoothHandPos: FloatArray
    ) {
        if (!handInfo.isTracked) {
            if (grabState.isGrabbingWindow) {
                val winId = grabState.grabbedWindowId
                if (winId != null) {
                    windowManager.endWindowGrabReposition(winId)
                }
                grabState.isGrabbingWindow = false
                grabState.grabbedWindowId = null
            }
            grabState.wasOpenOverWindowId = null
            return
        }

        val currentHandPos3D = SpatialWindowManager.Vector3(
            smoothHandPos[0],
            smoothHandPos[1],
            smoothHandPos[2]
        )

        if (grabState.isGrabbingWindow) {
            val winId = grabState.grabbedWindowId
            val win = if (winId != null) windowManager.getWindow(winId) else null
            if (win == null || !handInfo.isFist) {
                // Fist opened or released: commit new window position
                if (winId != null) {
                    windowManager.endWindowGrabReposition(winId)
                }
                grabState.isGrabbingWindow = false
                grabState.grabbedWindowId = null
                grabState.wasOpenOverWindowId = if (handInfo.isOpen) {
                    findWindowUnderHand(handInfo, smoothHandPos)?.windowId
                } else null
            } else {
                // Window is grabbed: move window in X, Y, and Z dimensions without rotation
                val deltaX = currentHandPos3D.x - grabState.grabStartHandPos.x
                val deltaY = currentHandPos3D.y - grabState.grabStartHandPos.y
                val deltaZ = currentHandPos3D.z - grabState.grabStartHandPos.z

                val targetX = grabState.grabStartWindowPos.x + deltaX
                val targetY = grabState.grabStartWindowPos.y + deltaY
                val targetZ = (grabState.grabStartWindowPos.z + deltaZ).coerceIn(-4.0f, -0.4f)

                win.position = SpatialWindowManager.Vector3(
                    win.position.x * 0.15f + targetX * 0.85f,
                    win.position.y * 0.15f + targetY * 0.85f,
                    win.position.z * 0.15f + targetZ * 0.85f
                )
            }
        } else {
            // Hand not currently grabbing
            if (handInfo.isOpen) {
                // Arm grab target when open hand is over window
                val win = findWindowUnderHand(handInfo, smoothHandPos)
                grabState.wasOpenOverWindowId = win?.windowId
            } else if (handInfo.isFist) {
                // Only trigger grab when moving from open hand over window to closed fist on same hand
                val targetWinId = grabState.wasOpenOverWindowId
                if (targetWinId != null && !(otherGrabState.isGrabbingWindow && otherGrabState.grabbedWindowId == targetWinId)) {
                    val win = windowManager.getWindow(targetWinId)
                    if (win != null) {
                        grabState.isGrabbingWindow = true
                        grabState.grabbedWindowId = targetWinId
                        grabState.grabStartHandPos = currentHandPos3D
                        grabState.grabStartWindowPos = win.position
                        windowManager.setFocusedWindow(targetWinId)
                        windowManager.startWindowGrabReposition(targetWinId, currentHandPos3D)
                    }
                }
                grabState.wasOpenOverWindowId = null
            } else {
                val win = findWindowUnderHand(handInfo, smoothHandPos)
                if (win == null || win.windowId != grabState.wasOpenOverWindowId) {
                    grabState.wasOpenOverWindowId = null
                }
            }
        }
    }

    private fun findBestWindowCandidate(screenX: Float, screenY: Float): WindowHitCandidate? {
        val cx = currentViewportW * 0.5f
        val cy = currentViewportH * 0.5f
        val focal = currentViewportH * 0.95f

        val candidates = mutableListOf<WindowHitCandidate>()

        for (win in windowManager.getAllWindows()) {
            val distZ = Math.abs(win.position.z).coerceAtLeast(0.4f)
            val winScreenX = cx + (win.position.x / distZ) * focal
            val winScreenY = cy - (win.position.y / distZ) * focal

            val deltaScreenX = screenX - winScreenX
            val deltaScreenY = screenY - winScreenY

            val localX = (deltaScreenX / focal) * distZ
            val localY = -(deltaScreenY / focal) * distZ
            val worldHitX = win.position.x + localX
            val worldHitY = win.position.y + localY
            val worldHitZ = win.position.z

            val nearestCorner = WindowInputInjector.getNearestResizeCorner(
                localX, localY, win.widthMeters, win.heightMeters,
                toleranceMeters = 0.24f
            ) ?: WindowInputInjector.getNearestEdgeResizeCorner(
                localX, localY, win.widthMeters, win.heightMeters,
                edgeSlackMeters = 0.20f
            )

            val halfW = win.widthMeters * 0.5f
            val halfH = win.heightMeters * 0.5f
            val isOverWindowBody = Math.abs(localX) <= (halfW + 0.05f) && Math.abs(localY) <= (halfH + 0.05f)

            var handleDist = Float.MAX_VALUE
            if (nearestCorner != null) {
                val cornerPos = when (nearestCorner) {
                    SpatialWindowManager.ResizeCorner.TOP_RIGHT -> Pair(halfW, halfH)
                    SpatialWindowManager.ResizeCorner.TOP_LEFT -> Pair(-halfW, halfH)
                    SpatialWindowManager.ResizeCorner.BOTTOM_RIGHT -> Pair(halfW, -halfH)
                    SpatialWindowManager.ResizeCorner.BOTTOM_LEFT -> Pair(-halfW, -halfH)
                }
                val dx = localX - cornerPos.first
                val dy = localY - cornerPos.second
                handleDist = kotlin.math.sqrt(dx * dx + dy * dy)
            }

            if (nearestCorner != null || isOverWindowBody) {
                candidates.add(
                    WindowHitCandidate(
                        window = win,
                        localX = localX,
                        localY = localY,
                        worldHitX = worldHitX,
                        worldHitY = worldHitY,
                        worldHitZ = worldHitZ,
                        nearestCorner = nearestCorner,
                        isOverWindowBody = isOverWindowBody,
                        handleDistance = handleDist
                    )
                )
            }
        }

        if (candidates.isEmpty()) return null

        val handleCandidates = candidates.filter { it.nearestCorner != null }
        if (handleCandidates.isNotEmpty()) {
            return handleCandidates.minWithOrNull(
                compareBy<WindowHitCandidate> { it.handleDistance }
                    .thenByDescending { it.window.position.z }
            )
        }

        return candidates.maxByOrNull { it.window.position.z }
    }

    private fun handlePointerInteractions(
        nx: Float, ny: Float,
        pinchDown: Boolean, isPinching: Boolean, pinchUp: Boolean
    ) {
        val cx = currentViewportW * 0.5f
        val cy = currentViewportH * 0.5f
        val focal = currentViewportH * 0.95f
        val screenX = cx + (nx - 0.5f) * currentViewportW
        val screenY = cy + (ny - 0.5f) * currentViewportH

        // 1. Ongoing single-hand window corner resize (smooth 1:1 scaling from grab anchor)
        if (singleHandResizeActive) {
            val win = windowManager.getWindow(singleHandResizeWindowId)
            if (win != null) {
                val distZ = Math.abs(win.position.z).coerceAtLeast(0.4f)
                val deltaScreenX = screenX - grabStartScreenX
                val deltaScreenY = screenY - grabStartScreenY
                val deltaMetersX = (deltaScreenX / focal) * distZ
                val deltaMetersY = -(deltaScreenY / focal) * distZ

                val corner = activeResizeCorner ?: SpatialWindowManager.ResizeCorner.BOTTOM_RIGHT
                var newW = grabStartWindowWidth
                var newH = grabStartWindowHeight

                when (corner) {
                    SpatialWindowManager.ResizeCorner.BOTTOM_RIGHT -> {
                        newW += deltaMetersX
                        newH -= deltaMetersY
                    }
                    SpatialWindowManager.ResizeCorner.BOTTOM_LEFT -> {
                        newW -= deltaMetersX
                        newH -= deltaMetersY
                    }
                    SpatialWindowManager.ResizeCorner.TOP_RIGHT -> {
                        newW += deltaMetersX
                        newH += deltaMetersY
                    }
                    SpatialWindowManager.ResizeCorner.TOP_LEFT -> {
                        newW -= deltaMetersX
                        newH += deltaMetersY
                    }
                }
                if (isPinching) {
                    val targetW = newW.coerceIn(0.40f, 3.0f)
                    val targetH = newH.coerceIn(0.25f, 2.0f)
                    win.widthMeters = win.widthMeters * 0.18f + targetW * 0.82f
                    win.heightMeters = win.heightMeters * 0.18f + targetH * 0.82f
                }
            }
            if (pinchUp) {
                singleHandResizeActive = false
                activeResizeCorner = null
            }
            return
        }

        // 2. Find closest window handle or window body near pointer
        val candidate = findBestWindowCandidate(screenX, screenY)

        if (candidate != null && candidate.nearestCorner != null) {
            hoveredWindowId = candidate.window.windowId
            hoveredResizeCorner = candidate.nearestCorner
        } else {
            hoveredWindowId = candidate?.window?.windowId
            hoveredResizeCorner = null
        }

        if (candidate != null) {
            if (pinchDown) {
                if (candidate.nearestCorner != null) {
                    singleHandResizeActive = true
                    singleHandResizeWindowId = candidate.window.windowId
                    activeResizeCorner = candidate.nearestCorner
                    grabStartScreenX = screenX
                    grabStartScreenY = screenY
                    grabStartWindowWidth = candidate.window.widthMeters
                    grabStartWindowHeight = candidate.window.heightMeters
                    windowManager.setFocusedWindow(candidate.window.windowId)
                    return
                } else if (candidate.isOverWindowBody) {
                    windowManager.setFocusedWindow(candidate.window.windowId)
                    return
                }
            } else {
                // Hovering over window handles or body: consume event so background dock is never hit!
                return
            }
        }

        // 4. App Dock / Wrist Anchor Interaction (ONLY when pointer is NOT over any window)
        val dockW = (currentViewportW * 0.75f).coerceAtMost(700f)
        val dockY = cy + currentViewportH * 0.28f
        val dockRect = RectF(cx - dockW * 0.5f, dockY - 45f, cx + dockW * 0.5f, dockY + 55f)

        if (isDockExpanded) {
            if (dockRect.contains(screenX, screenY)) {
                resetDockTimeout()
                if (pinchDown) {
                    val dockItems = launcherRepository.computeCurvedDockLayout()
                    if (dockItems.isNotEmpty()) {
                        val maxIcons = dockItems.size.coerceAtMost(7)
                        val iconIdx = ((screenX - dockRect.left) / dockRect.width() * maxIcons).toInt().coerceIn(0, maxIcons - 1)
                        val selected = dockItems.getOrNull(iconIdx)
                        if (selected != null) {
                            val nextId = windowManager.allocateWindowId()
                            val offsetX = if (nextId % 2 == 0) 0.35f else -0.35f
                            windowManager.createWindow(
                                windowId = nextId,
                                packageName = selected.appItem.packageName,
                                displaySessionId = 100 + nextId,
                                widthMeters = 0.90f,
                                heightMeters = 0.55f
                            ).apply {
                                position = SpatialWindowManager.Vector3(offsetX, 0.1f, -1.25f)
                            }
                            closeDock()
                            return
                        }
                    }
                }
            }
        } else {
            // Wrist dock anchor tap
            val anchorY = cy + currentViewportH * 0.32f
            val pillW = 260f
            val pillH = 44f
            val anchorRect = RectF(cx - pillW * 0.5f, anchorY - pillH * 0.5f, cx + pillW * 0.5f, anchorY + pillH * 0.5f)
            if (anchorRect.contains(screenX, screenY) && pinchDown) {
                toggleDock()
                return
            }
        }
    }
}
