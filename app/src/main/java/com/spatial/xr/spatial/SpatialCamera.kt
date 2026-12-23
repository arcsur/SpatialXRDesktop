package com.spatial.xr.spatial

import com.spatial.xr.window.SpatialWindowManager.Quaternion
import com.spatial.xr.window.SpatialWindowManager.SpatialWindow
import com.spatial.xr.window.SpatialWindowManager.Vector3
import com.spatial.xr.window.WindowInputInjector
import kotlin.math.abs
import kotlin.math.sqrt

enum class PoseMode {
    HEAD_LOCKED,
    WORLD_LOCKED,
    FLOATING
}

/**
 * Single canonical 3D camera, perspective projection, and oriented-quad raycaster
 * shared by rendering, hand dot visualization, and interaction hit-testing.
 *
 * Guarantees 1:1 visual alignment between rendered windows and gesture hit zones,
 * including on 3D-rotated/tilted windows and (in Phase 4) 6DoF head-tracked views.
 */
class SpatialCamera(
    var viewportWidth: Float = 960f,
    var viewportHeight: Float = 1080f,
    var focalRatio: Float = 0.95f,
    var headPosition: Vector3 = Vector3(0f, 0f, 0f),
    var headOrientation: Quaternion = Quaternion.IDENTITY
) {
    data class Ray3D(
        val origin: Vector3,
        val direction: Vector3
    )

    data class WindowRayHit(
        val window: SpatialWindow,
        val distance: Float,
        val localX: Float,
        val localY: Float,
        val u: Float,
        val v: Float,
        val worldHit: Vector3,
        val isInsideQuad: Boolean
    )

    val focalPx: Float
        get() = viewportHeight * focalRatio

    fun rotateVector(v: Vector3, q: Quaternion): Vector3 {
        val tx = 2f * (q.y * v.z - q.z * v.y)
        val ty = 2f * (q.z * v.x - q.x * v.z)
        val tz = 2f * (q.x * v.y - q.y * v.x)
        return Vector3(
            v.x + q.w * tx + (q.y * tz - q.z * ty),
            v.y + q.w * ty + (q.z * tx - q.x * tz),
            v.z + q.w * tz + (q.x * ty - q.y * tx)
        )
    }

    /** Reset head pose to origin looking down -Z (used in HEAD_LOCKED mode or after origin reset). */
    fun resetHeadPose() {
        headPosition = Vector3(0f, 0f, 0f)
        headOrientation = Quaternion.IDENTITY
    }

    /**
     * Apply a 7-float Carina OpenGL pose `[px, py, pz, qw, qx, qy, qz]` after validating
     * finite numbers and normalizing the quaternion. Returns false if the sample is invalid.
     */
    fun applyCarinaPose(pose7: FloatArray): Boolean {
        if (pose7.size < 7) return false
        for (i in 0 until 7) {
            if (!pose7[i].isFinite()) return false
        }
        val qw = pose7[3]
        val qx = pose7[4]
        val qy = pose7[5]
        val qz = pose7[6]
        val norm = sqrt(qw * qw + qx * qx + qy * qy + qz * qz)
        if (norm < 0.1f) return false
        headPosition = Vector3(pose7[0], pose7[1], pose7[2])
        headOrientation = Quaternion(qw / norm, qx / norm, qy / norm, qz / norm)
        return true
    }

    /** True when [worldPt] lies strictly in front of the near plane in camera view space. */
    fun isWorldPointInFront(worldPt: Vector3, nearPlaneMeters: Float = 0.10f): Boolean {
        return worldToView(worldPt).z < -nearPlaneMeters
    }

    /** Transform a world-space point into head/view-local space (camera at origin looking down -Z). */
    fun worldToView(worldPt: Vector3): Vector3 {
        val delta = worldPt - headPosition
        return rotateVector(delta, headOrientation.conjugate())
    }

    /** Transform a head/view-local point (such as glasses-camera hand coordinates) into world space. */
    fun viewToWorld(viewPt: Vector3): Vector3 {
        return headPosition + rotateVector(viewPt, headOrientation)
    }

    /** Transform a head/view-local direction vector into world space. */
    fun viewDirToWorld(viewDir: Vector3): Vector3 {
        return rotateVector(viewDir, headOrientation).normalized()
    }

    /**
     * Project a world-space 3D point onto a single eye canvas centered at (cx, cy).
     * Shared by both window corner projection and hand tracking dot projection.
     */
    fun projectWorldToEye(
        worldPt: Vector3,
        cx: Float,
        cy: Float,
        ipdOffsetPx: Float = 0f
    ): Pair<Float, Float> {
        val vp = worldToView(worldPt)
        val zDepth = abs(vp.z).coerceAtLeast(0.25f)
        val parallax = (ipdOffsetPx * 1.2f) / zDepth
        val sx = cx + (vp.x / zDepth) * focalPx + parallax
        val sy = cy - (vp.y / zDepth) * focalPx
        return Pair(sx, sy)
    }

    /**
     * Project a world-space 3D point to normalized viewport coordinates [0..1] x [0..1]
     * using the exact same pinhole focal length as [projectWorldToEye].
     */
    fun projectWorldToNorm(worldPt: Vector3): Pair<Float, Float> {
        val w = viewportWidth.coerceAtLeast(1f)
        val h = viewportHeight.coerceAtLeast(1f)
        val (sx, sy) = projectWorldToEye(worldPt, w * 0.5f, h * 0.5f, ipdOffsetPx = 0f)
        return Pair((sx / w).coerceIn(0f, 1f), (sy / h).coerceIn(0f, 1f))
    }

    /**
     * Cast a 3D ray from the user's head origin through a view-space hand point.
     * Intersecting this ray with a window at Z=-1.2m yields the exact point on the
     * window that the user sees their fingertip visually overlapping.
     */
    fun handPointToWorldRay(viewSpaceHandPt: Vector3): Ray3D {
        val worldPt = viewToWorld(viewSpaceHandPt)
        val dir = (worldPt - headPosition).normalized()
        return Ray3D(origin = headPosition, direction = dir)
    }

    /**
     * Cast a 3D ray from a normalized screen coordinate [0..1] x [0..1] into world space.
     */
    fun screenNormToWorldRay(normX: Float, normY: Float): Ray3D {
        val w = viewportWidth.coerceAtLeast(1f)
        val h = viewportHeight.coerceAtLeast(1f)
        val dxPx = (normX - 0.5f) * w
        val dyPx = (0.5f - normY) * h
        val viewDir = Vector3(dxPx / focalPx, dyPx / focalPx, -1f).normalized()
        return Ray3D(origin = headPosition, direction = viewDirToWorld(viewDir))
    }

    /**
     * Intersect a 3D world ray with an arbitrarily oriented [SpatialWindow] plane (local Z = 0).
     * Returns null only if the ray is parallel to or pointing away from the window plane.
     */
    fun raycastWindowPlane(ray: Ray3D, window: SpatialWindow, padMeters: Float = 0f): WindowRayHit? {
        val invQ = window.orientation.conjugate()
        val localOrigin = rotateVector(ray.origin - window.position, invQ)
        val localDir = rotateVector(ray.direction, invQ)

        if (abs(localDir.z) < 1e-5f) return null
        val t = -localOrigin.z / localDir.z
        if (t <= 0.05f) return null

        val localX = localOrigin.x + t * localDir.x
        val localY = localOrigin.y + t * localDir.y

        val halfW = window.widthMeters * 0.5f
        val halfH = window.heightMeters * 0.5f
        val isInside = abs(localX) <= (halfW + padMeters) && abs(localY) <= (halfH + padMeters)

        val u = ((localX + halfW) / window.widthMeters).coerceIn(0f, 1f)
        val v = (1f - (localY + halfH) / window.heightMeters).coerceIn(0f, 1f)

        val worldHit = Vector3(
            ray.origin.x + t * ray.direction.x,
            ray.origin.y + t * ray.direction.y,
            ray.origin.z + t * ray.direction.z
        )

        return WindowRayHit(
            window = window,
            distance = t,
            localX = localX,
            localY = localY,
            u = u,
            v = v,
            worldHit = worldHit,
            isInsideQuad = isInside
        )
    }

    /** Return nearest window hit whose quad interior (plus optional [padMeters]) contains the ray hit. */
    fun raycastWindows(
        ray: Ray3D,
        windows: Collection<SpatialWindow>,
        padMeters: Float = 0f
    ): WindowRayHit? {
        var best: WindowRayHit? = null
        for (win in windows) {
            val hit = raycastWindowPlane(ray, win, padMeters) ?: continue
            if (hit.isInsideQuad && (best == null || hit.distance < best.distance)) {
                best = hit
            }
        }
        return best
    }

    /** Return nearest window whose top grab edge (with generous slack) is hit by the ray. */
    fun raycastTopGrabEdge(
        ray: Ray3D,
        windows: Collection<SpatialWindow>,
        barThicknessMeters: Float = 0.16f,
        slackMeters: Float = 0.20f
    ): WindowRayHit? {
        var best: WindowRayHit? = null
        for (win in windows) {
            val hit = raycastWindowPlane(ray, win, padMeters = slackMeters) ?: continue
            val isTop = WindowInputInjector.isTopGrabBarHitWithSlack(
                localX = hit.localX,
                localY = hit.localY,
                quadWidthMeters = win.widthMeters,
                quadHeightMeters = win.heightMeters,
                barThicknessMeters = barThicknessMeters,
                slackMeters = slackMeters
            )
            if (isTop && (best == null || hit.distance < best.distance)) {
                best = hit
            }
        }
        return best
    }

    /**
     * Find best window for a two-hand gesture using midpoint ray intersection first,
     * falling back to smallest angular distance from the midpoint ray.
     */
    fun findBestWindowForRay(ray: Ray3D, windows: Collection<SpatialWindow>): SpatialWindow? {
        if (windows.isEmpty()) return null
        val directHit = raycastWindows(ray, windows, padMeters = 0.25f)
        if (directHit != null) return directHit.window

        var bestWin: SpatialWindow? = null
        var bestDot = -Float.MAX_VALUE
        for (win in windows) {
            val toWin = (win.position - ray.origin).normalized()
            val alignment = toWin.dot(ray.direction)
            if (alignment > bestDot) {
                bestDot = alignment
                bestWin = win
            }
        }
        return bestWin
    }
}
