package com.spatial.xr.window

import com.spatial.xr.spatial.SpatialCamera
import com.spatial.xr.tracking.HandSnapshot
import com.spatial.xr.tracking.TrackedHandsFrame
import com.spatial.xr.util.Clock
import com.spatial.xr.util.SystemClockImpl
import com.spatial.xr.window.SpatialWindowManager.TwoHandGestureType
import com.spatial.xr.window.SpatialWindowManager.Vector3
import kotlin.math.sqrt

/**
 * Pure-Kotlin, deterministic spatial gesture & window interaction state machine.
 * Zero Android UI/Canvas/JNI dependencies — executes identically on live glasses
 * and inside headless JVM replay tests.
 *
 * Interaction set (approved):
 * - Top-edge open-hand -> fist grab: 3D X/Y/Z window repositioning (orientation locked)
 * - Two-hand clasp close: secondary fist within 14cm + primary thumb toward user for 400ms
 * - Two-hand diagonal corner pinch: proportional resize (position & orientation locked)
 * - Two-hand opposing side-edge pinch: horizontal yaw or vertical pitch (relative Z depth)
 * - Look-at-palm (350ms continuous hold + 1200ms cooldown): toggle app dock
 * - Single-hand interior pinch: focus window + emit InteriorPointerEvent (no single-hand resize)
 */
class SpatialInteractionEngine(
    private val windowManager: SpatialWindowManager,
    private val launcherRepository: AppLauncherRepository = AppLauncherRepository(),
    private val clock: Clock = SystemClockImpl
) {
    companion object {
        const val WINDOW_CLOSE_CONFIRM_DELAY_MS = 400L
        const val WINDOW_CLASP_MAX_DISTANCE_METERS = 0.14f
        const val PALM_LOOK_HOLD_MS = 350L
        const val PALM_LOOK_COOLDOWN_MS = 1200L
        const val TOP_GRAB_BAR_THICKNESS_METERS = 0.16f
        const val TOP_GRAB_BAR_SLACK_METERS = 0.20f
    }

    data class HandFistGrabState(
        var wasOpenOverWindowId: Int? = null,
        var isGrabbingWindow: Boolean = false,
        var grabbedWindowId: Int? = null
    )

    enum class PointerAction {
        HOVER,
        DOWN,
        MOVE,
        UP
    }

    data class InteriorPointerEvent(
        val windowId: Int,
        val action: PointerAction,
        val u: Float,
        val v: Float,
        val localX: Float,
        val localY: Float
    )

    data class InteractionSnapshot(
        val activeGesture: String,
        val isDockExpanded: Boolean,
        val dockRemainingFraction: Float,
        val leftGrabbedWindowId: Int?,
        val rightGrabbedWindowId: Int?,
        val leftArmedWindowId: Int?,
        val rightArmedWindowId: Int?,
        val isWindowCloseConfirming: Boolean,
        val windowCloseProgress: Float,
        val windowCloseTargetWindowId: Int?,
        val twoHandActiveWindowId: Int?,
        val twoHandGestureType: TwoHandGestureType?,
        val pointerNormX: Float,
        val pointerNormY: Float,
        val isPointerActive: Boolean,
        val isPinching: Boolean,
        val hoveredWindowId: Int?,
        val interiorEvent: InteriorPointerEvent?
    )

    val leftGrabState = HandFistGrabState()
    val rightGrabState = HandFistGrabState()

    var isDockExpanded: Boolean = false
        private set
    var dockAutoCloseTimeoutMs: Long = 12000L
    private var dockOpenTimestampMs: Long = 0L

    private var palmLookStartMs: Long = 0L
    private var palmLookCooldownUntilMs: Long = 0L

    var isWindowCloseConfirming: Boolean = false
        private set
    var windowCloseProgress: Float = 0f
        private set
    var windowCloseTargetWindowId: Int? = null
        private set
    private var windowCloseStartMs: Long = 0L

    private var twoHandTransformActive: Boolean = false
    private var activeTwoHandWindowId: Int? = null
    private var activeTwoHandType: TwoHandGestureType? = null

    private var wasPinchingLastFrame: Boolean = false
    private var activeInteriorWindowId: Int? = null
    private var lastPointerNormX: Float = 0.5f
    private var lastPointerNormY: Float = 0.5f

    /** Optional perspective scaling during fist-grab Z translation (disabled by default to keep size predictable). */
    var enableFistGrabPerspectiveScaling: Boolean = false
    var fistGrabXyGain: Float = 1.5f
    var fistGrabZGain: Float = 1.5f

    fun openDock() {
        isDockExpanded = true
        dockOpenTimestampMs = clock.nowMs()
        windowManager.setWristDockVisible(true, dockOpenTimestampMs)
    }

    fun closeDock() {
        isDockExpanded = false
        windowManager.setWristDockVisible(false, clock.nowMs())
    }

    fun toggleDock() {
        if (isDockExpanded) closeDock() else openDock()
    }

    fun resetDockTimeout() {
        if (isDockExpanded) {
            dockOpenTimestampMs = clock.nowMs()
            windowManager.resetWristDockTimeout(dockOpenTimestampMs)
        }
    }

    fun resetState() {
        leftGrabState.grabbedWindowId?.let { windowManager.endWindowGrabReposition(it) }
        rightGrabState.grabbedWindowId?.let { windowManager.endWindowGrabReposition(it) }
        leftGrabState.wasOpenOverWindowId = null
        leftGrabState.isGrabbingWindow = false
        leftGrabState.grabbedWindowId = null
        rightGrabState.wasOpenOverWindowId = null
        rightGrabState.isGrabbingWindow = false
        rightGrabState.grabbedWindowId = null

        activeTwoHandWindowId?.let { windowManager.endTwoHandGesture(it) }
        twoHandTransformActive = false
        activeTwoHandWindowId = null
        activeTwoHandType = null

        clearClaspClose()
        palmLookStartMs = 0L
        palmLookCooldownUntilMs = 0L
        wasPinchingLastFrame = false
        activeInteriorWindowId = null
    }

    fun step(hands: TrackedHandsFrame, camera: SpatialCamera): InteractionSnapshot {
        val now = clock.nowMs()

        // 1. Auto-close app dock after inactivity timeout
        if (isDockExpanded && (now - dockOpenTimestampMs >= dockAutoCloseTimeoutMs)) {
            closeDock()
        }

        // 2. Debounced Look-at-Palm Gesture (350ms continuous hold + 1200ms cooldown)
        val isLookingAtPalmNow = (hands.left.isTracked && hands.left.isLookingAtPalm) ||
            (hands.right.isTracked && hands.right.isLookingAtPalm)
        if (isLookingAtPalmNow) {
            if (palmLookStartMs == 0L) {
                palmLookStartMs = now
            } else if ((now - palmLookStartMs) >= PALM_LOOK_HOLD_MS && now >= palmLookCooldownUntilMs) {
                toggleDock()
                palmLookCooldownUntilMs = now + PALM_LOOK_COOLDOWN_MS
                palmLookStartMs = 0L
            }
        } else {
            palmLookStartMs = 0L
        }

        // 3. Evaluate Two-Hand Clasp Close FIRST so window translation freezes during 400ms confirmation hold
        val claspClosedWindow = processTwoHandClaspClose(hands, now)

        // 4. Fist-Grab 3D Repositioning (skip position updates while clasp-close is actively confirming)
        if (!claspClosedWindow) {
            processHandFistGrab(
                hand = hands.left,
                grabState = leftGrabState,
                otherGrabState = rightGrabState,
                camera = camera,
                freezeTranslation = isWindowCloseConfirming && windowCloseTargetWindowId == leftGrabState.grabbedWindowId
            )
            processHandFistGrab(
                hand = hands.right,
                grabState = rightGrabState,
                otherGrabState = leftGrabState,
                camera = camera,
                freezeTranslation = isWindowCloseConfirming && windowCloseTargetWindowId == rightGrabState.grabbedWindowId
            )
        }

        val isFistGrabbing = leftGrabState.isGrabbingWindow || rightGrabState.isGrabbingWindow

        // 5. Two-Hand Window Transform (Corner Resize OR Side-Edge Rotation/Tilt)
        val bothPinching = !isFistGrabbing &&
            hands.left.isTracked && hands.right.isTracked &&
            hands.left.isPinching && hands.right.isPinching

        var pointerActive = false
        var pointerPinching = false
        var hoveredWinId: Int? = null
        var interiorEvent: InteriorPointerEvent? = null

        if (bothPinching) {
            val h1World = camera.viewToWorld(hands.left.indexTip)
            val h2World = camera.viewToWorld(hands.right.indexTip)
            if (!twoHandTransformActive) {
                val midView = Vector3(
                    (hands.left.indexTip.x + hands.right.indexTip.x) * 0.5f,
                    (hands.left.indexTip.y + hands.right.indexTip.y) * 0.5f,
                    (hands.left.indexTip.z + hands.right.indexTip.z) * 0.5f
                )
                val midRay = camera.handPointToWorldRay(midView)
                val targetWin = camera.findBestWindowForRay(midRay, windowManager.getAllWindows())
                if (targetWin != null) {
                    val leftRay = camera.handPointToWorldRay(hands.left.indexTip)
                    val rightRay = camera.handPointToWorldRay(hands.right.indexTip)
                    val hitL = camera.raycastWindowPlane(leftRay, targetWin)
                    val hitR = camera.raycastWindowPlane(rightRay, targetWin)

                    val gestureType = if (hitL != null && hitR != null) {
                        windowManager.classifyTwoHandLocalTouchpoints(
                            targetWin, hitL.localX, hitL.localY, hitR.localX, hitR.localY
                        )
                    } else {
                        windowManager.classifyTwoHandTouchpoints(targetWin, h1World, h2World)
                    }

                    if (windowManager.startTwoHandGestureWithType(targetWin.windowId, gestureType, h1World, h2World)) {
                        activeTwoHandWindowId = targetWin.windowId
                        activeTwoHandType = gestureType
                        twoHandTransformActive = true
                    }
                }
            } else {
                val winId = activeTwoHandWindowId
                if (winId != null) {
                    windowManager.updateTwoHandGesture(winId, h1World, h2World)
                }
            }
            pointerPinching = true
            wasPinchingLastFrame = false
            activeInteriorWindowId = null
        } else {
            if (twoHandTransformActive) {
                activeTwoHandWindowId?.let { windowManager.endTwoHandGesture(it) }
                twoHandTransformActive = false
                activeTwoHandWindowId = null
                activeTwoHandType = null
            }

            // 6. Single-Hand Pointer, Window Interior Interaction & App Dock (NO single-hand corner resize)
            if (!isFistGrabbing) {
                val primaryHand = when {
                    hands.right.isTracked -> hands.right
                    hands.left.isTracked -> hands.left
                    else -> null
                }
                if (primaryHand != null) {
                    val tipRay = camera.handPointToWorldRay(primaryHand.indexTip)
                    val (normX, normY) = camera.projectWorldToNorm(camera.viewToWorld(primaryHand.indexTip))
                    lastPointerNormX = normX
                    lastPointerNormY = normY
                    pointerActive = true
                    pointerPinching = primaryHand.isPinching

                    val pinchDown = primaryHand.isPinching && !wasPinchingLastFrame
                    val pinchUp = !primaryHand.isPinching && wasPinchingLastFrame

                    val hit = camera.raycastWindows(tipRay, windowManager.getAllWindows(), padMeters = 0.02f)
                    if (hit != null) {
                        hoveredWinId = hit.window.windowId
                        if (pinchDown) {
                            windowManager.setFocusedWindow(hit.window.windowId)
                            activeInteriorWindowId = hit.window.windowId
                            interiorEvent = InteriorPointerEvent(
                                windowId = hit.window.windowId,
                                action = PointerAction.DOWN,
                                u = hit.u,
                                v = hit.v,
                                localX = hit.localX,
                                localY = hit.localY
                            )
                        } else if (primaryHand.isPinching && activeInteriorWindowId == hit.window.windowId) {
                            interiorEvent = InteriorPointerEvent(
                                windowId = hit.window.windowId,
                                action = PointerAction.MOVE,
                                u = hit.u,
                                v = hit.v,
                                localX = hit.localX,
                                localY = hit.localY
                            )
                        } else if (pinchUp && activeInteriorWindowId != null) {
                            interiorEvent = InteriorPointerEvent(
                                windowId = activeInteriorWindowId!!,
                                action = PointerAction.UP,
                                u = hit.u,
                                v = hit.v,
                                localX = hit.localX,
                                localY = hit.localY
                            )
                            activeInteriorWindowId = null
                        } else {
                            interiorEvent = InteriorPointerEvent(
                                windowId = hit.window.windowId,
                                action = PointerAction.HOVER,
                                u = hit.u,
                                v = hit.v,
                                localX = hit.localX,
                                localY = hit.localY
                            )
                        }
                    } else {
                        if (pinchUp && activeInteriorWindowId != null) {
                            interiorEvent = InteriorPointerEvent(
                                windowId = activeInteriorWindowId!!,
                                action = PointerAction.UP,
                                u = 0.5f,
                                v = 0.5f,
                                localX = 0f,
                                localY = 0f
                            )
                            activeInteriorWindowId = null
                        }
                        handleDockInteraction(normX, normY, pinchDown, camera)
                    }
                    wasPinchingLastFrame = primaryHand.isPinching
                } else {
                    wasPinchingLastFrame = false
                    activeInteriorWindowId = null
                }
            } else {
                wasPinchingLastFrame = false
                activeInteriorWindowId = null
            }
        }

        val activeGesture = when {
            isWindowCloseConfirming -> "CLASP_CLOSE"
            twoHandTransformActive -> activeTwoHandType?.name ?: "TWO_HAND_TRANSFORM"
            leftGrabState.isGrabbingWindow || rightGrabState.isGrabbingWindow -> "FIST_GRAB"
            pointerPinching -> "PINCH"
            else -> "NONE"
        }

        val dockRemaining = if (isDockExpanded) {
            val elapsed = (now - dockOpenTimestampMs).coerceAtLeast(0L)
            (1.0f - elapsed.toFloat() / dockAutoCloseTimeoutMs.coerceAtLeast(1L)).coerceIn(0f, 1f)
        } else {
            0f
        }

        return InteractionSnapshot(
            activeGesture = activeGesture,
            isDockExpanded = isDockExpanded,
            dockRemainingFraction = dockRemaining,
            leftGrabbedWindowId = if (leftGrabState.isGrabbingWindow) leftGrabState.grabbedWindowId else null,
            rightGrabbedWindowId = if (rightGrabState.isGrabbingWindow) rightGrabState.grabbedWindowId else null,
            leftArmedWindowId = leftGrabState.wasOpenOverWindowId,
            rightArmedWindowId = rightGrabState.wasOpenOverWindowId,
            isWindowCloseConfirming = isWindowCloseConfirming,
            windowCloseProgress = windowCloseProgress,
            windowCloseTargetWindowId = windowCloseTargetWindowId,
            twoHandActiveWindowId = activeTwoHandWindowId,
            twoHandGestureType = activeTwoHandType,
            pointerNormX = lastPointerNormX,
            pointerNormY = lastPointerNormY,
            isPointerActive = pointerActive,
            isPinching = pointerPinching,
            hoveredWindowId = hoveredWinId,
            interiorEvent = interiorEvent
        )
    }

    private fun clearClaspClose() {
        isWindowCloseConfirming = false
        windowCloseProgress = 0f
        windowCloseTargetWindowId = null
        windowCloseStartMs = 0L
    }

    private fun processTwoHandClaspClose(hands: TrackedHandsFrame, now: Long): Boolean {
        val leftGrabbing = leftGrabState.isGrabbingWindow && leftGrabState.grabbedWindowId != null
        val rightGrabbing = rightGrabState.isGrabbingWindow && rightGrabState.grabbedWindowId != null

        // Prerequisite: exactly one hand actively grabbing a window
        if (leftGrabbing == rightGrabbing) {
            clearClaspClose()
            return false
        }

        val primaryIsLeft = leftGrabbing
        val activeGrabState = if (primaryIsLeft) leftGrabState else rightGrabState
        val targetWinId = activeGrabState.grabbedWindowId ?: return false
        val primaryHand = if (primaryIsLeft) hands.left else hands.right
        val secondaryHand = if (primaryIsLeft) hands.right else hands.left

        val bothTracked = primaryHand.isTracked && secondaryHand.isTracked
        val bothFists = primaryHand.isFist && secondaryHand.isFist

        val dx = primaryHand.palmCenter.x - secondaryHand.palmCenter.x
        val dy = primaryHand.palmCenter.y - secondaryHand.palmCenter.y
        val dz = primaryHand.palmCenter.z - secondaryHand.palmCenter.z
        val handDist = sqrt(dx * dx + dy * dy + dz * dz)
        val withinClaspDist = handDist <= WINDOW_CLASP_MAX_DISTANCE_METERS

        val isClaspValid = bothTracked && bothFists && withinClaspDist && primaryHand.isThumbFacingUser

        if (isClaspValid) {
            if (!isWindowCloseConfirming || windowCloseTargetWindowId != targetWinId) {
                isWindowCloseConfirming = true
                windowCloseTargetWindowId = targetWinId
                windowCloseStartMs = now
                windowCloseProgress = 0f
            } else {
                val elapsed = now - windowCloseStartMs
                windowCloseProgress = (elapsed.toFloat() / WINDOW_CLOSE_CONFIRM_DELAY_MS).coerceIn(0f, 1f)
                if (elapsed >= WINDOW_CLOSE_CONFIRM_DELAY_MS) {
                    windowManager.removeWindow(targetWinId)
                    windowManager.endWindowGrabReposition(targetWinId)
                    activeGrabState.isGrabbingWindow = false
                    activeGrabState.grabbedWindowId = null
                    activeGrabState.wasOpenOverWindowId = null
                    clearClaspClose()
                    return true
                }
            }
        } else if (isWindowCloseConfirming) {
            clearClaspClose()
        }
        return false
    }

    private fun processHandFistGrab(
        hand: HandSnapshot,
        grabState: HandFistGrabState,
        otherGrabState: HandFistGrabState,
        camera: SpatialCamera,
        freezeTranslation: Boolean
    ) {
        if (!hand.isTracked) {
            if (grabState.isGrabbingWindow) {
                grabState.grabbedWindowId?.let { windowManager.endWindowGrabReposition(it) }
                grabState.isGrabbingWindow = false
                grabState.grabbedWindowId = null
            }
            grabState.wasOpenOverWindowId = null
            return
        }

        val handWorldPos = camera.viewToWorld(hand.palmCenter)

        if (grabState.isGrabbingWindow) {
            val winId = grabState.grabbedWindowId
            val win = if (winId != null) windowManager.getWindow(winId) else null
            if (win == null || !hand.isFist) {
                if (winId != null) {
                    windowManager.endWindowGrabReposition(winId)
                }
                grabState.isGrabbingWindow = false
                grabState.grabbedWindowId = null
                grabState.wasOpenOverWindowId = if (hand.isOpen) {
                    findTopEdgeWindowUnderHand(hand, camera)?.windowId
                } else {
                    null
                }
            } else if (!freezeTranslation) {
                windowManager.updateWindowGrabReposition(
                    windowId = winId!!,
                    currentHandPos = handWorldPos,
                    enablePerspectiveScaling = enableFistGrabPerspectiveScaling,
                    xyGain = fistGrabXyGain,
                    zGain = fistGrabZGain
                )
            }
        } else {
            if (hand.isOpen) {
                grabState.wasOpenOverWindowId = findTopEdgeWindowUnderHand(hand, camera)?.windowId
            } else if (hand.isFist) {
                val targetWinId = grabState.wasOpenOverWindowId
                val grabbedByOther = otherGrabState.isGrabbingWindow && otherGrabState.grabbedWindowId == targetWinId
                if (targetWinId != null && !grabbedByOther) {
                    if (windowManager.startWindowGrabReposition(targetWinId, handWorldPos)) {
                        grabState.isGrabbingWindow = true
                        grabState.grabbedWindowId = targetWinId
                    }
                }
                grabState.wasOpenOverWindowId = null
            } else {
                val hitWin = findTopEdgeWindowUnderHand(hand, camera)
                if (hitWin == null || hitWin.windowId != grabState.wasOpenOverWindowId) {
                    grabState.wasOpenOverWindowId = null
                }
            }
        }
    }

    private fun findTopEdgeWindowUnderHand(
        hand: HandSnapshot,
        camera: SpatialCamera
    ): SpatialWindowManager.SpatialWindow? {
        val windows = windowManager.getAllWindows()
        val palmRay = camera.handPointToWorldRay(hand.palmCenter)
        val palmHit = camera.raycastTopGrabEdge(
            palmRay, windows, TOP_GRAB_BAR_THICKNESS_METERS, TOP_GRAB_BAR_SLACK_METERS
        )
        if (palmHit != null) return palmHit.window

        val indexRay = camera.handPointToWorldRay(hand.indexTip)
        return camera.raycastTopGrabEdge(
            indexRay, windows, TOP_GRAB_BAR_THICKNESS_METERS, TOP_GRAB_BAR_SLACK_METERS
        )?.window
    }

    private fun handleDockInteraction(normX: Float, normY: Float, pinchDown: Boolean, camera: SpatialCamera) {
        val w = camera.viewportWidth
        val h = camera.viewportHeight
        val cx = w * 0.5f
        val cy = h * 0.5f
        val screenX = normX * w
        val screenY = normY * h

        if (isDockExpanded) {
            val dockW = (w * 0.75f).coerceAtMost(700f)
            val dockY = cy + h * 0.28f
            val left = cx - dockW * 0.5f
            val right = cx + dockW * 0.5f
            val top = dockY - 45f
            val bottom = dockY + 55f
            if (screenX in left..right && screenY in top..bottom) {
                resetDockTimeout()
                if (pinchDown) {
                    val dockItems = launcherRepository.computeCurvedDockLayout()
                    if (dockItems.isNotEmpty()) {
                        val maxIcons = dockItems.size.coerceAtMost(7)
                        val iconIdx = (((screenX - left) / dockW) * maxIcons).toInt().coerceIn(0, maxIcons - 1)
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
                                position = Vector3(offsetX, 0.1f, -1.25f)
                            }
                            closeDock()
                        }
                    }
                }
            }
        } else if (pinchDown) {
            val anchorY = cy + h * 0.32f
            val halfPillW = 130f
            val halfPillH = 22f
            if (screenX in (cx - halfPillW)..(cx + halfPillW) &&
                screenY in (anchorY - halfPillH)..(anchorY + halfPillH)
            ) {
                toggleDock()
            }
        }
    }
}
