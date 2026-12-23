package com.spatial.xr.window

import com.spatial.xr.spatial.SpatialCamera
import com.spatial.xr.tracking.HandSnapshot
import com.spatial.xr.tracking.TrackedHandsFrame
import com.spatial.xr.util.Clock
import com.spatial.xr.util.SystemClockImpl
import com.spatial.xr.window.SpatialWindowManager.TwoHandGestureType
import com.spatial.xr.window.SpatialWindowManager.Vector3
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Pure-Kotlin, deterministic spatial gesture & window interaction state machine.
 * Zero Android UI/Canvas/JNI dependencies — executes identically on live glasses
 * and inside headless JVM replay tests.
 *
 * Tuned against live VITURE Luma Ultra hardware traces (`live_T1`, `live_T1b_T2`, `live_T2_T6`):
 * - Top-edge grab arming grace (350ms) + fist release debounce (140ms) + smooth drag
 * - Two-hand gestures gated to window bounds + 80ms start confirmation + 120ms release debounce
 * - Pure edge rotation (position locked; depth repositioning reserved for fist grab)
 * - Side-by-side occlusion-tolerant clasp close (22cm radius, 200ms occlusion grace, 400ms hold)
 * - Edge-latched 550ms palm-look dock toggle with 1800ms cooldown
 */
class SpatialInteractionEngine(
    private val windowManager: SpatialWindowManager,
    private val launcherRepository: AppLauncherRepository = AppLauncherRepository(),
    private val clock: Clock = SystemClockImpl
) {
    companion object {
        const val WINDOW_CLOSE_CONFIRM_DELAY_MS = 400L
        const val WINDOW_CLASP_MAX_DISTANCE_METERS = 0.22f
        const val CLASP_OCCLUSION_GRACE_MS = 200L
        const val PALM_LOOK_HOLD_MS = 550L
        const val PALM_LOOK_COOLDOWN_MS = 1800L
        // True top-edge zone (for 0.60m tall window: localY in [+0.12m .. +0.44m], cleanly above center 0.0m)
        const val TOP_GRAB_BAR_THICKNESS_METERS = 0.11f
        const val TOP_GRAB_BAR_SLACK_METERS = 0.14f
        const val TOP_ARM_GRACE_MS = 350L
        const val GRAB_RELEASE_DEBOUNCE_MS = 140L
        const val TWO_HAND_CONFIRM_MS = 80L
        const val TWO_HAND_RELEASE_DEBOUNCE_MS = 120L
        const val TWO_HAND_WINDOW_HIT_PAD_METERS = 0.28f
    }

    data class HandFistGrabState(
        var wasOpenOverWindowId: Int? = null,
        var lastArmedTimestampMs: Long = 0L,
        var isGrabbingWindow: Boolean = false,
        var grabbedWindowId: Int? = null,
        var nonFistSinceMs: Long = 0L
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
        val palmLookProgress: Float,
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
    private var palmLookLatched: Boolean = false

    var isWindowCloseConfirming: Boolean = false
        private set
    var windowCloseProgress: Float = 0f
        private set
    var windowCloseTargetWindowId: Int? = null
        private set
    private var windowCloseStartMs: Long = 0L
    private var claspLastValidMs: Long = 0L

    private var twoHandTransformActive: Boolean = false
    private var twoHandPendingStartMs: Long = 0L
    private var twoHandReleasedSinceMs: Long = 0L
    private var activeTwoHandWindowId: Int? = null
    private var activeTwoHandType: TwoHandGestureType? = null

    private var wasPinchingLastFrame: Boolean = false
    private var activeInteriorWindowId: Int? = null
    private var lastPointerNormX: Float = 0.5f
    private var lastPointerNormY: Float = 0.5f

    /** Configurable ergonomic parameters. */
    var enableFistGrabPerspectiveScaling: Boolean = false
    var fistGrabXyGain: Float = 1.15f
    var fistGrabZGain: Float = 1.0f
    var fistGrabSmoothingAlpha: Float = 0.35f
    var fistGrabDeadbandMeters: Float = 0.004f
    var twoHandSmoothingAlpha: Float = 0.30f
    /** Optional strict thumb-orientation requirement for clasp close (off by default for occlusion robustness). */
    var requireThumbFacingForClaspClose: Boolean = false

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
        leftGrabState.lastArmedTimestampMs = 0L
        leftGrabState.isGrabbingWindow = false
        leftGrabState.grabbedWindowId = null
        leftGrabState.nonFistSinceMs = 0L
        rightGrabState.wasOpenOverWindowId = null
        rightGrabState.lastArmedTimestampMs = 0L
        rightGrabState.isGrabbingWindow = false
        rightGrabState.grabbedWindowId = null
        rightGrabState.nonFistSinceMs = 0L

        activeTwoHandWindowId?.let { windowManager.endTwoHandGesture(it) }
        twoHandTransformActive = false
        twoHandPendingStartMs = 0L
        twoHandReleasedSinceMs = 0L
        activeTwoHandWindowId = null
        activeTwoHandType = null

        clearClaspClose()
        palmLookStartMs = 0L
        palmLookCooldownUntilMs = 0L
        palmLookLatched = false
        wasPinchingLastFrame = false
        activeInteriorWindowId = null
    }

    fun step(hands: TrackedHandsFrame, camera: SpatialCamera): InteractionSnapshot {
        val now = clock.nowMs()

        // 1. Auto-close app dock after inactivity timeout
        if (isDockExpanded && (now - dockOpenTimestampMs >= dockAutoCloseTimeoutMs)) {
            closeDock()
        }

        // 2. Edge-Latched Look-at-Palm Gesture (550ms continuous hold + 1800ms cooldown; must release palm to re-trigger)
        val isLookingAtPalmNow = (hands.left.isTracked && hands.left.isLookingAtPalm) ||
            (hands.right.isTracked && hands.right.isLookingAtPalm)
        var palmProgress = 0f
        if (isLookingAtPalmNow) {
            if (!palmLookLatched) {
                if (palmLookStartMs == 0L) {
                    palmLookStartMs = now
                } else {
                    val elapsed = now - palmLookStartMs
                    palmProgress = (elapsed.toFloat() / PALM_LOOK_HOLD_MS).coerceIn(0f, 1f)
                    if (elapsed >= PALM_LOOK_HOLD_MS && now >= palmLookCooldownUntilMs) {
                        toggleDock()
                        palmLookCooldownUntilMs = now + PALM_LOOK_COOLDOWN_MS
                        palmLookLatched = true
                        palmLookStartMs = 0L
                        palmProgress = 0f
                    }
                }
            }
        } else {
            palmLookStartMs = 0L
            palmLookLatched = false
        }

        // 3. Two-Hand Clasp Window Close (evaluated before fist-grab updates so window freezes during hold)
        val claspClosedWindow = processTwoHandClaspClose(hands, now)

        // 4. Fist-Grab 3D Repositioning (with arming grace + release debounce + smooth window follow)
        if (!claspClosedWindow) {
            processHandFistGrab(
                hand = hands.left,
                grabState = leftGrabState,
                otherGrabState = rightGrabState,
                camera = camera,
                now = now,
                freezeTranslation = isWindowCloseConfirming && windowCloseTargetWindowId == leftGrabState.grabbedWindowId
            )
            processHandFistGrab(
                hand = hands.right,
                grabState = rightGrabState,
                otherGrabState = leftGrabState,
                camera = camera,
                now = now,
                freezeTranslation = isWindowCloseConfirming && windowCloseTargetWindowId == rightGrabState.grabbedWindowId
            )
        }

        val isFistGrabbing = leftGrabState.isGrabbingWindow || rightGrabState.isGrabbingWindow

        // 5. Two-Hand Window Transform (Corner Resize OR Pure Side-Edge Rotation/Tilt)
        val bothPinchingNow = !isFistGrabbing &&
            hands.left.isTracked && hands.right.isTracked &&
            hands.left.isPinching && hands.right.isPinching

        var pointerActive = false
        var pointerPinching = false
        var hoveredWinId: Int? = null
        var interiorEvent: InteriorPointerEvent? = null

        if (bothPinchingNow) {
            twoHandReleasedSinceMs = 0L
            val h1World = camera.viewToWorld(hands.left.indexTip)
            val h2World = camera.viewToWorld(hands.right.indexTip)

            if (!twoHandTransformActive) {
                if (twoHandPendingStartMs == 0L) {
                    twoHandPendingStartMs = now
                }
                if ((now - twoHandPendingStartMs) >= TWO_HAND_CONFIRM_MS) {
                    val leftRay = camera.handPointToWorldRay(hands.left.indexTip)
                    val rightRay = camera.handPointToWorldRay(hands.right.indexTip)
                    val targetWin = findWindowHitByBothHands(leftRay, rightRay, camera)
                    if (targetWin != null) {
                        val hitL = camera.raycastWindowPlane(leftRay, targetWin)
                        val hitR = camera.raycastWindowPlane(rightRay, targetWin)
                        if (hitL != null && hitR != null) {
                            val gestureType = windowManager.classifyTwoHandLocalTouchpoints(
                                targetWin, hitL.localX, hitL.localY, hitR.localX, hitR.localY
                            )
                            if (windowManager.startTwoHandGestureWithType(targetWin.windowId, gestureType, h1World, h2World)) {
                                activeTwoHandWindowId = targetWin.windowId
                                activeTwoHandType = gestureType
                                twoHandTransformActive = true
                            }
                        }
                    }
                }
            } else {
                val winId = activeTwoHandWindowId
                if (winId != null) {
                    windowManager.updateTwoHandGesture(
                        windowId = winId,
                        hand1Pos = h1World,
                        hand2Pos = h2World,
                        lockRotationPosition = true, // Pure rotation: no unexpected depth drift!
                        smoothingAlpha = twoHandSmoothingAlpha
                    )
                }
            }
            pointerPinching = true
            wasPinchingLastFrame = false
            activeInteriorWindowId = null
        } else {
            twoHandPendingStartMs = 0L
            if (twoHandTransformActive) {
                if (twoHandReleasedSinceMs == 0L) {
                    twoHandReleasedSinceMs = now
                }
                if (isFistGrabbing || (now - twoHandReleasedSinceMs) >= TWO_HAND_RELEASE_DEBOUNCE_MS) {
                    activeTwoHandWindowId?.let { windowManager.endTwoHandGesture(it) }
                    twoHandTransformActive = false
                    activeTwoHandWindowId = null
                    activeTwoHandType = null
                    twoHandReleasedSinceMs = 0L
                }
            }

            // 6. Single-Hand Pointer, Window Interior Interaction & App Dock (NO single-hand corner resize)
            if (!isFistGrabbing && !twoHandTransformActive) {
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

        // Dispatch interior pointer event cleanly through the window's content surface seam
        interiorEvent?.let { ev ->
            windowManager.getWindow(ev.windowId)?.contentSurface?.onPointerEvent(
                action = ev.action,
                u = ev.u,
                v = ev.v,
                timestampMs = now
            )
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
            palmLookProgress = palmProgress,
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

    /**
     * Gate two-hand transforms so BOTH hands must actually aim within the target window's
     * expanded bounds ([TWO_HAND_WINDOW_HIT_PAD_METERS]), preventing accidental triggers in open air.
     */
    private fun findWindowHitByBothHands(
        leftRay: SpatialCamera.Ray3D,
        rightRay: SpatialCamera.Ray3D,
        camera: SpatialCamera
    ): SpatialWindowManager.SpatialWindow? {
        var best: SpatialWindowManager.SpatialWindow? = null
        var bestDist = Float.MAX_VALUE
        for (win in windowManager.getAllWindows()) {
            val hitL = camera.raycastWindowPlane(leftRay, win, padMeters = TWO_HAND_WINDOW_HIT_PAD_METERS) ?: continue
            val hitR = camera.raycastWindowPlane(rightRay, win, padMeters = TWO_HAND_WINDOW_HIT_PAD_METERS) ?: continue
            if (hitL.isInsideQuad && hitR.isInsideQuad) {
                val avgDist = (hitL.distance + hitR.distance) * 0.5f
                if (avgDist < bestDist) {
                    bestDist = avgDist
                    best = win
                }
            }
        }
        return best
    }

    private fun clearClaspClose() {
        isWindowCloseConfirming = false
        windowCloseProgress = 0f
        windowCloseTargetWindowId = null
        windowCloseStartMs = 0L
        claspLastValidMs = 0L
    }

    private fun processTwoHandClaspClose(hands: TrackedHandsFrame, now: Long): Boolean {
        val leftGrabbing = leftGrabState.isGrabbingWindow && leftGrabState.grabbedWindowId != null
        val rightGrabbing = rightGrabState.isGrabbingWindow && rightGrabState.grabbedWindowId != null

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
        val thumbOk = !requireThumbFacingForClaspClose || primaryHand.isThumbFacingUser

        val isClaspValidNow = bothTracked && bothFists && withinClaspDist && thumbOk

        // Occlusion tolerance: if user's second fist briefly occludes the primary fist during an active
        // close confirmation (one hand disappears while the other stays a fist), allow 200ms grace.
        val occludedGraceActive = isWindowCloseConfirming &&
            !bothTracked &&
            (primaryHand.isFist || secondaryHand.isFist) &&
            (now - claspLastValidMs) <= CLASP_OCCLUSION_GRACE_MS

        if (isClaspValidNow || occludedGraceActive) {
            if (isClaspValidNow) {
                claspLastValidMs = now
            }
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
                    activeGrabState.nonFistSinceMs = 0L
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
        now: Long,
        freezeTranslation: Boolean
    ) {
        if (!hand.isTracked) {
            // During active clasp-close occlusion grace, keep grab alive briefly!
            if (grabState.isGrabbingWindow && freezeTranslation) {
                return
            }
            if (grabState.isGrabbingWindow) {
                if (grabState.nonFistSinceMs == 0L) {
                    grabState.nonFistSinceMs = now
                }
                if ((now - grabState.nonFistSinceMs) >= GRAB_RELEASE_DEBOUNCE_MS) {
                    grabState.grabbedWindowId?.let { windowManager.endWindowGrabReposition(it) }
                    grabState.isGrabbingWindow = false
                    grabState.grabbedWindowId = null
                    grabState.nonFistSinceMs = 0L
                }
            }
            if (grabState.wasOpenOverWindowId != null && (now - grabState.lastArmedTimestampMs) > TOP_ARM_GRACE_MS) {
                grabState.wasOpenOverWindowId = null
            }
            return
        }

        val handWorldPos = camera.viewToWorld(hand.palmCenter)

        if (grabState.isGrabbingWindow) {
            val winId = grabState.grabbedWindowId
            val win = if (winId != null) windowManager.getWindow(winId) else null
            if (win == null) {
                grabState.isGrabbingWindow = false
                grabState.grabbedWindowId = null
                grabState.nonFistSinceMs = 0L
                return
            }

            if (!hand.isFist) {
                if (grabState.nonFistSinceMs == 0L) {
                    grabState.nonFistSinceMs = now
                }
                val releaseThreshold = if (hand.isOpen) 48L else GRAB_RELEASE_DEBOUNCE_MS
                if ((now - grabState.nonFistSinceMs) >= releaseThreshold) {
                    windowManager.endWindowGrabReposition(winId!!)
                    grabState.isGrabbingWindow = false
                    grabState.grabbedWindowId = null
                    grabState.nonFistSinceMs = 0L
                    if (hand.isOpen) {
                        val armedWin = findTopEdgeWindowUnderHand(hand, camera)
                        grabState.wasOpenOverWindowId = armedWin?.windowId
                        if (armedWin != null) grabState.lastArmedTimestampMs = now
                    }
                }
            } else {
                grabState.nonFistSinceMs = 0L
                if (!freezeTranslation) {
                    windowManager.updateWindowGrabReposition(
                        windowId = winId!!,
                        currentHandPos = handWorldPos,
                        enablePerspectiveScaling = enableFistGrabPerspectiveScaling,
                        xyGain = fistGrabXyGain,
                        zGain = fistGrabZGain,
                        smoothingAlpha = fistGrabSmoothingAlpha,
                        deadbandMeters = fistGrabDeadbandMeters
                    )
                }
            }
        } else {
            if (hand.isOpen) {
                val hitWin = findTopEdgeWindowUnderHand(hand, camera)
                if (hitWin != null) {
                    grabState.wasOpenOverWindowId = hitWin.windowId
                    grabState.lastArmedTimestampMs = now
                } else if (grabState.wasOpenOverWindowId != null && (now - grabState.lastArmedTimestampMs) > TOP_ARM_GRACE_MS) {
                    grabState.wasOpenOverWindowId = null
                }
            } else if (hand.isFist) {
                val targetWinId = grabState.wasOpenOverWindowId
                val armStillFresh = targetWinId != null && (now - grabState.lastArmedTimestampMs) <= TOP_ARM_GRACE_MS
                val grabbedByOther = otherGrabState.isGrabbingWindow && otherGrabState.grabbedWindowId == targetWinId
                if (armStillFresh && !grabbedByOther) {
                    if (windowManager.startWindowGrabReposition(targetWinId!!, handWorldPos)) {
                        grabState.isGrabbingWindow = true
                        grabState.grabbedWindowId = targetWinId
                        grabState.nonFistSinceMs = 0L
                    }
                }
                grabState.wasOpenOverWindowId = null
            } else {
                // Transitional half-closed pose while forming fist: preserve armed target for TOP_ARM_GRACE_MS!
                if (grabState.wasOpenOverWindowId != null && (now - grabState.lastArmedTimestampMs) > TOP_ARM_GRACE_MS) {
                    grabState.wasOpenOverWindowId = null
                }
            }
        }
    }

    private fun findTopEdgeWindowUnderHand(
        hand: HandSnapshot,
        camera: SpatialCamera
    ): SpatialWindowManager.SpatialWindow? {
        // Aim from palm center slightly lifted (+2.5cm toward knuckles) — natural visual anchor
        // that catches the top border reliably without letting a centered hand arm the top edge.
        val anchor = Vector3(hand.palmCenter.x, hand.palmCenter.y + 0.025f, hand.palmCenter.z)
        val ray = camera.handPointToWorldRay(anchor)
        return camera.raycastTopGrabEdge(
            ray,
            windowManager.getAllWindows(),
            TOP_GRAB_BAR_THICKNESS_METERS,
            TOP_GRAB_BAR_SLACK_METERS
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
