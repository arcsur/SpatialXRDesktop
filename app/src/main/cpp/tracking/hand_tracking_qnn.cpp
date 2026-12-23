#include "hand_tracking_qnn.hpp"
#include <cmath>

namespace spatial::tracking {

HandTrackingQnn::HandTrackingQnn() = default;

HandTrackingQnn::~HandTrackingQnn() = default;

bool HandTrackingQnn::initialize(const std::string& /*palmModelPath*/, const std::string& /*landmarkModelPath*/) {
    initialized_ = true;
    leftPinching_ = false;
    rightPinching_ = false;
    leftFist_ = false;
    rightFist_ = false;
    leftOpenHand_ = false;
    rightOpenHand_ = false;
    return true;
}

void HandTrackingQnn::updateHandJoints(bool isLeft, const std::array<Joint3D, JOINT_COUNT>& joints, float confidence) {
    HandSkeleton& hand = isLeft ? leftHand_ : rightHand_;
    hand.isTracked = (confidence > 0.3f);
    hand.isLeft = isLeft;
    hand.trackingConfidence = confidence;

    if (!hand.isTracked) return;

    // Single-stage temporal filtering (One-Euro Filter) runs upstream in HandPipeline;
    // store filtered metric joints directly to eliminate cascaded phase lag.
    hand.joints = joints;
}

void HandTrackingQnn::resetHand(bool isLeft) {
    HandSkeleton& hand = isLeft ? leftHand_ : rightHand_;
    hand.isTracked = false;
    hand.trackingConfidence = 0.0f;
    if (isLeft) {
        leftPinching_ = false;
        leftFist_ = false;
        leftOpenHand_ = false;
    } else {
        rightPinching_ = false;
        rightFist_ = false;
        rightOpenHand_ = false;
    }
}

bool HandTrackingQnn::getThumbAndIndexPositions(
    bool isLeft,
    float& thumbX, float& thumbY, float& thumbZ,
    float& indexX, float& indexY, float& indexZ
) const {
    const HandSkeleton& hand = isLeft ? leftHand_ : rightHand_;
    if (!hand.isTracked) return false;

    const auto& thumb = hand.joints[THUMB_TIP];
    const auto& index = hand.joints[INDEX_FINGER_TIP];

    thumbX = thumb.x;
    thumbY = thumb.y;
    thumbZ = thumb.z;

    indexX = index.x;
    indexY = index.y;
    indexZ = index.z;

    return true;
}

bool HandTrackingQnn::processCameraFrame(int width, int height, const uint8_t* yPlane, const uint8_t* uvPlane) {
    if (!yPlane || width <= 0 || height <= 0) return false;

    // Scan lower 75% of frame where hands naturally appear in AR glasses FOV
    int startY = height / 4;
    int minHandPixels = (width * height) / 120; // At least ~0.8% of pixels

    auto detectHandOnSide = [&](bool isLeft) {
        int startX = isLeft ? 0 : width / 2;
        int endX = isLeft ? width / 2 : width;

        int count = 0;
        int64_t sumX = 0, sumY = 0;
        int minY = height, maxY = 0;
        int minX = endX, maxX = startX;
        int tipX = startX, tipY = height;

        // Subsample step for speed
        const int step = 4;
        for (int y = startY; y < height; y += step) {
            for (int x = startX; x < endX; x += step) {
                uint8_t yVal = yPlane[y * width + x];
                bool isSkin = false;

                if (uvPlane) {
                    // YUV420 semi-planar UV check
                    int uvIndex = (y / 2) * width + (x / 2) * 2;
                    uint8_t u = uvPlane[uvIndex];
                    uint8_t v = uvPlane[uvIndex + 1];
                    isSkin = (yVal > 40 && u >= 75 && u <= 135 && v >= 130 && v <= 180);
                } else {
                    // Grayscale intensity thresholding for foreground hands
                    isSkin = (yVal > 60 && yVal < 240);
                }

                if (isSkin) {
                    count++;
                    sumX += x;
                    sumY += y;
                    if (y < minY) {
                        minY = y;
                        tipX = x;
                        tipY = y;
                    }
                    if (y > maxY) maxY = y;
                    if (x < minX) minX = x;
                    if (x > maxX) maxX = x;
                }
            }
        }

        HandSkeleton& hand = isLeft ? leftHand_ : rightHand_;
        if (count >= (minHandPixels / (step * step))) {
            float cx = static_cast<float>(sumX) / count;
            float cy = static_cast<float>(sumY) / count;

            // Map camera pixels to metric 3D space in front of glasses
            auto to3D = [&](float px, float py) -> Joint3D {
                float normX = (px - width * 0.5f) / (width * 0.5f);
                float normY = (height * 0.5f - py) / (height * 0.5f);
                return {
                    normX * 0.28f, // +/- 28cm field
                    normY * 0.22f, // +/- 22cm field
                    -0.50f,        // 50cm in front of eyes
                    1.0f
                };
            };

            std::array<Joint3D, JOINT_COUNT> joints{};
            // Base of palm / wrist
            joints[WRIST] = to3D(cx, static_cast<float>(maxY));
            // Index finger MCP and TIP
            joints[INDEX_FINGER_MCP] = to3D(cx, cy - 25.0f);
            joints[INDEX_FINGER_TIP] = to3D(static_cast<float>(tipX), static_cast<float>(tipY));

            // Thumb MCP and TIP (thumb extends outward laterally)
            float thumbX = isLeft ? static_cast<float>(maxX) : static_cast<float>(minX);
            joints[THUMB_MCP] = to3D(cx + (isLeft ? 20.0f : -20.0f), cy);
            joints[THUMB_TIP] = to3D(thumbX, cy - 10.0f);

            // Pinky MCP (opposite side of palm from thumb)
            float pinkyX = isLeft ? static_cast<float>(minX) : static_cast<float>(maxX);
            joints[PINKY_MCP] = to3D(pinkyX, cy);
            joints[PINKY_TIP] = to3D(pinkyX, cy - 20.0f);

            // Middle and ring fingers for completeness
            joints[MIDDLE_FINGER_MCP] = to3D(cx, cy - 20.0f);
            joints[MIDDLE_FINGER_TIP] = to3D(cx, static_cast<float>(minY) - 5.0f);
            joints[RING_FINGER_MCP] = to3D(cx + (isLeft ? -10.0f : 10.0f), cy - 20.0f);
            joints[RING_FINGER_TIP] = to3D(cx + (isLeft ? -10.0f : 10.0f), static_cast<float>(minY));

            auto interp = [](const Joint3D& a, const Joint3D& b, float t) -> Joint3D {
                return { a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t, a.z + (b.z - a.z) * t, 1.0f };
            };
            joints[INDEX_FINGER_PIP] = interp(joints[INDEX_FINGER_MCP], joints[INDEX_FINGER_TIP], 0.45f);
            joints[INDEX_FINGER_DIP] = interp(joints[INDEX_FINGER_MCP], joints[INDEX_FINGER_TIP], 0.75f);
            joints[MIDDLE_FINGER_PIP] = interp(joints[MIDDLE_FINGER_MCP], joints[MIDDLE_FINGER_TIP], 0.45f);
            joints[MIDDLE_FINGER_DIP] = interp(joints[MIDDLE_FINGER_MCP], joints[MIDDLE_FINGER_TIP], 0.75f);
            joints[RING_FINGER_PIP] = interp(joints[RING_FINGER_MCP], joints[RING_FINGER_TIP], 0.45f);
            joints[RING_FINGER_DIP] = interp(joints[RING_FINGER_MCP], joints[RING_FINGER_TIP], 0.75f);
            joints[PINKY_PIP] = interp(joints[PINKY_MCP], joints[PINKY_TIP], 0.45f);
            joints[PINKY_DIP] = interp(joints[PINKY_MCP], joints[PINKY_TIP], 0.75f);

            updateHandJoints(isLeft, joints, 0.95f);
            updateFistGesture(isLeft);
            updatePinchGesture(isLeft);
        } else {
            hand.isTracked = false;
        }
    };

    detectHandOnSide(true);  // Left Hand
    detectHandOnSide(false); // Right Hand

    return true;
}

float HandTrackingQnn::euclideanDistance(const Joint3D& a, const Joint3D& b) {
    float dx = a.x - b.x;
    float dy = a.y - b.y;
    float dz = a.z - b.z;
    return std::sqrt(dx * dx + dy * dy + dz * dz);
}

std::array<float, 3> HandTrackingQnn::computeCrossProduct(const std::array<float, 3>& a, const std::array<float, 3>& b) {
    return {
        a[1] * b[2] - a[2] * b[1],
        a[2] * b[0] - a[0] * b[2],
        a[0] * b[1] - a[1] * b[0]
    };
}

float HandTrackingQnn::computeDotProduct(const std::array<float, 3>& a, const std::array<float, 3>& b) {
    return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
}

PointerRay HandTrackingQnn::computeIndexPointerRay(const HandSkeleton& hand) {
    PointerRay ray{};
    if (!hand.isTracked) return ray;

    const auto& wrist = hand.joints[WRIST];
    const auto& mcp = hand.joints[INDEX_FINGER_MCP];
    const auto& tip = hand.joints[INDEX_FINGER_TIP];

    // Ray origin: Midpoint between wrist and index MCP
    ray.origin[0] = (wrist.x + mcp.x) * 0.5f;
    ray.origin[1] = (wrist.y + mcp.y) * 0.5f;
    ray.origin[2] = (wrist.z + mcp.z) * 0.5f;

    // Ray direction: Vector pointing from index MCP to index tip
    float dx = tip.x - mcp.x;
    float dy = tip.y - mcp.y;
    float dz = tip.z - mcp.z;
    float len = std::sqrt(dx * dx + dy * dy + dz * dz);

    if (len > 1e-6f) {
        ray.direction[0] = dx / len;
        ray.direction[1] = dy / len;
        ray.direction[2] = dz / len;
    }

    return ray;
}

PinchPhase HandTrackingQnn::updatePinchGesture(bool isLeft) {
    const HandSkeleton& hand = isLeft ? leftHand_ : rightHand_;
    bool& currentlyPinching = isLeft ? leftPinching_ : rightPinching_;

    if (!hand.isTracked || isFist(isLeft)) {
        if (currentlyPinching) {
            currentlyPinching = false;
            return PinchPhase::PinchUp;
        }
        return PinchPhase::None;
    }

    const auto& indexTip = hand.joints[INDEX_FINGER_TIP];
    const auto& thumbTip = hand.joints[THUMB_TIP];

    float dist = euclideanDistance(indexTip, thumbTip);

    if (!currentlyPinching) {
        if (dist < PINCH_DOWN_THRESHOLD_METERS) { // < 20mm
            currentlyPinching = true;
            return PinchPhase::PinchDown;
        }
        return PinchPhase::None;
    } else {
        if (dist > PINCH_UP_THRESHOLD_METERS) { // > 28mm
            currentlyPinching = false;
            return PinchPhase::PinchUp;
        }
        return PinchPhase::PinchHold;
    }
}

void HandTrackingQnn::updateFistGesture(bool isLeft) {
    const HandSkeleton& hand = isLeft ? leftHand_ : rightHand_;
    bool& currentlyFist = isLeft ? leftFist_ : rightFist_;
    bool& currentlyOpen = isLeft ? leftOpenHand_ : rightOpenHand_;
    bool& currentlyPinching = isLeft ? leftPinching_ : rightPinching_;

    if (!hand.isTracked) {
        currentlyFist = false;
        currentlyOpen = false;
        return;
    }

    auto isFingerCurled = [&](HandJointIndex tipIdx, HandJointIndex pipIdx, HandJointIndex mcpIdx) -> bool {
        const auto& wrist = hand.joints[WRIST];
        const auto& tip = hand.joints[tipIdx];
        const auto& pip = hand.joints[pipIdx];
        const auto& mcp = hand.joints[mcpIdx];

        float dTipWrist = euclideanDistance(tip, wrist);
        float dPipWrist = euclideanDistance(pip, wrist);
        float dTipMcp = euclideanDistance(tip, mcp);

        if (dPipWrist < 0.01f || dTipMcp < 0.005f) return false;
        // Real human fists in live VITURE traces have tip/pip ratio ~0.65-0.90;
        // natural pinches keep index tip/pip >= 0.95.
        return (dTipWrist < dPipWrist * 0.92f) || (dTipMcp < 0.035f);
    };

    auto isFingerExtended = [&](HandJointIndex tipIdx, HandJointIndex pipIdx, HandJointIndex mcpIdx) -> bool {
        const auto& wrist = hand.joints[WRIST];
        const auto& tip = hand.joints[tipIdx];
        const auto& pip = hand.joints[pipIdx];
        const auto& mcp = hand.joints[mcpIdx];

        float dTipWrist = euclideanDistance(tip, wrist);
        float dPipWrist = euclideanDistance(pip, wrist);
        float dTipMcp = euclideanDistance(tip, mcp);

        if (dPipWrist < 0.01f || dTipMcp < 0.005f) return false;
        return (dTipWrist > dPipWrist * 1.15f) && (dTipMcp > 0.055f);
    };

    bool indexCurled = isFingerCurled(INDEX_FINGER_TIP, INDEX_FINGER_PIP, INDEX_FINGER_MCP);
    bool middleCurled = isFingerCurled(MIDDLE_FINGER_TIP, MIDDLE_FINGER_PIP, MIDDLE_FINGER_MCP);
    bool ringCurled = isFingerCurled(RING_FINGER_TIP, RING_FINGER_PIP, RING_FINGER_MCP);
    bool pinkyCurled = isFingerCurled(PINKY_TIP, PINKY_PIP, PINKY_MCP);

    int curledCount = (indexCurled ? 1 : 0) + (middleCurled ? 1 : 0) + (ringCurled ? 1 : 0) + (pinkyCurled ? 1 : 0);
    int extendedCount = 0;

    if (isFingerExtended(INDEX_FINGER_TIP, INDEX_FINGER_PIP, INDEX_FINGER_MCP)) extendedCount++;
    if (isFingerExtended(MIDDLE_FINGER_TIP, MIDDLE_FINGER_PIP, MIDDLE_FINGER_MCP)) extendedCount++;
    if (isFingerExtended(RING_FINGER_TIP, RING_FINGER_PIP, RING_FINGER_MCP)) extendedCount++;
    if (isFingerExtended(PINKY_TIP, PINKY_PIP, PINKY_MCP)) extendedCount++;

    float pinchDistNow = euclideanDistance(hand.joints[INDEX_FINGER_TIP], hand.joints[THUMB_TIP]);

    // Hysteresis for fist state:
    // - Never steal an active pinch unless all 4 fingers are deeply buried into the palm (curledCount == 4)
    // - Outside active pinch, require index curled + at least 3 curled fingers (0 extended)
    if (!currentlyFist) {
        if (currentlyPinching && pinchDistNow < 0.035f) {
            if (curledCount == 4 && extendedCount == 0) {
                // Only break active pinch if index tip is deeply curled inside palm (< 0.85 * pip)
                float idxTipW = euclideanDistance(hand.joints[INDEX_FINGER_TIP], hand.joints[WRIST]);
                float idxPipW = euclideanDistance(hand.joints[INDEX_FINGER_PIP], hand.joints[WRIST]);
                if (idxPipW > 0.01f && idxTipW < idxPipW * 0.85f) {
                    currentlyFist = true;
                    currentlyPinching = false;
                }
            }
        } else if (indexCurled && curledCount >= 3 && extendedCount == 0) {
            if (!(pinchDistNow < 0.024f && curledCount < 4)) {
                currentlyFist = true;
                currentlyPinching = false;
            }
        }
    } else {
        // Release fist: at least 2 fingers extended or at most 1 curled
        if (extendedCount >= 2 || curledCount <= 1) {
            currentlyFist = false;
        }
    }

    if (currentlyFist) {
        currentlyPinching = false;
    }

    bool pinching = isPinching(isLeft);
    float pinchDist = euclideanDistance(hand.joints[INDEX_FINGER_TIP], hand.joints[THUMB_TIP]);
    bool thumbNotPinching = !pinching && (pinchDist > PINCH_UP_THRESHOLD_METERS);

    // Open hand state: at least 3 extended fingers, not pinching, not a fist
    currentlyOpen = (!currentlyFist && !pinching && extendedCount >= 3 && thumbNotPinching);
}

bool HandTrackingQnn::isLookingAtPalm(const HandSkeleton& hand, const std::array<float, 3>& gazeDirection) {
    if (!hand.isTracked) return false;

    const auto& wrist = hand.joints[WRIST];
    const auto& indexMcp = hand.joints[INDEX_FINGER_MCP];
    const auto& pinkyMcp = hand.joints[PINKY_MCP];

    // Vector 1: wrist -> index_mcp
    std::array<float, 3> v1 = {
        indexMcp.x - wrist.x,
        indexMcp.y - wrist.y,
        indexMcp.z - wrist.z
    };

    // Vector 2: wrist -> pinky_mcp
    std::array<float, 3> v2 = {
        pinkyMcp.x - wrist.x,
        pinkyMcp.y - wrist.y,
        pinkyMcp.z - wrist.z
    };

    // Chirality-aware palm normal pointing OUT of the palm face (OpenGL +X right, +Y up, +Z toward user):
    // Left hand palm facing user (+Z): index is LEFT (-X), pinky is RIGHT (+X) => (v2 x v1) points +Z.
    // Right hand palm facing user (+Z): index is RIGHT (+X), pinky is LEFT (-X) => (v1 x v2) points +Z.
    std::array<float, 3> normal = hand.isLeft
        ? computeCrossProduct(v2, v1)
        : computeCrossProduct(v1, v2);

    float normLen = std::sqrt(normal[0] * normal[0] + normal[1] * normal[1] + normal[2] * normal[2]);
    if (normLen < 1e-6f) return false;

    normal[0] /= normLen;
    normal[1] /= normLen;
    normal[2] /= normLen;

    // Normal dot Gaze
    float alignment = computeDotProduct(normal, gazeDirection);
    return (alignment < PALM_GAZE_ALIGNMENT_THRESHOLD);
}

bool HandTrackingQnn::computeTwoHandScale(
    const HandSkeleton& leftHand,
    const HandSkeleton& rightHand,
    float initialSeparationMeters,
    float& outScaleFactor
) {
    if (!leftHand.isTracked || !rightHand.isTracked || initialSeparationMeters <= 0.001f) {
        return false;
    }

    const auto& leftPinchCenter = leftHand.joints[INDEX_FINGER_TIP];
    const auto& rightPinchCenter = rightHand.joints[INDEX_FINGER_TIP];

    float currentDist = euclideanDistance(leftPinchCenter, rightPinchCenter);
    outScaleFactor = currentDist / initialSeparationMeters;
    return true;
}

bool HandTrackingQnn::computeTwoHandTransform(
    const std::array<float, 3>& initHand1,
    const std::array<float, 3>& initHand2,
    const std::array<float, 3>& currHand1,
    const std::array<float, 3>& currHand2,
    TwoHandTransform& outTransform
) {
    float initDx = initHand2[0] - initHand1[0];
    float initDy = initHand2[1] - initHand1[1];
    float initDz = initHand2[2] - initHand1[2];
    float initDist = std::sqrt(initDx * initDx + initDy * initDy + initDz * initDz);
    if (initDist <= 0.001f) return false;

    float currDx = currHand2[0] - currHand1[0];
    float currDy = currHand2[1] - currHand1[1];
    float currDz = currHand2[2] - currHand1[2];
    float currDist = std::sqrt(currDx * currDx + currDy * currDy + currDz * currDz);

    outTransform.scaleFactor = currDist / initDist;

    // Translation delta from midpoint shift
    std::array<float, 3> initMid = {
        (initHand1[0] + initHand2[0]) * 0.5f,
        (initHand1[1] + initHand2[1]) * 0.5f,
        (initHand1[2] + initHand2[2]) * 0.5f
    };
    std::array<float, 3> currMid = {
        (currHand1[0] + currHand2[0]) * 0.5f,
        (currHand1[1] + currHand2[1]) * 0.5f,
        (currHand1[2] + currHand2[2]) * 0.5f
    };
    outTransform.translationDelta = {
        currMid[0] - initMid[0],
        currMid[1] - initMid[1],
        currMid[2] - initMid[2]
    };

    // Yaw rotation delta in XZ plane: positive yaw turns right side further (-Z) and left side closer (+Z)
    bool hand1IsLeft = initHand1[0] <= initHand2[0];
    const auto& initLeft = hand1IsLeft ? initHand1 : initHand2;
    const auto& initRight = hand1IsLeft ? initHand2 : initHand1;
    const auto& currLeft = hand1IsLeft ? currHand1 : currHand2;
    const auto& currRight = hand1IsLeft ? currHand2 : currHand1;

    float initAngle = std::atan2(initRight[2] - initLeft[2], initRight[0] - initLeft[0]);
    float currAngle = std::atan2(currRight[2] - currLeft[2], currRight[0] - currLeft[0]);
    outTransform.yawDeltaRadians = initAngle - currAngle;

    return true;
}

bool HandTrackingQnn::isThumbFacingViewpoint(bool isLeft, const std::array<float, 3>& viewDir) const {
    const HandSkeleton& hand = isLeft ? leftHand_ : rightHand_;
    if (!hand.isTracked) return false;

    const auto& indexMcp = hand.joints[INDEX_FINGER_MCP];
    const auto& thumbMcp = hand.joints[THUMB_MCP];
    const auto& thumbIp  = hand.joints[THUMB_IP];

    // Radial axis of thumb on the fist
    float vx = (thumbMcp.x + thumbIp.x) * 0.5f - indexMcp.x;
    float vy = (thumbMcp.y + thumbIp.y) * 0.5f - indexMcp.y;
    float vz = (thumbMcp.z + thumbIp.z) * 0.5f - indexMcp.z;

    float len = std::sqrt(vx * vx + vy * vy + vz * vz);
    if (len < 1e-5f) return false;
    vx /= len;
    vy /= len;
    vz /= len;

    // View direction towards user (from hand to user viewpoint)
    float dot = vx * viewDir[0] + vy * viewDir[1] + vz * viewDir[2];
    return (dot > 0.25f);
}

bool HandTrackingQnn::detectTwoHandClaspClose(bool primaryIsLeft, float maxClaspDistanceMeters) const {
    const HandSkeleton& primary = primaryIsLeft ? leftHand_ : rightHand_;
    const HandSkeleton& secondary = primaryIsLeft ? rightHand_ : leftHand_;

    if (!primary.isTracked || !secondary.isTracked) return false;
    if (!isFist(primaryIsLeft) || !isFist(!primaryIsLeft)) return false;

    float dWrist = euclideanDistance(primary.joints[WRIST], secondary.joints[WRIST]);
    float dMcp = euclideanDistance(primary.joints[MIDDLE_FINGER_MCP], secondary.joints[MIDDLE_FINGER_MCP]);
    float minHandDist = std::min(dWrist, dMcp);
    if (minHandDist > maxClaspDistanceMeters) return false;

    std::array<float, 3> toUser = { -primary.joints[WRIST].x, -primary.joints[WRIST].y, -primary.joints[WRIST].z };
    float uLen = std::sqrt(toUser[0] * toUser[0] + toUser[1] * toUser[1] + toUser[2] * toUser[2]);
    if (uLen > 1e-4f) {
        toUser[0] /= uLen;
        toUser[1] /= uLen;
        toUser[2] /= uLen;
    } else {
        toUser = {0.0f, 0.0f, 1.0f};
    }

    return isThumbFacingViewpoint(primaryIsLeft, toUser);
}

} // namespace spatial::tracking
