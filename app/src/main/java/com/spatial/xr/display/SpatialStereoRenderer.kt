package com.spatial.xr.display

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import android.view.SurfaceHolder
import com.spatial.xr.bridge.NativeBridge
import com.spatial.xr.debug.SpatialTelemetry
import com.spatial.xr.spatial.PoseMode
import com.spatial.xr.spatial.SpatialCamera
import com.spatial.xr.tracking.HandSnapshot
import com.spatial.xr.tracking.TrackedHandsFrame
import com.spatial.xr.util.Clock
import com.spatial.xr.util.SystemClockImpl
import com.spatial.xr.window.AppLauncherRepository
import com.spatial.xr.window.InteractiveTestCanvasSurface
import com.spatial.xr.window.SpatialInteractionEngine
import com.spatial.xr.window.SpatialWindowManager
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.sin

/**
 * Thin 60 FPS stereo/2D view renderer over [SpatialCamera] and [SpatialInteractionEngine].
 * All gesture arbitration, hit-testing, and window transforms live in pure-Kotlin testable classes.
 */
class SpatialStereoRenderer(
    private val context: Context? = null,
    private val surfaceHolder: SurfaceHolder,
    private val windowManager: SpatialWindowManager,
    private val launcherRepository: AppLauncherRepository = AppLauncherRepository(),
    private val telemetry: SpatialTelemetry? = null,
    private val clock: Clock = SystemClockImpl
) : Thread("SpatialStereoRenderer") {

    val camera = SpatialCamera()
    val interactionEngine = SpatialInteractionEngine(windowManager, launcherRepository, clock)

    @Volatile private var isRunning = true
    @Volatile var isStereoSideBySide = true
    @Volatile var isBackgroundVisible: Boolean = true
    @Volatile var isGestureVisualsEnabled: Boolean = true
    @Volatile var isPreviewEnabled: Boolean = false
    @Volatile var poseMode: PoseMode = PoseMode.HEAD_LOCKED
    @Volatile var onPreviewFrameListener: ((Bitmap) -> Unit)? = null
    @Volatile var cameraDiagnosticsProvider: (() -> Triple<Float, Float, Float>)? = null

    // Manual touchpad pointer override (when user drags phone trackpad)
    @Volatile var pointerX: Float = 0.5f
    @Volatile var pointerY: Float = 0.5f
    @Volatile var isPointerActive: Boolean = false
    @Volatile var isPinching: Boolean = false
    @Volatile var isHandsTracked: Boolean = false

    val isDockExpanded: Boolean
        get() = interactionEngine.isDockExpanded

    private val nativeSnapshotBuf = FloatArray(TrackedHandsFrame.SNAPSHOT_FLOAT_COUNT)
    private val nativePoseBuf = FloatArray(7)
    private var lastPoseStepMs: Long = 0L
    @Volatile private var latestHands: TrackedHandsFrame = TrackedHandsFrame()
    @Volatile private var latestInteraction: SpatialInteractionEngine.InteractionSnapshot =
        SpatialInteractionEngine.InteractionSnapshot(
            activeGesture = "NONE",
            isDockExpanded = false,
            dockRemainingFraction = 0f,
            palmLookProgress = 0f,
            leftGrabbedWindowId = null,
            rightGrabbedWindowId = null,
            leftArmedWindowId = null,
            rightArmedWindowId = null,
            isWindowCloseConfirming = false,
            windowCloseProgress = 0f,
            windowCloseTargetWindowId = null,
            twoHandActiveWindowId = null,
            twoHandGestureType = null,
            pointerNormX = 0.5f,
            pointerNormY = 0.5f,
            isPointerActive = false,
            isPinching = false,
            hoveredWindowId = null,
            interiorEvent = null
        )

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
    @Volatile private var measuredRenderFps: Float = 0f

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

    fun openDock() = interactionEngine.openDock()
    fun closeDock() = interactionEngine.closeDock()
    fun toggleDock() = interactionEngine.toggleDock()
    fun resetDockTimeout() = interactionEngine.resetDockTimeout()
    fun resetInteractionState() = interactionEngine.resetState()

    fun recenterWindowsInFrontOfCamera() {
        if (poseMode == PoseMode.HEAD_LOCKED) {
            camera.resetHeadPose()
        }
        windowManager.recenterWindowsInFrontOfHead(camera.headPosition, camera.headOrientation)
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
        val hands = latestHands
        val interaction = latestInteraction
        val (camFps, mpMs, stereoPct) = cameraDiagnosticsProvider?.invoke() ?: Triple(0f, 0f, 0f)
        return sink.emit(
            SpatialTelemetry.FrameTelemetry(
                renderFps = measuredRenderFps,
                cameraFps = camFps,
                mpLatencyMs = mpMs,
                stereoHitPct = stereoPct,
                activeGesture = interaction.activeGesture,
                isDockExpanded = interaction.isDockExpanded,
                isArMode = !isBackgroundVisible,
                isGestureVisualsEnabled = isGestureVisualsEnabled,
                isStereoSbs = isStereoSideBySide,
                poseMode = poseMode.name,
                headPosition = camera.headPosition,
                headOrientation = camera.headOrientation,
                leftHand = SpatialTelemetry.HandTelemetry(
                    tracked = hands.left.isTracked,
                    pinching = hands.left.isPinching,
                    fist = hands.left.isFist,
                    open = hands.left.isOpen,
                    x = hands.left.palmCenter.x,
                    y = hands.left.palmCenter.y,
                    z = hands.left.palmCenter.z,
                    pinchDistMeters = hands.left.pinchDistanceMeters
                ),
                rightHand = SpatialTelemetry.HandTelemetry(
                    tracked = hands.right.isTracked,
                    pinching = hands.right.isPinching,
                    fist = hands.right.isFist,
                    open = hands.right.isOpen,
                    x = hands.right.palmCenter.x,
                    y = hands.right.palmCenter.y,
                    z = hands.right.palmCenter.z,
                    pinchDistMeters = hands.right.pinchDistanceMeters
                ),
                windows = windowManager.getAllWindows(),
                focusedWindowId = windowManager.getFocusedWindow()?.windowId
            ),
            force = force
        )
    }

    override fun run() {
        if (launcherRepository.getApps().isEmpty()) {
            launcherRepository.loadLaunchableApps()
        }

        if (windowManager.getAllWindows().isEmpty()) {
            val id = windowManager.allocateWindowId()
            windowManager.createWindow(
                windowId = id,
                packageName = "com.spatial.xr.desktop",
                displaySessionId = 100 + id,
                widthMeters = 1.0f,
                heightMeters = 0.6f
            ).apply {
                position = SpatialWindowManager.Vector3(0f, 0.05f, -1.2f)
            }
        }

        while (isRunning) {
            stepTrackingAndInteractions()

            val canvas = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    surfaceHolder.lockHardwareCanvas()
                } else {
                    surfaceHolder.lockCanvas()
                }
            } catch (_: Exception) {
                null
            }

            if (canvas != null) {
                try {
                    renderSpatialScene(canvas)
                    frameCount++
                    fpsWindowFrames++
                    val nowMs = clock.nowMs()
                    if (fpsWindowStartMs == 0L) {
                        fpsWindowStartMs = nowMs
                    } else if (nowMs - fpsWindowStartMs >= 500L) {
                        measuredRenderFps = fpsWindowFrames * 1000f / (nowMs - fpsWindowStartMs).toFloat()
                        fpsWindowStartMs = nowMs
                        fpsWindowFrames = 0
                    }
                    handlePreviewAndCapture()
                    emitTelemetrySnapshot(force = false)
                } catch (_: Exception) {
                    // Suppress render exceptions during surface reconfiguration
                } finally {
                    try {
                        surfaceHolder.unlockCanvasAndPost(canvas)
                    } catch (_: Exception) {}
                }
            }

            try {
                sleep(16) // ~60 FPS
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun stepTrackingAndInteractions() {
        val now = clock.nowMs()
        val dtSec = if (lastPoseStepMs == 0L) 0.016f else ((now - lastPoseStepMs) / 1000f).coerceIn(0.001f, 0.05f)
        lastPoseStepMs = now

        when (poseMode) {
            PoseMode.HEAD_LOCKED -> camera.resetHeadPose()
            PoseMode.WORLD_LOCKED, PoseMode.FLOATING -> {
                if (NativeBridge.isNativeLoaded() && NativeBridge.nativeGetLatestPose(nativePoseBuf)) {
                    camera.applyCarinaPose(nativePoseBuf)
                }
                if (poseMode == PoseMode.FLOATING) {
                    windowManager.updateFollowerWindows(
                        camera.headPosition,
                        camera.headOrientation,
                        dtSec,
                        followAllWindows = true
                    )
                }
            }
        }

        if (!NativeBridge.isNativeLoaded()) return

        val flags = NativeBridge.nativeGetHandSnapshot(nativeSnapshotBuf)
        val hands = TrackedHandsFrame.fromNativeBuffer(now, flags, nativeSnapshotBuf)
        latestHands = hands
        isHandsTracked = hands.anyTracked

        val interaction = interactionEngine.step(hands, camera)
        latestInteraction = interaction
        if (interaction.isPointerActive) {
            pointerX = interaction.pointerNormX
            pointerY = interaction.pointerNormY
            isPointerActive = true
            isPinching = interaction.isPinching
        } else if (hands.anyTracked) {
            isPointerActive = false
            isPinching = interaction.isPinching
        }
    }

    private fun renderSpatialScene(canvas: Canvas) {
        val totalW = canvas.width
        val totalH = canvas.height
        if (totalW <= 0 || totalH <= 0) return

        canvas.drawColor(if (isBackgroundVisible) Color.parseColor("#080B18") else Color.BLACK)

        if (isStereoSideBySide) {
            val eyeW = totalW / 2
            val eyeH = totalH
            camera.viewportWidth = eyeW.toFloat()
            camera.viewportHeight = eyeH.toFloat()

            canvas.save()
            canvas.clipRect(0, 0, eyeW, eyeH)
            renderEyeView(canvas, 0f, 0f, eyeW.toFloat(), eyeH.toFloat(), ipdOffset = -10f, eyeName = "LEFT EYE")
            canvas.restore()

            canvas.save()
            canvas.translate(eyeW.toFloat(), 0f)
            canvas.clipRect(0, 0, eyeW, eyeH)
            renderEyeView(canvas, 0f, 0f, eyeW.toFloat(), eyeH.toFloat(), ipdOffset = 10f, eyeName = "RIGHT EYE")
            canvas.restore()

            if (isBackgroundVisible) {
                paint.style = Paint.Style.STROKE
                paint.color = Color.parseColor("#30FFFFFF")
                paint.strokeWidth = 2f
                canvas.drawLine(eyeW.toFloat(), 0f, eyeW.toFloat(), eyeH.toFloat(), paint)
            }
        } else {
            camera.viewportWidth = totalW.toFloat()
            camera.viewportHeight = totalH.toFloat()
            renderEyeView(canvas, 0f, 0f, totalW.toFloat(), totalH.toFloat(), ipdOffset = 0f, eyeName = "2D OVERVIEW")
        }
    }

    private fun render2DOverviewToCanvas(canvas: Canvas, eyeLabel: String) {
        val w = canvas.width.toFloat()
        val h = canvas.height.toFloat()
        if (w <= 0f || h <= 0f) return
        val savedW = camera.viewportWidth
        val savedH = camera.viewportHeight
        camera.viewportWidth = w
        camera.viewportHeight = h
        try {
            canvas.drawColor(if (isBackgroundVisible) Color.parseColor("#080B18") else Color.BLACK)
            renderEyeView(canvas, 0f, 0f, w, h, ipdOffset = 0f, eyeName = eyeLabel)
        } finally {
            camera.viewportWidth = savedW
            camera.viewportHeight = savedH
        }
    }

    private fun handlePreviewAndCapture() {
        val now = clock.nowMs()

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
            telemetry?.emitEvent("frame_captured", mapOf("ok" to ok, "path" to captureReq.outputPath))
            captureReq.onSaved?.invoke(ok, captureReq.outputPath)
        }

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
            } catch (_: Exception) {}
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

        if (isBackgroundVisible) {
            drawPerspectiveFloor(canvas, cx, cy, w, h)
            drawCenterReticle(canvas, cx, cy)
        }

        drawSpatialWindows(canvas, cx, cy, ipdOffset)

        if (latestInteraction.isDockExpanded || windowManager.isWristDockVisible()) {
            drawCurvedAppDock(canvas, cx, cy, w, h)
        } else if (isBackgroundVisible) {
            drawWristDockAnchor(canvas, cx, cy, h)
        }

        if (latestHands.anyTracked || isPointerActive) {
            drawHandTrackingVisuals(canvas, cx, cy, ipdOffset)
        }

        if (isBackgroundVisible) {
            drawHudHeader(canvas, ox, oy, w, eyeName)
        }
    }

    private fun drawPerspectiveFloor(canvas: Canvas, cx: Float, cy: Float, w: Float, h: Float) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.5f
        paint.color = Color.parseColor("#1A00E5FF")

        val horizonY = cy + h * 0.12f
        val bottomY = h
        val numLines = 14
        for (i in -numLines..numLines) {
            val bottomX = cx + (i * w / (numLines * 0.9f))
            canvas.drawLine(cx, horizonY, bottomX, bottomY, paint)
        }
        for (i in 1..8) {
            val progress = i.toFloat() / 8f
            val y = horizonY + (bottomY - horizonY) * (progress * progress)
            paint.alpha = (progress * 60).toInt()
            canvas.drawLine(0f, y, w, y, paint)
        }
        paint.strokeWidth = 2f
        paint.color = Color.parseColor("#4000E5FF")
        canvas.drawLine(0f, horizonY, w, horizonY, paint)
    }

    private fun drawCenterReticle(canvas: Canvas, cx: Float, cy: Float) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2f
        paint.color = Color.parseColor("#6000E5FF")
        canvas.drawCircle(cx, cy, 14f, paint)
        canvas.drawLine(cx - 24f, cy, cx - 16f, cy, paint)
        canvas.drawLine(cx + 16f, cy, cx + 24f, cy, paint)
        canvas.drawLine(cx, cy - 24f, cx, cy - 16f, paint)
        canvas.drawLine(cx, cy + 16f, cx, cy + 24f, paint)
        paint.style = Paint.Style.FILL
        canvas.drawCircle(cx, cy, 3f, paint)
    }

    private fun drawSpatialWindows(canvas: Canvas, cx: Float, cy: Float, ipdOffset: Float) {
        val interaction = latestInteraction
        // Sort back-to-front in camera view space so painter's order remains accurate during 6DoF head turns
        val sortedWindows = windowManager.getAllWindows().sortedBy { camera.worldToView(it.position).z }

        for (win in sortedWindows) {
            // Cull windows behind the user's head in 6DoF modes to prevent inverted ghost projection
            if (!camera.isWorldPointInFront(win.position, nearPlaneMeters = 0.15f)) continue

            val isWinFistGrabbed = (interaction.leftGrabbedWindowId == win.windowId) ||
                (interaction.rightGrabbedWindowId == win.windowId)
            val isWinArmed = (interaction.leftArmedWindowId == win.windowId) ||
                (interaction.rightArmedWindowId == win.windowId)
            val isWinTwoHand = (interaction.twoHandActiveWindowId == win.windowId)
            val isWinClosing = interaction.isWindowCloseConfirming && interaction.windowCloseTargetWindowId == win.windowId

            // Visually crumple/shrink the window quad inward during two-hand paper-scrunch close
            val crumpleScale = if (isWinClosing) (1.0f - 0.52f * interaction.windowCloseProgress).coerceIn(0.45f, 1.0f) else 1.0f
            val hw = win.widthMeters * 0.5f * crumpleScale
            val hh = win.heightMeters * 0.5f * crumpleScale

            val wTL = win.position + camera.rotateVector(SpatialWindowManager.Vector3(-hw, hh, 0f), win.orientation)
            val wTR = win.position + camera.rotateVector(SpatialWindowManager.Vector3(hw, hh, 0f), win.orientation)
            val wBR = win.position + camera.rotateVector(SpatialWindowManager.Vector3(hw, -hh, 0f), win.orientation)
            val wBL = win.position + camera.rotateVector(SpatialWindowManager.Vector3(-hw, -hh, 0f), win.orientation)

            if (!camera.isWorldPointInFront(wTL, 0.05f) ||
                !camera.isWorldPointInFront(wTR, 0.05f) ||
                !camera.isWorldPointInFront(wBR, 0.05f) ||
                !camera.isWorldPointInFront(wBL, 0.05f)
            ) continue

            val pTL = camera.projectWorldToEye(wTL, cx, cy, ipdOffset)
            val pTR = camera.projectWorldToEye(wTR, cx, cy, ipdOffset)
            val pBR = camera.projectWorldToEye(wBR, cx, cy, ipdOffset)
            val pBL = camera.projectWorldToEye(wBL, cx, cy, ipdOffset)

            val winCx = (pTL.first + pTR.first + pBR.first + pBL.first) * 0.25f
            val winCy = (pTL.second + pTR.second + pBR.second + pBL.second) * 0.25f
            val distZ = abs(camera.worldToView(win.position).z).coerceAtLeast(0.4f)

            val windowPath = Path().apply {
                moveTo(pTL.first, pTL.second)
                lineTo(pTR.first, pTR.second)
                lineTo(pBR.first, pBR.second)
                lineTo(pBL.first, pBL.second)
                close()
            }

            paint.style = Paint.Style.FILL
            paint.color = if (isWinClosing) Color.parseColor("#E02A1218") else Color.parseColor("#E0151828")
            canvas.drawPath(windowPath, paint)

            paint.style = Paint.Style.STROKE
            when {
                isWinClosing -> {
                    paint.strokeWidth = 5.0f
                    paint.color = Color.parseColor("#FFFF3B30")
                }
                isWinFistGrabbed -> {
                    paint.strokeWidth = 4.5f
                    paint.color = Color.parseColor("#FF00FFFF")
                }
                isWinTwoHand -> {
                    paint.strokeWidth = 4.5f
                    paint.color = Color.parseColor("#FFFF007F")
                }
                isWinArmed -> {
                    paint.strokeWidth = 3.5f
                    paint.color = Color.parseColor("#FF00E5FF")
                }
                else -> {
                    paint.strokeWidth = 2.5f
                    paint.color = Color.parseColor("#9000E5FF")
                }
            }
            canvas.drawPath(windowPath, paint)

            // Crumple / scrunch progress ring & inward chevrons at center of window
            if (isWinClosing) {
                val arcRadius = 32f
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 5.0f
                paint.color = Color.parseColor("#80FF3B30")
                canvas.drawCircle(winCx, winCy, arcRadius, paint)
                paint.color = Color.parseColor("#FFFF3B30")
                val oval = RectF(winCx - arcRadius, winCy - arcRadius, winCx + arcRadius, winCy + arcRadius)
                canvas.drawArc(oval, -90f, interaction.windowCloseProgress * 360f, false, paint)

                textPaint.textAlign = Paint.Align.CENTER
                textPaint.textSize = 18f
                textPaint.color = Color.parseColor("#FFFF5252")
                canvas.drawText("»  CRUMPLE ${(interaction.windowCloseProgress * 100).toInt()}%  «", winCx, winCy - arcRadius - 12f, textPaint)
            }

            // Two-hand gesture scaffolding & top-edge grab indicator (only when gesture visuals enabled)
            if (isGestureVisualsEnabled) {
                // Visual top-edge grab zone indicator along top border
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = if (isWinArmed || isWinFistGrabbed) 6.5f else 3.0f
                paint.color = when {
                    isWinFistGrabbed -> Color.parseColor("#FF00FFFF")
                    isWinArmed -> Color.parseColor("#FF00E5FF")
                    else -> Color.parseColor("#6000E5FF")
                }
                canvas.drawLine(pTL.first, pTL.second, pTR.first, pTR.second, paint)
                if (isWinArmed || isWinFistGrabbed) {
                    val topMidX = (pTL.first + pTR.first) * 0.5f
                    val topMidY = (pTL.second + pTR.second) * 0.5f - 14f
                    textPaint.textAlign = Paint.Align.CENTER
                    textPaint.textSize = 13f
                    textPaint.color = Color.parseColor("#FF00FFFF")
                    canvas.drawText(
                        if (isWinFistGrabbed) "✊ MOVING" else "🔓 TOP GRAB READY (CLOSE FIST)",
                        topMidX,
                        topMidY,
                        textPaint
                    )
                }

                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1.5f
                paint.color = Color.parseColor("#70FF007F")
                paint.pathEffect = DashPathEffect(floatArrayOf(10f, 10f), 0f)
                canvas.drawLine(pTL.first, pTL.second, pBR.first, pBR.second, paint)
                paint.pathEffect = null

                for (pt in listOf(pTL, pTR, pBR, pBL)) {
                    paint.style = Paint.Style.FILL
                    paint.color = Color.parseColor("#C0FF007F")
                    canvas.drawCircle(pt.first, pt.second, 7f, paint)
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 1.5f
                    paint.color = Color.WHITE
                    canvas.drawCircle(pt.first, pt.second, 7f, paint)
                }
            }

            textPaint.textAlign = Paint.Align.CENTER
            textPaint.textSize = 20f
            textPaint.color = Color.parseColor("#FF00E5FF")
            val headerPt = bilinearQuadPoint(pTL, pTR, pBR, pBL, 0.5f, 0.12f)
            canvas.drawText(
                "SPATIAL WINDOW [#${win.windowId}] • ${String.format("%.2f", win.widthMeters)}×${String.format("%.2f", win.heightMeters)}m • ${String.format("%.2f", distZ)}m",
                headerPt.first,
                headerPt.second,
                textPaint
            )

            // Render interactive test content surface (2x2 clickable buttons + live pinch-drag ink trail)
            val testSurface = win.contentSurface as? InteractiveTestCanvasSurface
            if (testSurface != null) {
                drawInteractiveSurfaceContent(canvas, testSurface, pTL, pTR, pBR, pBL)
            }
        }
    }

    private fun bilinearQuadPoint(
        pTL: Pair<Float, Float>,
        pTR: Pair<Float, Float>,
        pBR: Pair<Float, Float>,
        pBL: Pair<Float, Float>,
        u: Float,
        v: Float
    ): Pair<Float, Float> {
        val topX = pTL.first + (pTR.first - pTL.first) * u
        val topY = pTL.second + (pTR.second - pTL.second) * u
        val botX = pBL.first + (pBR.first - pBL.first) * u
        val botY = pBL.second + (pBR.second - pBL.second) * u
        return Pair(
            topX + (botX - topX) * v,
            topY + (botY - topY) * v
        )
    }

    private fun drawInteractiveSurfaceContent(
        canvas: Canvas,
        surface: InteractiveTestCanvasSurface,
        pTL: Pair<Float, Float>,
        pTR: Pair<Float, Float>,
        pBR: Pair<Float, Float>,
        pBL: Pair<Float, Float>
    ) {
        for (btn in surface.buttons) {
            val bTL = bilinearQuadPoint(pTL, pTR, pBR, pBL, btn.uMin, btn.vMin)
            val bTR = bilinearQuadPoint(pTL, pTR, pBR, pBL, btn.uMax, btn.vMin)
            val bBR = bilinearQuadPoint(pTL, pTR, pBR, pBL, btn.uMax, btn.vMax)
            val bBL = bilinearQuadPoint(pTL, pTR, pBR, pBL, btn.uMin, btn.vMax)
            val btnPath = Path().apply {
                moveTo(bTL.first, bTL.second)
                lineTo(bTR.first, bTR.second)
                lineTo(bBR.first, bBR.second)
                lineTo(bBL.first, bBL.second)
                close()
            }

            val isPressed = surface.pressedButtonId == btn.id
            val isHovered = surface.hoveredButtonId == btn.id
            paint.style = Paint.Style.FILL
            paint.color = when {
                isPressed -> Color.parseColor("#B000E5FF")
                isHovered -> Color.parseColor("#60283593")
                else -> Color.parseColor("#501E2648")
            }
            canvas.drawPath(btnPath, paint)

            paint.style = Paint.Style.STROKE
            paint.strokeWidth = if (isPressed || isHovered) 2.5f else 1.5f
            paint.color = if (isPressed) Color.WHITE else Color.parseColor("#9000E5FF")
            canvas.drawPath(btnPath, paint)

            val center = bilinearQuadPoint(pTL, pTR, pBR, pBL, (btn.uMin + btn.uMax) * 0.5f, (btn.vMin + btn.vMax) * 0.5f)
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.textSize = 16f
            textPaint.color = Color.WHITE
            val clicks = surface.getClickCount(btn.id)
            canvas.drawText("${btn.label} ($clicks)", center.first, center.second + 6f, textPaint)
        }

        // Draw live pinch-drag ink trail in UV coordinates
        val ink = surface.getInkStrokeUv()
        if (ink.size >= 2) {
            val inkPath = Path()
            val first = bilinearQuadPoint(pTL, pTR, pBR, pBL, ink[0].first, ink[0].second)
            inkPath.moveTo(first.first, first.second)
            for (i in 1 until ink.size) {
                val pt = bilinearQuadPoint(pTL, pTR, pBR, pBL, ink[i].first, ink[i].second)
                inkPath.lineTo(pt.first, pt.second)
            }
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3.0f
            paint.color = Color.parseColor("#FFFFD600")
            canvas.drawPath(inkPath, paint)
        }
    }

    private fun drawCurvedAppDock(canvas: Canvas, cx: Float, cy: Float, w: Float, h: Float) {
        val dockItems = launcherRepository.computeCurvedDockLayout(arcRadiusMeters = 0.9f, yOffsetMeters = -0.22f)
        if (dockItems.isEmpty()) return

        val dockY = cy + h * 0.28f
        val dockW = (w * 0.75f).coerceAtMost(700f)
        val dockRect = RectF(cx - dockW * 0.5f, dockY - 45f, cx + dockW * 0.5f, dockY + 55f)

        paint.style = Paint.Style.FILL
        paint.color = Color.parseColor("#D0101426")
        canvas.drawRoundRect(dockRect, 30f, 30f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2f
        paint.color = Color.parseColor("#8000E5FF")
        canvas.drawRoundRect(dockRect, 30f, 30f, paint)

        val remainingFraction = latestInteraction.dockRemainingFraction
        if (remainingFraction > 0f) {
            paint.strokeWidth = 2.5f
            paint.color = Color.parseColor("#4000E5FF")
            val barY = dockRect.bottom - 4f
            val halfBarW = (dockW * 0.45f) * remainingFraction
            canvas.drawLine(cx - halfBarW, barY, cx + halfBarW, barY, paint)
        }

        val maxIcons = dockItems.size.coerceAtMost(7)
        val spacing = dockW / (maxIcons + 1)
        val startX = cx - dockW * 0.5f + spacing
        for (i in 0 until maxIcons) {
            val item = dockItems[i]
            val iconX = startX + i * spacing
            paint.style = Paint.Style.FILL
            paint.color = Color.parseColor("#FF1E2648")
            canvas.drawCircle(iconX, dockY, 24f, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2f
            paint.color = Color.parseColor("#FF00E5FF")
            canvas.drawCircle(iconX, dockY, 24f, paint)

            textPaint.textAlign = Paint.Align.CENTER
            textPaint.textSize = 20f
            textPaint.color = Color.WHITE
            val initial = if (item.appItem.label.isNotEmpty()) item.appItem.label.take(1).uppercase() else "A"
            canvas.drawText(initial, iconX, dockY + 7f, textPaint)

            textPaint.textSize = 12f
            textPaint.color = Color.parseColor("#CCFFFFFF")
            val shortName = if (item.appItem.label.length > 7) item.appItem.label.take(6) + "…" else item.appItem.label
            canvas.drawText(shortName, iconX, dockY + 40f, textPaint)
        }
    }

    private fun drawWristDockAnchor(canvas: Canvas, cx: Float, cy: Float, h: Float) {
        val anchorY = cy + h * 0.32f
        val pillW = 260f
        val pillH = 44f
        val rect = RectF(cx - pillW * 0.5f, anchorY - pillH * 0.5f, cx + pillW * 0.5f, anchorY + pillH * 0.5f)
        val pulse = (sin(frameCount * 0.1f) * 0.2f + 0.8f).toFloat()

        paint.style = Paint.Style.FILL
        paint.color = Color.parseColor("#C01A237E")
        canvas.drawRoundRect(rect, 22f, 22f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2.5f * pulse
        paint.color = Color.parseColor("#FF00E5FF")
        canvas.drawRoundRect(rect, 22f, 22f, paint)

        textPaint.textAlign = Paint.Align.CENTER
        textPaint.textSize = 16f
        textPaint.color = Color.WHITE
        canvas.drawText("🖐️ LOOK AT PALM FOR APPS", cx, anchorY + 5f, textPaint)
    }

    private fun drawHandTrackingVisuals(canvas: Canvas, cx: Float, cy: Float, ipdOffset: Float) {
        val hands = latestHands
        val interaction = latestInteraction

        // Project both hands using the EXACT same SpatialCamera projection as windows!
        if (isGestureVisualsEnabled && hands.left.isTracked && hands.right.isTracked &&
            hands.left.isPinching && hands.right.isPinching
        ) {
            val (lpx, lpy) = camera.projectWorldToEye(camera.viewToWorld(hands.left.indexTip), cx, cy, ipdOffset)
            val (rpx, rpy) = camera.projectWorldToEye(camera.viewToWorld(hands.right.indexTip), cx, cy, ipdOffset)

            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3.5f
            paint.color = Color.parseColor("#FFFF007F")
            canvas.drawLine(lpx, lpy, rpx, rpy, paint)
            paint.strokeWidth = 1.5f
            paint.color = Color.WHITE
            canvas.drawLine(lpx, lpy, rpx, rpy, paint)

            val label = interaction.twoHandGestureType?.name ?: "TWO-HAND"
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.textSize = 13f
            textPaint.color = Color.parseColor("#FFFF007F")
            canvas.drawText("⚡ $label", (lpx + rpx) * 0.5f, (lpy + rpy) * 0.5f - 18f, textPaint)
        }

        drawSingleHandDots(canvas, hands.left, isLeft = true, cx = cx, cy = cy, ipdOffset = ipdOffset)
        drawSingleHandDots(canvas, hands.right, isLeft = false, cx = cx, cy = cy, ipdOffset = ipdOffset)
    }

    private fun drawSingleHandDots(
        canvas: Canvas,
        hand: HandSnapshot,
        isLeft: Boolean,
        cx: Float,
        cy: Float,
        ipdOffset: Float
    ) {
        if (!hand.isTracked) return

        val handLabel = if (isLeft) "L" else "R"
        val accentColor = if (isLeft) Color.parseColor("#FF00E5FF") else Color.parseColor("#FFFF9100")
        val badgeBgColor = Color.parseColor("#D00A0E17")

        val (tpx, tpy) = camera.projectWorldToEye(camera.viewToWorld(hand.thumbTip), cx, cy, ipdOffset)
        val (ipx, ipy) = camera.projectWorldToEye(camera.viewToWorld(hand.indexTip), cx, cy, ipdOffset)
        val (ppx, ppy) = camera.projectWorldToEye(camera.viewToWorld(hand.palmCenter), cx, cy, ipdOffset)
        val dist = hand.pinchDistanceMeters
        val interaction = latestInteraction
        val isGrabbing = if (isLeft) interaction.leftGrabbedWindowId != null else interaction.rightGrabbedWindowId != null
        val isArmed = if (isLeft) interaction.leftArmedWindowId != null else interaction.rightArmedWindowId != null

        if (!isGestureVisualsEnabled) {
            // Minimal non-occluding dots (AGENTS.md §10)
            if (hand.isPinching || dist < 0.024f) {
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
            return
        }

        // Developer gesture state visualization (posture ring + clear status pill)
        val distMm = (dist * 1000f).toInt()
        val depthM = String.format("%.2fm", abs(hand.palmCenter.z))
        val anchorX: Float
        val anchorY: Float
        val statusText: String
        val statusColor: Int

        if (hand.isFist) {
            anchorX = ppx
            anchorY = ppy
            statusColor = if (isGrabbing) Color.parseColor("#FF00FFFF") else Color.parseColor("#FFFF5722")
            statusText = if (isGrabbing) "$handLabel ✊ GRAB • $depthM" else "$handLabel ✊ FIST • $depthM"

            // Bold double fist halo at palm center
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 4f
            paint.color = statusColor
            canvas.drawCircle(ppx, ppy, 26f, paint)
            paint.strokeWidth = 2f
            paint.color = Color.WHITE
            canvas.drawCircle(ppx, ppy, 18f, paint)
            paint.style = Paint.Style.FILL
            paint.color = Color.argb(90, Color.red(statusColor), Color.green(statusColor), Color.blue(statusColor))
            canvas.drawCircle(ppx, ppy, 18f, paint)
        } else if (hand.isPinching) {
            val midPx = (tpx + ipx) * 0.5f
            val midPy = (tpy + ipy) * 0.5f
            anchorX = midPx
            anchorY = midPy
            statusColor = Color.parseColor("#FFFF007F")
            statusText = "$handLabel 🤏 PINCH ${distMm}mm • $depthM"

            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3f
            paint.color = Color.WHITE
            canvas.drawCircle(midPx, midPy, 18f, paint)
            paint.style = Paint.Style.FILL
            paint.color = statusColor
            canvas.drawCircle(midPx, midPy, 10f, paint)
            paint.color = Color.WHITE
            canvas.drawCircle(midPx, midPy, 4f, paint)
        } else {
            anchorX = ipx
            anchorY = ipy
            statusColor = when {
                hand.isLookingAtPalm -> Color.parseColor("#FFAB47BC")
                isArmed -> Color.parseColor("#FF00FFFF")
                else -> accentColor
            }
            statusText = when {
                hand.isLookingAtPalm -> "$handLabel 📱 PALM • $depthM"
                isArmed -> "$handLabel 🖐️ TOP READY • $depthM"
                hand.isOpen -> "$handLabel 🖐️ OPEN • $depthM"
                else -> "$handLabel ✋ ${distMm}mm • $depthM"
            }

            if (dist < 0.050f) {
                val closeness = ((0.050f - dist) / 0.026f).coerceIn(0f, 1f)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 2.5f * closeness + 1f
                paint.color = Color.argb(
                    (closeness * 220 + 35).toInt(),
                    Color.red(accentColor),
                    Color.green(accentColor),
                    Color.blue(accentColor)
                )
                canvas.drawLine(tpx, tpy, ipx, ipy, paint)
            }
            paint.style = Paint.Style.FILL
            paint.color = statusColor
            canvas.drawCircle(ipx, ipy, 6.5f, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.5f
            paint.color = Color.WHITE
            canvas.drawCircle(ipx, ipy, 10f, paint)

            paint.style = Paint.Style.FILL
            paint.color = Color.argb(210, 255, 255, 255)
            canvas.drawCircle(tpx, tpy, 5f, paint)
        }

        drawGestureStatusPill(canvas, anchorX, anchorY - 34f, statusText, statusColor, badgeBgColor)

        // Radial progress ring for 550ms palm-look dock toggle
        if (hand.isLookingAtPalm && interaction.palmLookProgress > 0f) {
            val r = 24f
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3.5f
            paint.color = Color.parseColor("#FFAB47BC")
            val oval = RectF(ppx - r, ppy - r, ppx + r, ppy + r)
            canvas.drawArc(oval, -90f, interaction.palmLookProgress * 360f, false, paint)
        }
    }

    private fun drawGestureStatusPill(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        text: String,
        borderColor: Int,
        bgColor: Int
    ) {
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.textSize = 13f
        textPaint.isFakeBoldText = true
        val textW = textPaint.measureText(text)
        val halfW = (textW * 0.5f) + 12f
        val halfH = 13f
        val rect = RectF(cx - halfW, cy - halfH, cx + halfW, cy + halfH)

        paint.style = Paint.Style.FILL
        paint.color = bgColor
        canvas.drawRoundRect(rect, 13f, 13f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2f
        paint.color = borderColor
        canvas.drawRoundRect(rect, 13f, 13f, paint)

        textPaint.color = Color.WHITE
        val textOffset = (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(text, cx, cy - textOffset, textPaint)
        textPaint.isFakeBoldText = false
    }

    private fun drawHudHeader(canvas: Canvas, ox: Float, oy: Float, w: Float, eyeName: String) {
        val hands = latestHands
        val interaction = latestInteraction
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.textSize = 15f
        textPaint.color = Color.parseColor("#9000E5FF")

        fun handGlyph(h: HandSnapshot, tag: String): String = if (h.isTracked) {
            when {
                h.isFist -> "$tag:✊"
                h.isPinching -> "$tag:🤏"
                h.isOpen -> "$tag:🖐️"
                else -> "$tag:✋"
            }
        } else "$tag:--"

        val handInfo = if (hands.anyTracked) {
            "[${handGlyph(hands.left, "L")}  ${handGlyph(hands.right, "R")}]"
        } else "TRACKING: READY"
        val gestureTag = if (interaction.activeGesture != "NONE") " • ${interaction.activeGesture}" else ""
        val closeInfo = if (interaction.isWindowCloseConfirming) " ${(interaction.windowCloseProgress * 100).toInt()}%" else ""
        val poseTag = when (poseMode) {
            PoseMode.HEAD_LOCKED -> "LOCKED"
            PoseMode.WORLD_LOCKED -> "6DoF"
            PoseMode.FLOATING -> "FLOAT"
        }
        canvas.drawText("● SPATIAL XR [$eyeName • $poseTag] • $handInfo$gestureTag$closeInfo", ox + 24f, oy + 32f, textPaint)

        textPaint.textAlign = Paint.Align.RIGHT
        textPaint.color = Color.parseColor("#70FFFFFF")
        canvas.drawText("VITURE LUMA ULTRA • ${measuredRenderFps.toInt()} FPS", ox + w - 24f, oy + 32f, textPaint)
        textPaint.textAlign = Paint.Align.CENTER
    }
}
