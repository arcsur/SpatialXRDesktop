package com.spatial.xr.tracking

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import com.spatial.xr.bridge.NativeBridge
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class MediaPipeHandTracker(
    private val context: Context,
    val config: TrackingConfig = TrackingConfig(),
    private val traceRecorder: TraceRecorder? = null
) {

    companion object {
        private const val TAG = "MediaPipeHandTracker"
        private const val MODEL_PATH = "models/hand_landmarker.task"
    }

    data class Diagnostics(
        val lastLatencyMs: Float = 0f,
        val stereoHitPct: Float = 0f
    )

    private var handLandmarker: HandLandmarker? = null
    private val isInitialized = AtomicBoolean(false)
    private var lastTimestampMs = 0L

    // Correlate MediaPipe async timestampMs -> Carina stereo frame sequence + enqueue time
    private val pendingFrameSeq = ConcurrentHashMap<Long, Int>()
    private val pendingEnqueueMs = ConcurrentHashMap<Long, Long>()

    // Reusable buffers for grayscale to ARGB conversion
    private var cachedBitmap: Bitmap? = null
    private var pixelBuffer: IntArray? = null

    private val handAssignment = HandAssignment(config)

    // Single-stage depth fusion (plausibility-gated stereo + monocular anchor) & One-Euro joint filters
    private val leftDepthFusion = DepthFusion(config)
    private val rightDepthFusion = DepthFusion(config)
    private val leftJointFilters = Array(21) {
        OneEuroFilter3D(config.jointMinCutoffHz, config.jointBeta, config.jointDCutoffHz, config.snapJumpMeters)
    }
    private val rightJointFilters = Array(21) {
        OneEuroFilter3D(config.jointMinCutoffHz, config.jointBeta, config.jointDCutoffHz, config.snapJumpMeters)
    }

    private var wasLeftTracked = false
    private var wasRightTracked = false
    private var leftMissedFrames = 0
    private var rightMissedFrames = 0
    private val maxMissedGraceFrames = 3
    private var lastLeftNormX = 0.30f
    private var lastLeftNormY = 0.50f
    private var lastRightNormX = 0.70f
    private var lastRightNormY = 0.50f

    @Volatile private var lastLatencyMs: Float = 0f
    private var stereoAttempts: Long = 0L
    private var stereoHits: Long = 0L
    @Volatile private var stereoHitPct: Float = 0f

    init {
        initializeLandmarker()
    }

    fun getDiagnostics(): Diagnostics = Diagnostics(lastLatencyMs, stereoHitPct)

    private fun initializeLandmarker() {
        try {
            val baseOptions = try {
                BaseOptions.builder()
                    .setModelAssetPath(MODEL_PATH)
                    .setDelegate(Delegate.GPU)
                    .build()
            } catch (e: Exception) {
                Log.w(TAG, "GPU delegate unavailable, using CPU: ${e.message}")
                BaseOptions.builder()
                    .setModelAssetPath(MODEL_PATH)
                    .setDelegate(Delegate.CPU)
                    .build()
            }

            val options = HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setNumHands(2)
                .setMinHandDetectionConfidence(0.22f)
                .setMinTrackingConfidence(0.18f)
                .setMinHandPresenceConfidence(0.18f)
                .setResultListener { result, mpImage ->
                    onHandLandmarkerResult(result, mpImage)
                }
                .setErrorListener { error ->
                    Log.e(TAG, "MediaPipe Landmarker error: ${error.message}")
                }
                .build()

            handLandmarker = HandLandmarker.createFromOptions(context, options)
            isInitialized.set(true)
            Log.i(TAG, "MediaPipe HandLandmarker initialized successfully with model: $MODEL_PATH")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize MediaPipe HandLandmarker: ${e.message}", e)
        }
    }

    fun isReady(): Boolean = isInitialized.get() && handLandmarker != null

    private var frameDumpCount = 0

    /**
     * Process a grayscale Y-plane camera frame from VITURE Carina tracking camera.
     * [frameSequence] links MediaPipe's async callback back to the exact stereo frame pair in C++.
     */
    fun processGrayscaleFrame(width: Int, height: Int, yPlane: ByteArray, frameSequence: Int = -1) {
        if (!isReady()) return

        val enqueueMs = SystemClock.uptimeMillis()
        var timestampMs = enqueueMs
        if (timestampMs <= lastTimestampMs) {
            timestampMs = lastTimestampMs + 1
        }
        lastTimestampMs = timestampMs

        if (pendingFrameSeq.size > 32) {
            pendingFrameSeq.clear()
            pendingEnqueueMs.clear()
        }
        if (frameSequence > 0) {
            pendingFrameSeq[timestampMs] = frameSequence
        }
        pendingEnqueueMs[timestampMs] = enqueueMs

        try {
            var bitmap = cachedBitmap
            var pixels = pixelBuffer
            if (bitmap == null || bitmap.width != width || bitmap.height != height) {
                bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                cachedBitmap = bitmap
                pixels = IntArray(width * height)
                pixelBuffer = pixels
            }

            val totalPixels = width * height
            val currentPixels = pixels ?: IntArray(totalPixels).also {
                pixels = it
                pixelBuffer = it
            }
            val limit = minOf(totalPixels, yPlane.size)

            // Fast 256-bin histogram ignoring black fisheye vignette corners (y <= 12)
            val hist = IntArray(256)
            var sampleCount = 0
            for (i in 0 until limit step 4) {
                val yv = yPlane[i].toInt() and 0xFF
                if (yv > 12) {
                    hist[yv]++
                    sampleCount++
                }
            }
            if (sampleCount < 64) {
                sampleCount = 1
                hist[128] = 1
            }

            // Percentile stretch (2nd to 98th percentile) + gamma lift (0.78) to boost shaded right-edge hands
            val lowThreshold = (sampleCount * 0.02f).toInt()
            val highThreshold = (sampleCount * 0.98f).toInt()

            var acc = 0
            var pLow = 0
            for (i in 0 until 256) {
                acc += hist[i]
                if (acc >= lowThreshold) {
                    pLow = i
                    break
                }
            }
            acc = 0
            var pHigh = 255
            for (i in 255 downTo 0) {
                acc += hist[i]
                if (acc >= (sampleCount - highThreshold)) {
                    pHigh = i
                    break
                }
            }

            val range = maxOf(1, pHigh - pLow)
            val lut = IntArray(256)
            for (i in 0 until 256) {
                val norm = ((i - pLow).toFloat() / range.toFloat()).coerceIn(0f, 1f)
                val lifted = Math.pow(norm.toDouble(), 0.78).toFloat()
                val scaled = (lifted * 255f).toInt().coerceIn(0, 255)
                lut[i] = -0x1000000 or (scaled shl 16) or (scaled shl 8) or scaled
            }

            // Apply LUT with gentle right-edge vignette lift (up to +18% past x=0.60w) to help
            // MediaPipe lock the user's Right hand in the dim rim of the Left-temple fisheye camera.
            val liftStartCol = (width * 3) / 5
            val liftSpan = maxOf(1, width - liftStartCol)
            var idx = 0
            for (row in 0 until height) {
                for (col in 0 until width) {
                    if (idx >= limit) break
                    var v = yPlane[idx].toInt() and 0xFF
                    if (col > liftStartCol && v > 12) {
                        val boost = 1.0f + 0.18f * (col - liftStartCol).toFloat() / liftSpan.toFloat()
                        v = (v * boost).toInt().coerceAtMost(255)
                    }
                    currentPixels[idx] = lut[v]
                    idx++
                }
            }

            bitmap.setPixels(currentPixels, 0, width, 0, 0, width, height)

            if (++frameDumpCount % 75 == 0) {
                try {
                    val file = java.io.File("/sdcard/Download/carina_frame_latest.png")
                    val tmpFile = java.io.File("/sdcard/Download/carina_frame_latest.tmp")
                    java.io.FileOutputStream(tmpFile).use { out ->
                        bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
                    }
                    tmpFile.renameTo(file)
                } catch (_: Exception) {}
            }

            val mpImage: MPImage = BitmapImageBuilder(bitmap).build()
            handLandmarker?.detectAsync(mpImage, timestampMs)
        } catch (e: Exception) {
            Log.w(TAG, "Frame processing error: ${e.message}")
        }
    }

    fun processBitmap(bitmap: Bitmap) {
        if (!isReady()) return

        var timestampMs = SystemClock.uptimeMillis()
        if (timestampMs <= lastTimestampMs) {
            timestampMs = lastTimestampMs + 1
        }
        lastTimestampMs = timestampMs
        pendingEnqueueMs[timestampMs] = timestampMs

        try {
            val mpImage: MPImage = BitmapImageBuilder(bitmap).build()
            handLandmarker?.detectAsync(mpImage, timestampMs)
        } catch (e: Exception) {
            Log.w(TAG, "Bitmap processing error: ${e.message}")
        }
    }

    private var detectionCount = 0
    private var totalResultFrames = 0

    private fun resetHandFilters(isLeft: Boolean) {
        if (isLeft) {
            leftDepthFusion.reset()
            for (f in leftJointFilters) f.reset()
            wasLeftTracked = false
        } else {
            rightDepthFusion.reset()
            for (f in rightJointFilters) f.reset()
            wasRightTracked = false
        }
    }

    private fun onHandLandmarkerResult(result: HandLandmarkerResult, @Suppress("UNUSED_PARAMETER") mpImage: MPImage) {
        val resultTsMs = result.timestampMs()
        val frameSequence = pendingFrameSeq.remove(resultTsMs) ?: -1
        val enqueueMs = pendingEnqueueMs.remove(resultTsMs)
        if (enqueueMs != null) {
            lastLatencyMs = (SystemClock.uptimeMillis() - enqueueMs).coerceAtLeast(0L).toFloat()
        }
        val timestampSec = resultTsMs / 1000.0

        val landmarksList = result.landmarks()
        val worldLandmarksList = result.worldLandmarks()
        val handednesses = result.handednesses()

        totalResultFrames++
        if (totalResultFrames % 60 == 1) {
            Log.i(TAG, "MediaPipe inference #$totalResultFrames: hands=${landmarksList.size}, lat=${lastLatencyMs}ms, stereo=${stereoHitPct.toInt()}%")
        }

        if (landmarksList.isNotEmpty()) {
            detectionCount++
            if (detectionCount == 1 || detectionCount % 60 == 0) {
                Log.i(TAG, "MediaPipe detected ${landmarksList.size} hand(s) #$detectionCount")
            }
        }

        val numHands = landmarksList.size
        if (numHands == 0) {
            if (wasLeftTracked && ++leftMissedFrames > maxMissedGraceFrames) {
                NativeBridge.nativeResetHand(isLeft = true)
                resetHandFilters(isLeft = true)
                leftMissedFrames = 0
            }
            if (wasRightTracked && ++rightMissedFrames > maxMissedGraceFrames) {
                NativeBridge.nativeResetHand(isLeft = false)
                resetHandFilters(isLeft = false)
                rightMissedFrames = 0
            }
            if (!wasLeftTracked && !wasRightTracked) {
                handAssignment.assign(emptyList())
            }
            if (traceRecorder?.isRecording() == true) {
                traceRecorder.record(HandTraceFormat.HandTraceRecord(timestampMs = resultTsMs, frameSeq = frameSequence))
            }
            return
        }

        val candidates = ArrayList<HandAssignment.HandCandidate>(numHands)
        for (i in 0 until numHands) {
            val landmarks = landmarksList[i]
            val wrist = landmarks[0]
            val middleMcp = landmarks.getOrNull(9) ?: landmarks.getOrNull(5) ?: wrist
            val centerX = (wrist.x() + middleMcp.x()) * 0.5f
            val centerY = (wrist.y() + middleMcp.y()) * 0.5f

            val handednessCategory = handednesses.getOrNull(i)?.firstOrNull()
            val egocentricIsLeft = HandAssignment.mediaPipeLabelToEgocentricIsLeft(handednessCategory?.categoryName())
            val score = handednessCategory?.score() ?: 0.9f
            candidates.add(HandAssignment.HandCandidate(i, centerX, centerY, egocentricIsLeft, score))
        }

        val assigned = handAssignment.assign(candidates)

        var recordedLeftJoints: FloatArray? = null
        var recordedRightJoints: FloatArray? = null
        var recordedLeftDepth = 0f
        var recordedRightDepth = 0f
        var recordedLeftConf = 0f
        var recordedRightConf = 0f

        val leftCand = assigned.left
        val rightCand = assigned.right

        // Prevent single-hand L<->R label flips from creating a 3-frame ghost duplicate:
        // if MediaPipe only saw 1 hand and it sits near the other hand's last position, reset the other immediately!
        if (numHands == 1) {
            if (leftCand != null && wasRightTracked) {
                val d = kotlin.math.hypot(leftCand.centerX - lastRightNormX, leftCand.centerY - lastRightNormY)
                if (d < 0.28f) {
                    NativeBridge.nativeResetHand(isLeft = false)
                    resetHandFilters(isLeft = false)
                    rightMissedFrames = 0
                }
            } else if (rightCand != null && wasLeftTracked) {
                val d = kotlin.math.hypot(rightCand.centerX - lastLeftNormX, rightCand.centerY - lastLeftNormY)
                if (d < 0.28f) {
                    NativeBridge.nativeResetHand(isLeft = true)
                    resetHandFilters(isLeft = true)
                    leftMissedFrames = 0
                }
            }
        }

        if (leftCand != null) {
            leftMissedFrames = 0
            lastLeftNormX = leftCand.centerX
            lastLeftNormY = leftCand.centerY
            val idx = leftCand.handIndex
            val landmarks = landmarksList[idx]
            val worldLandmarks = if (idx < worldLandmarksList.size) worldLandmarksList[idx] else null
            val (joints, stereoDepth) = processSingleHand(
                isLeft = true,
                landmarks = landmarks,
                worldLandmarks = worldLandmarks,
                confidence = leftCand.confidence,
                frameSequence = frameSequence,
                timestampSec = timestampSec
            )
            recordedLeftJoints = joints
            recordedLeftDepth = stereoDepth
            recordedLeftConf = leftCand.confidence
        } else if (wasLeftTracked && ++leftMissedFrames > maxMissedGraceFrames) {
            NativeBridge.nativeResetHand(isLeft = true)
            resetHandFilters(isLeft = true)
            leftMissedFrames = 0
        }

        if (rightCand != null) {
            rightMissedFrames = 0
            lastRightNormX = rightCand.centerX
            lastRightNormY = rightCand.centerY
            val idx = rightCand.handIndex
            val landmarks = landmarksList[idx]
            val worldLandmarks = if (idx < worldLandmarksList.size) worldLandmarksList[idx] else null
            val (joints, stereoDepth) = processSingleHand(
                isLeft = false,
                landmarks = landmarks,
                worldLandmarks = worldLandmarks,
                confidence = rightCand.confidence,
                frameSequence = frameSequence,
                timestampSec = timestampSec
            )
            recordedRightJoints = joints
            recordedRightDepth = stereoDepth
            recordedRightConf = rightCand.confidence
        } else if (wasRightTracked && ++rightMissedFrames > maxMissedGraceFrames) {
            NativeBridge.nativeResetHand(isLeft = false)
            resetHandFilters(isLeft = false)
            rightMissedFrames = 0
        }

        if (traceRecorder?.isRecording() == true) {
            var headPose: FloatArray? = null
            if (NativeBridge.isNativeLoaded()) {
                val p = FloatArray(7)
                if (NativeBridge.nativeGetLatestPose(p)) {
                    headPose = p
                }
            }
            traceRecorder.record(
                HandTraceFormat.HandTraceRecord(
                    timestampMs = resultTsMs,
                    frameSeq = frameSequence,
                    leftJoints63 = recordedLeftJoints,
                    rightJoints63 = recordedRightJoints,
                    leftConfidence = recordedLeftConf,
                    rightConfidence = recordedRightConf,
                    leftStereoDepth = recordedLeftDepth,
                    rightStereoDepth = recordedRightDepth,
                    headPose7 = headPose
                )
            )
        }
    }

    private fun processSingleHand(
        isLeft: Boolean,
        landmarks: List<com.google.mediapipe.tasks.components.containers.NormalizedLandmark>,
        worldLandmarks: List<com.google.mediapipe.tasks.components.containers.Landmark>?,
        confidence: Float,
        frameSequence: Int,
        timestampSec: Double
    ): Pair<FloatArray, Float> {
        val wrist = landmarks[0]
        val normX = wrist.x()
        val normY = wrist.y()
        val middleMcp = landmarks.getOrNull(9) ?: landmarks.getOrNull(5) ?: wrist

        // 1. Primary depth: timestamp-synchronized binocular stereoscopic disparity in C++
        val stereoDepth = if (NativeBridge.isNativeLoaded()) {
            stereoAttempts++
            NativeBridge.nativeComputeStereoDepthForSequence(
                frameSequence,
                normX, normY,
                middleMcp.x(), middleMcp.y(),
                config.stereoMaxAvgSad
            )
        } else {
            0.0f
        }

        // 2. Rock-steady monocular palm-span anchor calibrated to Carina wide-angle fisheye
        // (live traces: median rawPalmSpan ~0.090 at 0.50m arm reach -> k = 0.046m)
        val spanDx = middleMcp.x() - wrist.x()
        val spanDy = middleMcp.y() - wrist.y()
        val rawPalmSpan = Math.sqrt((spanDx * spanDx + spanDy * spanDy).toDouble()).toFloat().coerceIn(0.04f, 0.45f)
        val fallbackDepth = -(0.046f / rawPalmSpan).coerceIn(0.25f, 1.05f)

        val depthFusion = if (isLeft) leftDepthFusion else rightDepthFusion
        val (baseZ, usedStereo) = depthFusion.update(stereoDepth, fallbackDepth, timestampSec)
        if (usedStereo) stereoHits++
        if (stereoAttempts > 0) {
            stereoHitPct = (stereoHits * 100f) / stereoAttempts
        }

        // Metric spatial origin compensated for Left-temple Carina camera horizontal parallax (~0.58)
        val absZ = Math.abs(baseZ)
        val baseSpatialX = (normX - HandAssignment.CAMERA_CENTER_X) * absZ * 1.30f
        val baseSpatialY = (0.5f - normY) * absZ * 1.00f

        val rawJoints = FloatArray(21 * 3)
        for (j in 0 until 21) {
            if (worldLandmarks != null && j < worldLandmarks.size) {
                val w = worldLandmarks[j]
                rawJoints[j * 3 + 0] = baseSpatialX + w.x()
                rawJoints[j * 3 + 1] = baseSpatialY - w.y()
                rawJoints[j * 3 + 2] = baseZ + w.z()
            } else {
                val l = landmarks[j]
                rawJoints[j * 3 + 0] = (l.x() - HandAssignment.CAMERA_CENTER_X) * absZ * 1.30f
                rawJoints[j * 3 + 1] = (0.5f - l.y()) * absZ * 1.00f
                rawJoints[j * 3 + 2] = baseZ + (l.z() * 0.15f)
            }
        }

        // Single-stage One-Euro filter across all 21 3D joints
        val jointFilters = if (isLeft) leftJointFilters else rightJointFilters
        val filteredJoints = FloatArray(21 * 3)
        for (j in 0 until 21) {
            val f = jointFilters[j]
            f.updateParams(config.jointMinCutoffHz, config.jointBeta, config.jointDCutoffHz, config.snapJumpMeters)
            f.filterInto(
                rawJoints[j * 3 + 0],
                rawJoints[j * 3 + 1],
                rawJoints[j * 3 + 2],
                timestampSec,
                filteredJoints,
                j * 3
            )
        }

        if (isLeft) wasLeftTracked = true else wasRightTracked = true
        NativeBridge.nativeUpdateHandJoints(isLeft, filteredJoints, confidence)
        return Pair(filteredJoints, stereoDepth)
    }

    fun close() {
        isInitialized.set(false)
        try {
            handLandmarker?.close()
        } catch (_: Exception) {}
        handLandmarker = null
        cachedBitmap?.recycle()
        cachedBitmap = null
        pixelBuffer = null
        pendingFrameSeq.clear()
        pendingEnqueueMs.clear()
    }
}
