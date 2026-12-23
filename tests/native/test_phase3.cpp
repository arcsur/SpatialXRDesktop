#include <cassert>
#include <iostream>
#include <array>
#include <cmath>

#include "tracking/hand_tracking_qnn.hpp"
#include "tracking/stereo_depth.hpp"

using namespace spatial::tracking;

void testIndexPointerRay() {
    HandSkeleton hand;
    hand.isTracked = true;
    hand.isLeft = false;

    // Wrist at (0, 0, 0)
    hand.joints[WRIST] = {0.0f, 0.0f, 0.0f, 1.0f};
    // Index MCP at (0.04, 0.10, -0.02)
    hand.joints[INDEX_FINGER_MCP] = {0.04f, 0.10f, -0.02f, 1.0f};
    // Index Tip at (0.04, 0.18, -0.02) (pointing straight up in Y)
    hand.joints[INDEX_FINGER_TIP] = {0.04f, 0.18f, -0.02f, 1.0f};

    auto ray = HandTrackingQnn::computeIndexPointerRay(hand);

    // Origin = midpoint of (0,0,0) and (0.04, 0.10, -0.02) = (0.02, 0.05, -0.01)
    assert(std::abs(ray.origin[0] - 0.02f) < 1e-4f);
    assert(std::abs(ray.origin[1] - 0.05f) < 1e-4f);
    assert(std::abs(ray.origin[2] - (-0.01f)) < 1e-4f);

    // Direction = (0, 0.08, 0) normalized = (0, 1, 0)
    assert(std::abs(ray.direction[0]) < 1e-4f);
    assert(std::abs(ray.direction[1] - 1.0f) < 1e-4f);
    assert(std::abs(ray.direction[2]) < 1e-4f);

    std::cout << "[PASS] testIndexPointerRay\n";
}

void testPinchHysteresis() {
    HandTrackingQnn tracker;
    tracker.initialize();

    std::array<Joint3D, JOINT_COUNT> joints{};
    // Index tip at (0, 0, 0)
    joints[INDEX_FINGER_TIP] = {0.0f, 0.0f, 0.0f, 1.0f};
    // Thumb tip at (0.05, 0, 0) -> 50mm apart
    joints[THUMB_TIP] = {0.050f, 0.0f, 0.0f, 1.0f};
    tracker.updateHandJoints(false, joints);

    PinchPhase phase = tracker.updatePinchGesture(false);
    assert(phase == PinchPhase::None);
    assert(!tracker.isPinching(false));

    // Move thumb closer: 15mm apart (< 20mm threshold)
    joints[THUMB_TIP] = {0.015f, 0.0f, 0.0f, 1.0f};
    tracker.updateHandJoints(false, joints);
    phase = tracker.updatePinchGesture(false);
    assert(phase == PinchPhase::PinchDown);
    assert(tracker.isPinching(false));

    // Move thumb to 34mm apart (> 28mm down but < 42mm hysteresis release)
    joints[THUMB_TIP] = {0.034f, 0.0f, 0.0f, 1.0f};
    tracker.updateHandJoints(false, joints);
    phase = tracker.updatePinchGesture(false);
    assert(phase == PinchPhase::PinchHold);
    assert(tracker.isPinching(false)); // Still held!

    // Move thumb to 46mm apart (> 42mm threshold)
    joints[THUMB_TIP] = {0.046f, 0.0f, 0.0f, 1.0f};
    tracker.updateHandJoints(false, joints);
    phase = tracker.updatePinchGesture(false);
    assert(phase == PinchPhase::PinchUp);
    assert(!tracker.isPinching(false));

    std::cout << "[PASS] testPinchHysteresis\n";
}

void testTwoHandScaleAndLookAtPalm() {
    HandSkeleton left{};
    left.isTracked = true;
    left.isLeft = true;
    left.joints[INDEX_FINGER_TIP] = {-0.10f, 0.0f, 0.0f, 1.0f};

    HandSkeleton right{};
    right.isTracked = true;
    right.isLeft = false;
    right.joints[INDEX_FINGER_TIP] = {0.10f, 0.0f, 0.0f, 1.0f};

    float scale = 1.0f;
    // Initial distance = 0.20m
    bool ok = HandTrackingQnn::computeTwoHandScale(left, right, 0.20f, scale);
    assert(ok);
    assert(std::abs(scale - 1.0f) < 1e-4f);

    // Expand distance to 0.40m
    right.joints[INDEX_FINGER_TIP] = {0.30f, 0.0f, 0.0f, 1.0f};
    ok = HandTrackingQnn::computeTwoHandScale(left, right, 0.20f, scale);
    assert(ok);
    assert(std::abs(scale - 2.0f) < 1e-4f);

    // Look at palm test:
    // Left hand palm facing user (+Z direction): thumb & index on LEFT (-X), pinky on RIGHT (+X)
    HandSkeleton palmHand{};
    palmHand.isTracked = true;
    palmHand.isLeft = true;
    palmHand.joints[WRIST] = {0.0f, 0.0f, 0.0f, 1.0f};
    palmHand.joints[INDEX_FINGER_MCP] = {-0.05f, 0.05f, 0.0f, 1.0f};
    palmHand.joints[PINKY_MCP] = {0.05f, 0.05f, 0.0f, 1.0f};

    // Gaze direction = (0, 0, -1)
    bool lookingAtPalm = HandTrackingQnn::isLookingAtPalm(palmHand, {0.0f, 0.0f, -1.0f});
    assert(lookingAtPalm);

    // Opposite gaze direction (user looking away):
    bool notLooking = HandTrackingQnn::isLookingAtPalm(palmHand, {0.0f, 0.0f, 1.0f});
    assert(!notLooking);

    std::cout << "[PASS] testTwoHandScaleAndLookAtPalm\n";

    // Iron Man Two-Hand Simultaneous Transform (Scale, 3D Translation, and Yaw Angling)
    std::array<float, 3> initH1 = {-0.5f, 0.2f, -1.2f};
    std::array<float, 3> initH2 = { 0.5f, -0.2f, -1.2f};
    // Move hands: stretch apart 1.5x, translate midpoint by (+0.2, +0.1, -0.4), angle right hand deeper
    std::array<float, 3> currH1 = {-0.55f, 0.3f, -1.2f};
    std::array<float, 3> currH2 = { 0.95f, -0.1f, -2.0f};

    HandTrackingQnn::TwoHandTransform tf;
    bool tfOk = HandTrackingQnn::computeTwoHandTransform(initH1, initH2, currH1, currH2, tf);
    assert(tfOk);
    assert(tf.scaleFactor > 1.4f); // Expanded diagonal distance
    assert(std::abs(tf.translationDelta[0] - 0.2f) < 1e-4f); // Midpoint X shifted from 0.0 to 0.2
    assert(std::abs(tf.translationDelta[1] - 0.1f) < 1e-4f); // Midpoint Y shifted from 0.0 to 0.1
    assert(tf.translationDelta[2] < -0.3f); // Moved deeper in Z
    assert(tf.yawDeltaRadians > 0.3f); // Right hand pushed deeper -> positive yaw angle

    // Test camera frame ingestion
    HandTrackingQnn frameTracker;
    frameTracker.initialize();

    const int width = 320;
    const int height = 240;
    std::vector<uint8_t> yPlane(width * height, 10); // dark background
    std::vector<uint8_t> uvPlane(width * height / 2, 128); // neutral chroma

    // Draw hand blob on right half (X: 180..260, Y: 100..180)
    for (int y = 100; y < 180; ++y) {
        for (int x = 180; x < 260; ++x) {
            yPlane[y * width + x] = 160; // hand luminance
            int uvIdx = (y / 2) * width + (x / 2) * 2;
            uvPlane[uvIdx] = 100;     // U in [75, 135]
            uvPlane[uvIdx + 1] = 150; // V in [130, 180]
        }
    }

    bool processed = frameTracker.processCameraFrame(width, height, yPlane.data(), uvPlane.data());
    assert(processed);
    const auto& rightHand = frameTracker.getHand(false);
    assert(rightHand.isTracked);
    assert(rightHand.joints[INDEX_FINGER_TIP].z < 0.0f); // In front of user (-0.5m)

    auto pointerRay = HandTrackingQnn::computeIndexPointerRay(rightHand);
    assert(pointerRay.direction[1] != 0.0f || pointerRay.direction[0] != 0.0f);

    // Empty frame drops tracking
    std::vector<uint8_t> emptyY(width * height, 0);
    frameTracker.processCameraFrame(width, height, emptyY.data(), nullptr);
    assert(!frameTracker.getHand(false).isTracked);
}

void testThumbAndIndexTrackingDots() {
    HandTrackingQnn tracker;
    tracker.initialize();

    std::array<Joint3D, JOINT_COUNT> joints{};
    joints[THUMB_TIP] = {-0.02f, 0.05f, -0.45f, 1.0f};
    joints[INDEX_FINGER_TIP] = {0.01f, 0.08f, -0.48f, 1.0f};
    tracker.updateHandJoints(true, joints, 0.98f);

    float tx, ty, tz, ix, iy, iz;
    bool ok = tracker.getThumbAndIndexPositions(true, tx, ty, tz, ix, iy, iz);
    assert(ok);
    assert(std::abs(tx - (-0.02f)) < 1e-4f);
    assert(std::abs(ty - 0.05f) < 1e-4f);
    assert(std::abs(tz - (-0.45f)) < 1e-4f);
    assert(std::abs(ix - 0.01f) < 1e-4f);
    assert(std::abs(iy - 0.08f) < 1e-4f);
    assert(std::abs(iz - (-0.48f)) < 1e-4f);

    // Untracked right hand returns false
    bool rightOk = tracker.getThumbAndIndexPositions(false, tx, ty, tz, ix, iy, iz);
    assert(!rightOk);

    // Reset hand
    tracker.resetHand(true);
    assert(!tracker.getHand(true).isTracked);
    assert(!tracker.getThumbAndIndexPositions(true, tx, ty, tz, ix, iy, iz));

    std::cout << "[PASS] testThumbAndIndexTrackingDots\n";
}

void testFistAndOpenHandDetection() {
    HandTrackingQnn tracker;
    tracker.initialize();

    // 1. Setup fully open hand (all fingers extended)
    std::array<Joint3D, JOINT_COUNT> openJoints{};
    openJoints[WRIST] = {0.0f, 0.0f, 0.0f, 1.0f};

    // Index
    openJoints[INDEX_FINGER_MCP] = {0.02f, 0.08f, 0.0f, 1.0f};
    openJoints[INDEX_FINGER_PIP] = {0.02f, 0.12f, 0.0f, 1.0f};
    openJoints[INDEX_FINGER_DIP] = {0.02f, 0.15f, 0.0f, 1.0f};
    openJoints[INDEX_FINGER_TIP] = {0.02f, 0.18f, 0.0f, 1.0f};

    // Middle
    openJoints[MIDDLE_FINGER_MCP] = {0.0f, 0.085f, 0.0f, 1.0f};
    openJoints[MIDDLE_FINGER_PIP] = {0.0f, 0.13f, 0.0f, 1.0f};
    openJoints[MIDDLE_FINGER_DIP] = {0.0f, 0.16f, 0.0f, 1.0f};
    openJoints[MIDDLE_FINGER_TIP] = {0.0f, 0.19f, 0.0f, 1.0f};

    // Ring
    openJoints[RING_FINGER_MCP] = {-0.02f, 0.08f, 0.0f, 1.0f};
    openJoints[RING_FINGER_PIP] = {-0.02f, 0.12f, 0.0f, 1.0f};
    openJoints[RING_FINGER_DIP] = {-0.02f, 0.15f, 0.0f, 1.0f};
    openJoints[RING_FINGER_TIP] = {-0.02f, 0.18f, 0.0f, 1.0f};

    // Pinky
    openJoints[PINKY_MCP] = {-0.04f, 0.07f, 0.0f, 1.0f};
    openJoints[PINKY_PIP] = {-0.04f, 0.10f, 0.0f, 1.0f};
    openJoints[PINKY_DIP] = {-0.04f, 0.12f, 0.0f, 1.0f};
    openJoints[PINKY_TIP] = {-0.04f, 0.14f, 0.0f, 1.0f};

    // Thumb (extended wide, not pinching)
    openJoints[THUMB_CMC] = {0.03f, 0.03f, 0.0f, 1.0f};
    openJoints[THUMB_MCP] = {0.05f, 0.06f, 0.0f, 1.0f};
    openJoints[THUMB_IP]  = {0.07f, 0.08f, 0.0f, 1.0f};
    openJoints[THUMB_TIP] = {0.08f, 0.10f, 0.0f, 1.0f};

    tracker.updateHandJoints(false, openJoints, 0.98f);
    tracker.updatePinchGesture(false);
    tracker.updateFistGesture(false);

    assert(tracker.isOpenHand(false));
    assert(!tracker.isFist(false));

    // 2. Curl fingers into closed fist
    std::array<Joint3D, JOINT_COUNT> fistJoints = openJoints;
    fistJoints[INDEX_FINGER_TIP] = {0.02f, 0.07f, 0.02f, 1.0f};
    fistJoints[MIDDLE_FINGER_TIP] = {0.0f, 0.07f, 0.02f, 1.0f};
    fistJoints[RING_FINGER_TIP] = {-0.02f, 0.065f, 0.02f, 1.0f};
    fistJoints[PINKY_TIP] = {-0.04f, 0.06f, 0.02f, 1.0f};
    fistJoints[THUMB_TIP] = {0.03f, 0.08f, 0.03f, 1.0f};

    tracker.resetHand(false);
    tracker.updateHandJoints(false, fistJoints, 0.98f);
    tracker.updateFistGesture(false);
    tracker.updatePinchGesture(false);

    assert(tracker.isFist(false));
    assert(!tracker.isOpenHand(false));

    // 3. Test hysteresis: minor flutter on pinky tip doesn't drop fist
    fistJoints[PINKY_TIP] = {-0.04f, 0.085f, 0.02f, 1.0f};
    tracker.updateHandJoints(false, fistJoints, 0.98f);
    tracker.updateFistGesture(false);
    assert(tracker.isFist(false));

    // 4. Opening hand releases fist
    tracker.resetHand(false);
    tracker.updateHandJoints(false, openJoints, 0.98f);
    tracker.updatePinchGesture(false);
    tracker.updateFistGesture(false);
    assert(!tracker.isFist(false));
    assert(tracker.isOpenHand(false));

    std::cout << "[PASS] testFistAndOpenHandDetection\n";
}

void testThumbFacingViewpointAndClaspClose() {
    HandTrackingQnn tracker;
    tracker.initialize();

    // 1. Setup primary fist (right hand) at (0.05, -0.05, -0.50)
    std::array<Joint3D, JOINT_COUNT> rightFist{};
    rightFist[WRIST] = {0.05f, -0.05f, -0.50f, 1.0f};
    rightFist[INDEX_FINGER_MCP] = {0.05f, 0.02f, -0.50f, 1.0f};
    rightFist[INDEX_FINGER_PIP] = {0.05f, 0.05f, -0.50f, 1.0f};
    rightFist[INDEX_FINGER_DIP] = {0.05f, 0.04f, -0.48f, 1.0f};
    rightFist[INDEX_FINGER_TIP] = {0.05f, 0.02f, -0.48f, 1.0f};

    rightFist[MIDDLE_FINGER_MCP] = {0.03f, 0.02f, -0.50f, 1.0f};
    rightFist[MIDDLE_FINGER_PIP] = {0.03f, 0.05f, -0.50f, 1.0f};
    rightFist[MIDDLE_FINGER_DIP] = {0.03f, 0.04f, -0.48f, 1.0f};
    rightFist[MIDDLE_FINGER_TIP] = {0.03f, 0.02f, -0.48f, 1.0f};

    rightFist[RING_FINGER_MCP] = {0.01f, 0.02f, -0.50f, 1.0f};
    rightFist[RING_FINGER_PIP] = {0.01f, 0.05f, -0.50f, 1.0f};
    rightFist[RING_FINGER_DIP] = {0.01f, 0.04f, -0.48f, 1.0f};
    rightFist[RING_FINGER_TIP] = {0.01f, 0.02f, -0.48f, 1.0f};

    rightFist[PINKY_MCP] = {-0.01f, 0.02f, -0.50f, 1.0f};
    rightFist[PINKY_PIP] = {-0.01f, 0.04f, -0.50f, 1.0f};
    rightFist[PINKY_DIP] = {-0.01f, 0.03f, -0.48f, 1.0f};
    rightFist[PINKY_TIP] = {-0.01f, 0.02f, -0.48f, 1.0f};

    // Thumb pointing toward user (+Z): thumb MCP at z = -0.46 (closer to user than index MCP at z = -0.50)
    rightFist[THUMB_CMC] = {0.06f, -0.02f, -0.49f, 1.0f};
    rightFist[THUMB_MCP] = {0.07f, 0.02f, -0.46f, 1.0f};
    rightFist[THUMB_IP]  = {0.06f, 0.03f, -0.45f, 1.0f};
    rightFist[THUMB_TIP] = {0.05f, 0.03f, -0.46f, 1.0f};

    tracker.updateHandJoints(false, rightFist, 0.95f);
    tracker.updateFistGesture(false);
    assert(tracker.isFist(false));

    // View direction towards user is +Z (0, 0, 1)
    assert(tracker.isThumbFacingViewpoint(false, {0.0f, 0.0f, 1.0f}));

    // 2. Setup secondary fist (left hand) closed on top of right hand at (0.07, -0.04, -0.48) (dist ~0.03m < 0.14m)
    std::array<Joint3D, JOINT_COUNT> leftFist = rightFist;
    leftFist[WRIST] = {0.07f, -0.04f, -0.48f, 1.0f};
    leftFist[MIDDLE_FINGER_MCP] = {0.06f, 0.02f, -0.48f, 1.0f};
    tracker.updateHandJoints(true, leftFist, 0.95f);
    tracker.updateFistGesture(true);
    assert(tracker.isFist(true));

    // Both hands clasped with thumb facing user -> clasp close valid!
    assert(tracker.detectTwoHandClaspClose(false, 0.14f));

    // 3. Negative check: thumb rotated away from user (e.g. thumb points down -Z)
    auto rightFistInvertedThumb = rightFist;
    rightFistInvertedThumb[THUMB_MCP] = {0.07f, 0.02f, -0.54f, 1.0f};
    rightFistInvertedThumb[THUMB_IP]  = {0.06f, 0.03f, -0.55f, 1.0f};
    rightFistInvertedThumb[THUMB_TIP] = {0.05f, 0.03f, -0.54f, 1.0f};
    tracker.updateHandJoints(false, rightFistInvertedThumb, 0.95f);
    tracker.updateFistGesture(false);
    assert(!tracker.isThumbFacingViewpoint(false, {0.0f, 0.0f, 1.0f}));
    assert(!tracker.detectTwoHandClaspClose(false, 0.14f));

    // Restore thumb facing user
    tracker.updateHandJoints(false, rightFist, 0.95f);
    tracker.updateFistGesture(false);
    assert(tracker.detectTwoHandClaspClose(false, 0.14f));

    // 4. Negative check: secondary hand separated (> 0.14m)
    auto leftFistFar = leftFist;
    leftFistFar[WRIST] = {0.30f, 0.0f, -0.50f, 1.0f};
    leftFistFar[MIDDLE_FINGER_MCP] = {0.30f, 0.05f, -0.50f, 1.0f};
    tracker.updateHandJoints(true, leftFistFar, 0.95f);
    tracker.updateFistGesture(true);
    assert(!tracker.detectTwoHandClaspClose(false, 0.14f));

    std::cout << "[PASS] testThumbFacingViewpointAndClaspClose\n";
}

void testRightHandPalmChiralityAndFistBeforePinch() {
    // 1. Right hand palm facing user (+Z): thumb & index on RIGHT (+X), pinky on LEFT (-X)
    HandSkeleton rightPalm{};
    rightPalm.isTracked = true;
    rightPalm.isLeft = false;
    rightPalm.joints[WRIST] = {0.0f, 0.0f, 0.0f, 1.0f};
    rightPalm.joints[INDEX_FINGER_MCP] = {0.05f, 0.05f, 0.0f, 1.0f};
    rightPalm.joints[PINKY_MCP] = {-0.05f, 0.05f, 0.0f, 1.0f};
    assert(HandTrackingQnn::isLookingAtPalm(rightPalm, {0.0f, 0.0f, -1.0f}));

    // Back of right hand facing user: index on LEFT (-X), pinky on RIGHT (+X) -> MUST be false
    HandSkeleton rightDorsal{};
    rightDorsal.isTracked = true;
    rightDorsal.isLeft = false;
    rightDorsal.joints[WRIST] = {0.0f, 0.0f, 0.0f, 1.0f};
    rightDorsal.joints[INDEX_FINGER_MCP] = {-0.05f, 0.05f, 0.0f, 1.0f};
    rightDorsal.joints[PINKY_MCP] = {0.05f, 0.05f, 0.0f, 1.0f};
    assert(!HandTrackingQnn::isLookingAtPalm(rightDorsal, {0.0f, 0.0f, -1.0f}));

    // 2. Natural pinch (index tip/pip ~ 1.05, middle/ring/pinky relaxed/curled) MUST register as PINCH, NOT fist!
    HandTrackingQnn pinchTracker;
    pinchTracker.initialize();
    std::array<Joint3D, JOINT_COUNT> naturalPinch{};
    naturalPinch[WRIST] = {0.0f, 0.0f, -0.50f, 1.0f};
    naturalPinch[INDEX_FINGER_MCP] = {0.02f, 0.08f, -0.50f, 1.0f};
    naturalPinch[INDEX_FINGER_PIP] = {0.02f, 0.12f, -0.50f, 1.0f};
    naturalPinch[INDEX_FINGER_TIP] = {0.02f, 0.126f, -0.47f, 1.0f}; // ratio ~ 1.05, tip-mcp ~ 55mm
    naturalPinch[THUMB_TIP]        = {0.025f, 0.122f, -0.475f, 1.0f}; // ~8mm from index tip!
    naturalPinch[MIDDLE_FINGER_MCP] = {0.0f, 0.085f, -0.50f, 1.0f};
    naturalPinch[MIDDLE_FINGER_PIP] = {0.0f, 0.13f, -0.50f, 1.0f};
    naturalPinch[MIDDLE_FINGER_TIP] = {0.0f, 0.08f, -0.48f, 1.0f};
    naturalPinch[RING_FINGER_MCP]   = {-0.02f, 0.08f, -0.50f, 1.0f};
    naturalPinch[RING_FINGER_PIP]   = {-0.02f, 0.12f, -0.50f, 1.0f};
    naturalPinch[RING_FINGER_TIP]   = {-0.02f, 0.075f, -0.48f, 1.0f};
    naturalPinch[PINKY_MCP]         = {-0.04f, 0.07f, -0.50f, 1.0f};
    naturalPinch[PINKY_PIP]         = {-0.04f, 0.10f, -0.50f, 1.0f};
    naturalPinch[PINKY_TIP]         = {-0.04f, 0.065f, -0.48f, 1.0f};

    pinchTracker.updateHandJoints(false, naturalPinch, 0.98f);
    pinchTracker.updateFistGesture(false);
    PinchPhase pinchPhase = pinchTracker.updatePinchGesture(false);
    assert(!pinchTracker.isFist(false));
    assert(pinchTracker.isPinching(false));
    assert(pinchPhase == PinchPhase::PinchDown);

    // 3. Fist-before-pinch arbitration: tight fist (all 4 fingers curled tightly) must NOT fire PinchDown
    HandTrackingQnn tracker;
    tracker.initialize();
    std::array<Joint3D, JOINT_COUNT> tightFist{};
    tightFist[WRIST] = {0.0f, 0.0f, -0.50f, 1.0f};
    tightFist[INDEX_FINGER_MCP] = {0.02f, 0.08f, -0.50f, 1.0f};
    tightFist[INDEX_FINGER_PIP] = {0.02f, 0.12f, -0.50f, 1.0f};
    tightFist[INDEX_FINGER_TIP] = {0.02f, 0.07f, -0.48f, 1.0f};
    tightFist[MIDDLE_FINGER_MCP] = {0.0f, 0.085f, -0.50f, 1.0f};
    tightFist[MIDDLE_FINGER_PIP] = {0.0f, 0.13f, -0.50f, 1.0f};
    tightFist[MIDDLE_FINGER_TIP] = {0.0f, 0.07f, -0.48f, 1.0f};
    tightFist[RING_FINGER_MCP] = {-0.02f, 0.08f, -0.50f, 1.0f};
    tightFist[RING_FINGER_PIP] = {-0.02f, 0.12f, -0.50f, 1.0f};
    tightFist[RING_FINGER_TIP] = {-0.02f, 0.065f, -0.48f, 1.0f};
    tightFist[PINKY_MCP] = {-0.04f, 0.07f, -0.50f, 1.0f};
    tightFist[PINKY_PIP] = {-0.04f, 0.10f, -0.50f, 1.0f};
    tightFist[PINKY_TIP] = {-0.04f, 0.06f, -0.48f, 1.0f};
    // Thumb tip 10mm from index tip (below pinch threshold!)
    tightFist[THUMB_TIP] = {0.025f, 0.075f, -0.475f, 1.0f};

    tracker.updateHandJoints(false, tightFist, 0.98f);
    tracker.updateFistGesture(false);
    PinchPhase phase = tracker.updatePinchGesture(false);
    assert(tracker.isFist(false));
    assert(!tracker.isPinching(false));
    assert(phase == PinchPhase::None);

    std::cout << "[PASS] testRightHandPalmChiralityAndFistBeforePinch\n";
}

void testStereoDepthDisparityAndRejection() {
    const int w = 320;
    const int h = 240;
    std::vector<uint8_t> leftImg(w * h, 0);
    std::vector<uint8_t> rightImg(w * h, 0);

    // Deterministic textured pattern (checkerboard + gradient) shifted by trueDisparity = 47 px and dy = +1 px
    const int trueDisp = 47; // Z = -23.552 / 47 ~ -0.501m
    const int trueDy = 1;
    auto patternAt = [](int x, int y) -> uint8_t {
        int v = ((x * 13 + y * 29) ^ ((x / 3) * 37 + (y / 3) * 53)) & 0xFF;
        return static_cast<uint8_t>(40 + (v % 180));
    };

    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            leftImg[y * w + x] = patternAt(x, y);
            int srcX = x + trueDisp;
            int srcY = y - trueDy;
            if (srcX >= 0 && srcX < w && srcY >= 0 && srcY < h) {
                rightImg[y * w + x] = patternAt(srcX, srcY);
            }
        }
    }

    auto res = computeStereoDepthFromImages(leftImg.data(), rightImg.data(), w, h, 0.60f, 0.50f, 0.62f, 0.45f);
    assert(res.valid);
    assert(std::abs(res.disparityPx - 47.0f) < 0.6f);
    assert(std::abs(res.depthMeters - (-0.501f)) < 0.02f);

    // Blank / flat image MUST be rejected by texture gate (no bogus depth)
    std::vector<uint8_t> flatLeft(w * h, 128);
    std::vector<uint8_t> flatRight(w * h, 128);
    auto flatRes = computeStereoDepthFromImages(flatLeft.data(), flatRight.data(), w, h, 0.60f, 0.50f, 0.62f, 0.45f);
    assert(!flatRes.valid);

    // Occluded / mismatched right image MUST be rejected by SAD threshold
    std::vector<uint8_t> occludedRight(w * h, 10);
    auto occRes = computeStereoDepthFromImages(leftImg.data(), occludedRight.data(), w, h, 0.60f, 0.50f, 0.62f, 0.45f);
    assert(!occRes.valid);

    std::cout << "[PASS] testStereoDepthDisparityAndRejection\n";
}

#ifndef SPATIAL_COMBINED_TEST_RUNNER
int main() {
    std::cout << "--- Running Phase 3 Native Tests ---\n";
    testIndexPointerRay();
    testPinchHysteresis();
    testTwoHandScaleAndLookAtPalm();
    testThumbAndIndexTrackingDots();
    testFistAndOpenHandDetection();
    testThumbFacingViewpointAndClaspClose();
    testRightHandPalmChiralityAndFistBeforePinch();
    testStereoDepthDisparityAndRejection();
    std::cout << "All Phase 3 Native Tests Passed!\n";
    return 0;
}
#endif
