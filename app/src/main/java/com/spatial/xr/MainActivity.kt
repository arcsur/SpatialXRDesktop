package com.spatial.xr

import android.Manifest
import android.content.Context
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.spatial.xr.ai.GeminiSpatialAgent
import com.spatial.xr.bridge.NativeBridge
import com.spatial.xr.debug.DebugCommandReceiver
import com.spatial.xr.debug.SpatialTelemetry
import com.spatial.xr.display.ExternalDisplayManager
import com.spatial.xr.display.PocketModeManager
import com.spatial.xr.display.PresentationManager
import com.spatial.xr.hardware.VitureCameraStreamer
import com.spatial.xr.spatial.PoseMode
import com.spatial.xr.tracking.TraceRecorder
import com.spatial.xr.tracking.TrackingConfig
import com.spatial.xr.tutorial.TutorialManager
import com.spatial.xr.tutorial.TutorialOverlayDialog
import com.spatial.xr.window.AppLauncherRepository
import com.spatial.xr.window.SpatialWindowManager
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.sqrt

class MainActivity : AppCompatActivity(),
    ExternalDisplayManager.ExternalDisplayListener,
    PresentationManager.PresentationSurfaceCallback {

    companion object {
        private const val PERMISSION_REQUEST_CODE = 1001
        private val REQUIRED_PERMISSIONS = arrayOf(
            Manifest.permission.RECORD_AUDIO
        )
    }

    private lateinit var displayManager: DisplayManager
    private lateinit var usbManager: UsbManager
    private lateinit var externalDisplayManager: ExternalDisplayManager
    private lateinit var presentationManager: PresentationManager
    private lateinit var tutorialManager: TutorialManager
    private lateinit var geminiAgent: GeminiSpatialAgent
    private lateinit var spatialWindowManager: SpatialWindowManager
    private lateinit var appLauncherRepository: AppLauncherRepository
    private lateinit var vitureCameraStreamer: VitureCameraStreamer
    private lateinit var pocketModeManager: PocketModeManager

    private var statusTextView: TextView? = null
    private var dockButton: Button? = null
    private var stereoButton: Button? = null
    private var pocketModeButton: Button? = null
    private var modeToggleButton: Button? = null
    private var gestureVisualsButton: Button? = null
    private var previewToggleButton: Button? = null
    private var poseModeButton: Button? = null
    private var previewImageView: ImageView? = null
    private var latestPreviewBitmap: Bitmap? = null

    private lateinit var spatialTelemetry: SpatialTelemetry
    private val trackingConfig = TrackingConfig()
    private val traceRecorder = TraceRecorder()
    private val vitureIoExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var debugCommandReceiver: DebugCommandReceiver? = null

    // Display & Gesture options
    private var isFloatingArMode = false
    private var isGestureVisualsEnabled = true
    private var isPreviewEnabled = false
    private var currentPoseMode: PoseMode = PoseMode.HEAD_LOCKED

    // Touchpad tracking variables
    private var initialPinchDist = 0f
    private var activeWindowId = 1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Initialize Spatial Systems
        spatialWindowManager = SpatialWindowManager()
        spatialTelemetry = SpatialTelemetry()
        appLauncherRepository = AppLauncherRepository(this, packageManager)
        appLauncherRepository.loadLaunchableApps()

        tutorialManager = TutorialManager(this)
        geminiAgent = GeminiSpatialAgent(tutorialManager = tutorialManager)

        geminiAgent.setCustomExecutor(object : GeminiSpatialAgent.SpatialToolExecutor {
            override fun onLaunchApp(packageName: String, anchorMode: String): Boolean = true
            override fun onRepositionWindow(windowId: Int, action: String): Boolean = true
            override fun onOrganizeWorkspace(layoutStyle: String): Boolean = true
            override fun onAnalyzeScene(query: String): String = "Spatial Scene Analyzer Active"
            override fun onShowTutorial(topic: String): Boolean {
                runOnUiThread {
                    tutorialManager.startTutorialForQuery(topic)
                    showTutorialDialog()
                }
                return true
            }
        })

        displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager

        vitureCameraStreamer = VitureCameraStreamer(this, usbManager, trackingConfig, traceRecorder).apply {
            setOnFrameProcessedListener { tracked ->
                if (tracked) {
                    runOnUiThread {
                        if (statusTextView?.text?.contains("🖐️") != true) {
                            statusTextView?.append("\n🖐️ Optical Hand Tracking: ACTIVE")
                        }
                    }
                }
            }
        }

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        presentationManager = PresentationManager(
            this,
            callback = this,
            windowManager = spatialWindowManager,
            launcherRepository = appLauncherRepository,
            telemetry = spatialTelemetry
        )
        externalDisplayManager = ExternalDisplayManager(this, displayManager, usbManager, this)
        pocketModeManager = PocketModeManager(this, object : PocketModeManager.PocketModeListener {
            override fun onPocketModeChanged(isActive: Boolean) {
                runOnUiThread {
                    if (isActive) {
                        presentationManager.getRenderer()?.setPointer(0f, 0f, active = false, pinching = false)
                        initialPinchDist = 0f
                        if (statusTextView?.text?.contains("🌙") != true) {
                            statusTextView?.append("\n🌙 Pocket Mode Active (Screen Off & Touches Locked)")
                        }
                    }
                }
            }
        })

        // UI Setup: Spatial Controller Deck
        setupControllerDeckUi()
        registerDebugCommandReceiverIfDebuggable()

        checkPermissions()

        // First launch usage guide: check if tutorial completed
        if (!tutorialManager.isTutorialCompleted()) {
            showTutorialDialog()
        }
    }

    private fun setupControllerDeckUi() {
        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0A0D1B"))
            setPadding(32, 48, 32, 48)
        }

        // Title and Status Card
        val headerCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#151A30"))
                cornerRadius = 24f
                setStroke(2, Color.parseColor("#3000E5FF"))
            }
        }

        val titleView = TextView(this).apply {
            text = "⚡ SPATIAL XR DESKTOP"
            textSize = 20f
            setTextColor(Color.parseColor("#00E5FF"))
            paint.isFakeBoldText = true
        }
        headerCard.addView(titleView)

        statusTextView = TextView(this).apply {
            text = "Status: Detecting VITURE Glasses..."
            textSize = 14f
            setTextColor(Color.parseColor("#A0B0D0"))
            setPadding(0, 8, 0, 0)
        }
        headerCard.addView(statusTextView)
        rootLayout.addView(headerCard)

        // Action Buttons Grid
        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 24, 0, 16)
        }

        dockButton = Button(this).apply {
            text = "🖐️ Apps Dock"
            setBackgroundColor(Color.parseColor("#1A237E"))
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 12
            }
            setOnClickListener {
                toggleAppsDock()
            }
        }
        buttonRow.addView(dockButton)

        val newWinButton = Button(this).apply {
            text = "🪟 New Window"
            setBackgroundColor(Color.parseColor("#283593"))
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = 12
            }
            setOnClickListener {
                spawnDemoWindow()
            }
        }
        buttonRow.addView(newWinButton)
        rootLayout.addView(buttonRow)

        val secondaryButtonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 24)
        }

        stereoButton = Button(this).apply {
            text = "↔️ Mode: 3D SBS"
            setBackgroundColor(Color.parseColor("#00695C"))
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 12
            }
            setOnClickListener {
                toggleStereoMode()
            }
        }
        secondaryButtonRow.addView(stereoButton)

        val tutorialButton = Button(this).apply {
            text = "📖 Usage Guide"
            setBackgroundColor(Color.parseColor("#37474F"))
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = 12
            }
            setOnClickListener {
                showTutorialDialog()
            }
        }
        secondaryButtonRow.addView(tutorialButton)
        rootLayout.addView(secondaryButtonRow)

        // Display & Gesture Options Row
        val displayOptionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 24)
        }

        modeToggleButton = Button(this).apply {
            text = "🌌 Mode: VR"
            setBackgroundColor(Color.parseColor("#1A237E"))
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 12
            }
            setOnClickListener {
                toggleArVrMode()
            }
        }
        displayOptionsRow.addView(modeToggleButton)

        gestureVisualsButton = Button(this).apply {
            text = "🖐️ Visuals: Full"
            setBackgroundColor(Color.parseColor("#311B92"))
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = 12
            }
            setOnClickListener {
                toggleGestureVisuals()
            }
        }
        displayOptionsRow.addView(gestureVisualsButton)
        rootLayout.addView(displayOptionsRow)

        // Utility Controls: Pocket Mode & 2D Glasses Preview
        val utilityButtonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 16)
        }

        pocketModeButton = Button(this).apply {
            text = "🌙 Pocket Mode"
            setTextColor(Color.parseColor("#00E5FF"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#151A30"))
                cornerRadius = 16f
                setStroke(2, Color.parseColor("#4000E5FF"))
            }
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            ).apply {
                marginEnd = 12
            }
            setOnClickListener {
                pocketModeManager.enterPocketMode()
            }
        }
        utilityButtonRow.addView(pocketModeButton)

        previewToggleButton = Button(this).apply {
            text = "👁️ Preview: OFF"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#263238"))
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            ).apply {
                marginStart = 12
            }
            setOnClickListener {
                toggleGlassesPreview()
            }
        }
        utilityButtonRow.addView(previewToggleButton)
        rootLayout.addView(utilityButtonRow)

        // 6DoF Pose & Recenter Row
        val poseRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 16)
        }

        poseModeButton = Button(this).apply {
            text = "🧭 Pose: Locked"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#283593"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 12
            }
            setOnClickListener {
                cyclePoseMode()
            }
        }
        poseRow.addView(poseModeButton)

        val recenterButton = Button(this).apply {
            text = "🎯 Recenter"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#00695C"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = 12
            }
            setOnClickListener {
                recenterWorkspace()
            }
        }
        poseRow.addView(recenterButton)
        rootLayout.addView(poseRow)

        // Collapsible 2D Glasses Mirror Preview
        previewImageView = ImageView(this).apply {
            visibility = View.GONE
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = GradientDrawable().apply {
                setColor(Color.BLACK)
                cornerRadius = 16f
                setStroke(2, Color.parseColor("#6000E5FF"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                360
            ).apply {
                bottomMargin = 16
            }
        }
        rootLayout.addView(previewImageView)

        // Spatial Touchpad / Laser Pointer Area
        val touchpadLabel = TextView(this).apply {
            text = "📱 SPATIAL TRACKPAD (Drag to Aim • Tap to Pinch • 2-Finger Stretch)"
            textSize = 12f
            setTextColor(Color.parseColor("#7080A0"))
            setPadding(8, 0, 8, 8)
        }
        rootLayout.addView(touchpadLabel)

        val touchpadView = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#12162A"))
                cornerRadius = 24f
                setStroke(3, Color.parseColor("#4000E5FF"))
            }

            setOnTouchListener { v, event ->
                handleTouchpadEvent(v, event)
                true
            }
        }

        val touchpadCenterHint = TextView(this).apply {
            text = "✦\nAim Laser in Glasses"
            textSize = 16f
            setTextColor(Color.parseColor("#4000E5FF"))
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.CENTER
            )
        }
        touchpadView.addView(touchpadCenterHint)
        rootLayout.addView(touchpadView)

        setContentView(rootLayout)
        applyDisplayOptions()
    }

    private fun handleTouchpadEvent(view: View, event: MotionEvent) {
        val renderer = presentationManager.getRenderer() ?: return
        val normX = (event.x / view.width.toFloat()).coerceIn(0f, 1f)
        val normY = (event.y / view.height.toFloat()).coerceIn(0f, 1f)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                renderer.setPointer(normX, normY, active = true, pinching = false)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // Two-finger pinch detected
                if (event.pointerCount >= 2) {
                    val dx = event.getX(0) - event.getX(1)
                    val dy = event.getY(0) - event.getY(1)
                    initialPinchDist = sqrt(dx * dx + dy * dy).coerceAtLeast(10f)
                    spatialWindowManager.startTwoHandDiagonalResize(activeWindowId, initialPinchDist / 400f)
                    renderer.setPointer(normX, normY, active = true, pinching = true)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount >= 2 && initialPinchDist > 0f) {
                    val dx = event.getX(0) - event.getX(1)
                    val dy = event.getY(0) - event.getY(1)
                    val currentDist = sqrt(dx * dx + dy * dy)
                    spatialWindowManager.updateTwoHandDiagonalResize(activeWindowId, currentDist / 400f)
                    renderer.setPointer(normX, normY, active = true, pinching = true)
                } else {
                    renderer.setPointer(normX, normY, active = true, pinching = false)
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (event.pointerCount <= 2) {
                    spatialWindowManager.endTwoHandDiagonalResize(activeWindowId)
                    initialPinchDist = 0f
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                renderer.setPointer(normX, normY, active = false, pinching = false)
                initialPinchDist = 0f
            }
        }
    }

    private fun toggleAppsDock() {
        val renderer = presentationManager.getRenderer()
        if (renderer != null) {
            renderer.toggleDock()
            val state = if (renderer.isDockExpanded) "OPEN" else "CLOSED"
            dockButton?.text = if (renderer.isDockExpanded) "🖐️ Close Dock" else "🖐️ Apps Dock"
            Toast.makeText(this, "Apps Dock: $state", Toast.LENGTH_SHORT).show()
        } else {
            // Also toggle window manager dock directly
            val newState = !spatialWindowManager.isWristDockVisible()
            spatialWindowManager.setWristDockVisible(newState)
            dockButton?.text = if (newState) "🖐️ Close Dock" else "🖐️ Apps Dock"
            Toast.makeText(this, "Dock: ${if (newState) "OPEN" else "CLOSED"}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleStereoMode() {
        val renderer = presentationManager.getRenderer() ?: return
        renderer.isStereoSideBySide = !renderer.isStereoSideBySide
        val enable3d = renderer.isStereoSideBySide
        if (enable3d) {
            stereoButton?.text = "↔️ Mode: 3D SBS"
            Toast.makeText(this, "3D Side-by-Side Mode Enabled", Toast.LENGTH_SHORT).show()
        } else {
            stereoButton?.text = "↔️ Mode: 2D Mono"
            Toast.makeText(this, "2D Monoscopic Mode Enabled", Toast.LENGTH_SHORT).show()
        }
        vitureIoExecutor.execute {
            NativeBridge.nativeSet3DMode(enable3d)
        }
    }

    private fun toggleArVrMode() {
        isFloatingArMode = !isFloatingArMode
        applyDisplayOptions()
        val modeMsg = if (isFloatingArMode) {
            "✨ Floating AR Mode Active (Black OLED Background • Electrochromic Shade OFF)"
        } else {
            "🌌 Immersive VR Mode Active (Dark Background • Electrochromic Shade ON)"
        }
        Toast.makeText(this, modeMsg, Toast.LENGTH_SHORT).show()
    }

    private fun toggleGestureVisuals() {
        isGestureVisualsEnabled = !isGestureVisualsEnabled
        applyDisplayOptions()
        val visMsg = if (isGestureVisualsEnabled) {
            "🖐️ Gesture Visuals: FULL (Window Handles & Scaling Lines ON)"
        } else {
            "🎯 Gesture Visuals: MINIMAL (Handles & Lines OFF • Minimal Dots)"
        }
        Toast.makeText(this, visMsg, Toast.LENGTH_SHORT).show()
    }

    private fun applyDisplayOptions() {
        // 1. Update Mode Button (VR vs AR)
        if (isFloatingArMode) {
            modeToggleButton?.text = "✨ Mode: AR"
            modeToggleButton?.setBackgroundColor(Color.parseColor("#004D40"))
            modeToggleButton?.setTextColor(Color.parseColor("#00E5FF"))
        } else {
            modeToggleButton?.text = "🌌 Mode: VR"
            modeToggleButton?.setBackgroundColor(Color.parseColor("#1A237E"))
            modeToggleButton?.setTextColor(Color.WHITE)
        }

        // 2. Update Gesture Visuals Button (Full vs Minimal)
        if (isGestureVisualsEnabled) {
            gestureVisualsButton?.text = "🖐️ Visuals: Full"
            gestureVisualsButton?.setBackgroundColor(Color.parseColor("#311B92"))
            gestureVisualsButton?.setTextColor(Color.WHITE)
        } else {
            gestureVisualsButton?.text = "🎯 Visuals: Minimal"
            gestureVisualsButton?.setBackgroundColor(Color.parseColor("#263238"))
            gestureVisualsButton?.setTextColor(Color.parseColor("#B0BEC5"))
        }

        // 3. Hardware Electrochromic Shade: enabled (1.0f) in VR, disabled (0.0f) in AR (off main thread!)
        val dimLens = !isFloatingArMode
        vitureIoExecutor.execute {
            NativeBridge.nativeSetElectrochromicFilm(dimLens)
        }

        // 4. Update Renderer display options if active
        presentationManager.getRenderer()?.let { renderer ->
            renderer.isBackgroundVisible = !isFloatingArMode
            renderer.isGestureVisualsEnabled = isGestureVisualsEnabled
            renderer.isPreviewEnabled = isPreviewEnabled
            renderer.poseMode = currentPoseMode
            renderer.cameraDiagnosticsProvider = { vitureCameraStreamer.getTrackingDiagnostics() }
            renderer.onPreviewFrameListener = if (isPreviewEnabled) {
                { bmp ->
                    runOnUiThread {
                        val old = latestPreviewBitmap
                        latestPreviewBitmap = bmp
                        previewImageView?.setImageBitmap(bmp)
                        if (old != null && old !== bmp && !old.isRecycled) {
                            old.recycle()
                        }
                    }
                }
            } else {
                null
            }
        }

        // 5. Update Preview Toggle UI
        if (isPreviewEnabled) {
            previewToggleButton?.text = "👁️ Preview: ON"
            previewToggleButton?.setBackgroundColor(Color.parseColor("#00695C"))
            previewImageView?.visibility = View.VISIBLE
        } else {
            previewToggleButton?.text = "👁️ Preview: OFF"
            previewToggleButton?.setBackgroundColor(Color.parseColor("#263238"))
            previewImageView?.visibility = View.GONE
        }

        // 6. Update Pose Mode Button UI
        when (currentPoseMode) {
            PoseMode.HEAD_LOCKED -> {
                poseModeButton?.text = "🧭 Pose: Locked"
                poseModeButton?.setBackgroundColor(Color.parseColor("#283593"))
            }
            PoseMode.WORLD_LOCKED -> {
                poseModeButton?.text = "🧭 Pose: 6DoF"
                poseModeButton?.setBackgroundColor(Color.parseColor("#00695C"))
            }
            PoseMode.FLOATING -> {
                poseModeButton?.text = "🧭 Pose: Float"
                poseModeButton?.setBackgroundColor(Color.parseColor("#4A148C"))
            }
        }
    }

    private fun cyclePoseMode() {
        currentPoseMode = when (currentPoseMode) {
            PoseMode.HEAD_LOCKED -> PoseMode.WORLD_LOCKED
            PoseMode.WORLD_LOCKED -> PoseMode.FLOATING
            PoseMode.FLOATING -> PoseMode.HEAD_LOCKED
        }
        applyDisplayOptions()
        if (currentPoseMode != PoseMode.HEAD_LOCKED) {
            recenterWorkspace(showToast = false)
        }
        Toast.makeText(this, "Pose Mode: ${currentPoseMode.name}", Toast.LENGTH_SHORT).show()
    }

    private fun recenterWorkspace(showToast: Boolean = true) {
        if (currentPoseMode != PoseMode.HEAD_LOCKED) {
            vitureIoExecutor.execute {
                NativeBridge.nativeVitureResetOrigin()
            }
        }
        val renderer = presentationManager.getRenderer()
        if (renderer != null) {
            renderer.camera.resetHeadPose()
            renderer.recenterWindowsInFrontOfCamera()
        } else {
            spatialWindowManager.recenterWindowsInFrontOfHead(
                SpatialWindowManager.Vector3(0f, 0f, 0f),
                SpatialWindowManager.Quaternion.IDENTITY
            )
        }
        spatialTelemetry.emitEvent("workspace_recentered", mapOf("pose" to currentPoseMode.name))
        if (showToast) {
            Toast.makeText(this, "Workspace Recentered", Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleGlassesPreview() {
        isPreviewEnabled = !isPreviewEnabled
        applyDisplayOptions()
    }

    private fun registerDebugCommandReceiverIfDebuggable() {
        val isDebuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!isDebuggable) return

        val receiver = DebugCommandReceiver(object : DebugCommandReceiver.DebugCommandHandler {
            override fun onResetScene(windowCount: Int) {
                runOnUiThread {
                    spatialWindowManager.clearAllWindows()
                    when (windowCount) {
                        1 -> {
                            val id = spatialWindowManager.allocateWindowId()
                            activeWindowId = id
                            spatialWindowManager.createWindow(
                                windowId = id,
                                packageName = "com.spatial.xr.desktop",
                                displaySessionId = 100 + id,
                                widthMeters = 1.0f,
                                heightMeters = 0.6f
                            ).apply {
                                position = SpatialWindowManager.Vector3(0f, 0.05f, -1.2f)
                            }
                        }
                        else -> {
                            for (i in 0 until windowCount) {
                                val id = spatialWindowManager.allocateWindowId()
                                activeWindowId = id
                                val offsetX = if (windowCount == 2) {
                                    if (i == 0) -0.52f else 0.52f
                                } else {
                                    (i - (windowCount - 1) * 0.5f) * 0.65f
                                }
                                spatialWindowManager.createWindow(
                                    windowId = id,
                                    packageName = "com.spatial.xr.window$id",
                                    displaySessionId = 100 + id,
                                    widthMeters = 0.90f,
                                    heightMeters = 0.55f
                                ).apply {
                                    position = SpatialWindowManager.Vector3(offsetX, 0.05f, -1.2f)
                                }
                            }
                        }
                    }
                    presentationManager.getRenderer()?.resetInteractionState()
                    presentationManager.getRenderer()?.closeDock()
                    spatialTelemetry.emitEvent("scene_reset", mapOf("windows" to windowCount))
                    presentationManager.getRenderer()?.emitTelemetrySnapshot(force = true)
                }
            }

            override fun onSetOptions(
                mode: String?,
                visuals: String?,
                stereo: String?,
                preview: String?,
                poseMode: String?
            ) {
                runOnUiThread {
                    when (mode?.lowercase()) {
                        "ar" -> isFloatingArMode = true
                        "vr" -> isFloatingArMode = false
                    }
                    when (visuals?.lowercase()) {
                        "full" -> isGestureVisualsEnabled = true
                        "minimal" -> isGestureVisualsEnabled = false
                    }
                    when (preview?.lowercase()) {
                        "on", "true", "1" -> isPreviewEnabled = true
                        "off", "false", "0" -> isPreviewEnabled = false
                    }
                    when (poseMode?.lowercase()) {
                        "locked", "head_locked", "head" -> currentPoseMode = PoseMode.HEAD_LOCKED
                        "6dof", "world", "world_locked" -> currentPoseMode = PoseMode.WORLD_LOCKED
                        "float", "floating", "follow" -> currentPoseMode = PoseMode.FLOATING
                    }
                    when (stereo?.lowercase()) {
                        "sbs", "3d" -> {
                            val renderer = presentationManager.getRenderer()
                            val changed = renderer?.isStereoSideBySide != true
                            renderer?.isStereoSideBySide = true
                            stereoButton?.text = "↔️ Mode: 3D SBS"
                            if (changed) {
                                vitureIoExecutor.execute { NativeBridge.nativeSet3DMode(true) }
                            }
                        }
                        "2d", "mono" -> {
                            val renderer = presentationManager.getRenderer()
                            val changed = renderer?.isStereoSideBySide != false
                            renderer?.isStereoSideBySide = false
                            stereoButton?.text = "↔️ Mode: 2D Mono"
                            if (changed) {
                                vitureIoExecutor.execute { NativeBridge.nativeSet3DMode(false) }
                            }
                        }
                    }
                    applyDisplayOptions()
                    spatialTelemetry.emitEvent(
                        "options_updated",
                        mapOf(
                            "ar" to isFloatingArMode,
                            "visuals" to isGestureVisualsEnabled,
                            "preview" to isPreviewEnabled,
                            "stereo" to (stereo ?: "unchanged"),
                            "pose" to (poseMode ?: "unchanged")
                        )
                    )
                }
            }

            override fun onDumpState() {
                val renderer = presentationManager.getRenderer()
                if (renderer != null) {
                    renderer.emitTelemetrySnapshot(force = true)
                } else {
                    spatialTelemetry.emit(
                        SpatialTelemetry.FrameTelemetry(
                            isArMode = isFloatingArMode,
                            isGestureVisualsEnabled = isGestureVisualsEnabled,
                            windows = spatialWindowManager.getAllWindows(),
                            focusedWindowId = spatialWindowManager.getFocusedWindow()?.windowId,
                            extraEvent = "no_presentation_attached"
                        ),
                        force = true
                    )
                }
            }

            override fun onCaptureFrame(outputPath: String?) {
                val defaultPath = File(getExternalFilesDir(null), "frames/frame_latest.png").absolutePath
                val targetPath = outputPath?.takeIf { it.isNotBlank() } ?: defaultPath
                val renderer = presentationManager.getRenderer()
                if (renderer != null) {
                    renderer.requestFrameCapture(targetPath)
                } else {
                    spatialTelemetry.emitEvent("frame_captured", mapOf("ok" to false, "reason" to "no_renderer", "path" to targetPath))
                }
            }

            override fun onStartRecord(traceName: String?) {
                val safeName = (traceName?.takeIf { it.isNotBlank() } ?: "trace_${System.currentTimeMillis()}")
                    .replace(Regex("[^a-zA-Z0-9._-]"), "_")
                val outFile = File(getExternalFilesDir(null), "traces/$safeName.jsonl")
                val path = traceRecorder.start(outFile)
                spatialTelemetry.emitEvent("trace_record_started", mapOf("path" to path))
            }

            override fun onStopRecord() {
                val (path, count) = traceRecorder.stop()
                spatialTelemetry.emitEvent("trace_record_stopped", mapOf("path" to path, "frames" to count))
            }

            override fun onTuneTracking(params: Map<String, String>) {
                val applied = trackingConfig.applyOverrides(params)
                spatialTelemetry.emitEvent("tracking_tuned", mapOf("applied" to applied.toString()))
            }

            override fun onRecenter() {
                runOnUiThread {
                    recenterWorkspace(showToast = false)
                    presentationManager.getRenderer()?.emitTelemetrySnapshot(force = true)
                }
            }
        })

        debugCommandReceiver = receiver
        val filter = IntentFilter(DebugCommandReceiver.ACTION_DEBUG_CMD)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }
    }

    private fun spawnDemoWindow() {
        val nextId = spatialWindowManager.allocateWindowId()
        activeWindowId = nextId
        val offsetX = (nextId % 2 == 0) then 0.35f ?: -0.35f
        spatialWindowManager.createWindow(
            windowId = nextId,
            packageName = "com.spatial.xr.window$nextId",
            displaySessionId = 100 + nextId,
            widthMeters = 0.90f,
            heightMeters = 0.55f
        ).apply {
            position = SpatialWindowManager.Vector3(offsetX, 0.1f, -1.3f)
        }
        Toast.makeText(this, "Spawned Hologram Window #$nextId", Toast.LENGTH_SHORT).show()
    }

    private infix fun <T> Boolean.then(value: T): T? = if (this) value else null

    private fun showTutorialDialog() {
        TutorialOverlayDialog(this, tutorialManager).show()
    }

    private fun checkPermissions() {
        val missing = REQUIRED_PERMISSIONS.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), PERMISSION_REQUEST_CODE)
        } else {
            onPermissionsGranted()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERMISSION_REQUEST_CODE) {
            if (grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                onPermissionsGranted()
            } else {
                Toast.makeText(this, "Microphone permission required for AI voice assistant", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun onPermissionsGranted() {
        externalDisplayManager.startListening()
        vitureCameraStreamer.startStreaming()
    }

    override fun onResume() {
        super.onResume()
        externalDisplayManager.startListening()
        if (::pocketModeManager.isInitialized) {
            pocketModeManager.startListening()
        }
    }

    override fun onPause() {
        super.onPause()
        // Do NOT detach display on pause - XR glasses presentation must remain active
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (::vitureCameraStreamer.isInitialized) {
            vitureCameraStreamer.retryConnectIfIdle()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        traceRecorder.stop()
        vitureIoExecutor.shutdownNow()
        debugCommandReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: Exception) {}
        }
        debugCommandReceiver = null
        if (::pocketModeManager.isInitialized) {
            pocketModeManager.stopListening()
        }
        vitureCameraStreamer.stopStreaming()
        presentationManager.detachDisplay()
        externalDisplayManager.stopListening()
        NativeBridge.nativeShutdownCompositor()
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (ev != null && ::pocketModeManager.isInitialized && pocketModeManager.onDispatchTouchEvent(ev)) {
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (::pocketModeManager.isInitialized && pocketModeManager.onKeyDown(keyCode, event)) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // ExternalDisplayManager.ExternalDisplayListener
    override fun onExternalDisplayConnected(display: Display, isViture: Boolean) {
        runOnUiThread {
            val msg = "👓 VITURE Glasses Connected: ${display.name} (Display #${display.displayId})\nResolution: ${display.mode.physicalWidth}x${display.mode.physicalHeight} @ ${display.mode.refreshRate.toInt()}Hz"
            statusTextView?.text = msg
            presentationManager.attachDisplay(display)
            if (::vitureCameraStreamer.isInitialized) {
                vitureCameraStreamer.retryConnectIfIdle()
            }
        }
    }

    override fun onExternalDisplayDisconnected(displayId: Int) {
        runOnUiThread {
            statusTextView?.text = "Status: Glasses Disconnected. Waiting for connection..."
            presentationManager.detachDisplay()
            NativeBridge.nativeShutdownCompositor()
        }
    }

    // PresentationManager.PresentationSurfaceCallback
    override fun onSurfaceCreated(holder: SurfaceHolder) {
        NativeBridge.nativeInitCompositor(holder.surface)
        vitureIoExecutor.execute {
            NativeBridge.nativeSet3DMode(true)
        }
        applyDisplayOptions()
        runOnUiThread {
            statusTextView?.append("\n✅ 3D SBS Compositor Active (60 FPS)")
        }
    }

    override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
    }

    override fun onSurfaceDestroyed(holder: SurfaceHolder) {
    }

    override fun onDismissed() {
    }
}
