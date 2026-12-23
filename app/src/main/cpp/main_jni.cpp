#include <jni.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <android/log.h>
#include <memory>
#include <vector>
#include <mutex>
#include <thread>
#include <atomic>
#include <algorithm>
#include <chrono>
#include <cstring>

#include "graphics/vulkan_compositor.hpp"
#include "hardware/viture_device.hpp"
#include "tracking/hand_tracking_qnn.hpp"
#include "tracking/stereo_depth.hpp"

#include "viture_version.h"
#include "viture_glasses_provider.h"
#include "viture_camera_provider.h"
#include "viture_device.h"
#include "viture_device_carina.h"
#include "viture_protocol_public.h"

#define LOG_TAG "SpatialXR_JNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {
    std::unique_ptr<spatial::graphics::VulkanCompositor> gCompositor;
    std::unique_ptr<spatial::hardware::VitureDevice> gVitureDevice;
    std::unique_ptr<spatial::tracking::HandTrackingQnn> gHandTracker;
    std::mutex gHandTrackerMtx;
    ANativeWindow* gNativeWindow = nullptr;

    // VITURE SDK State
    std::mutex gVitureHandleMtx;
    XRDeviceProviderHandle gVitureHandle = nullptr;
    XRCameraProviderHandle gVitureCameraHandle = nullptr;
    int gLast3DMode = -1;
    int gLastFilmMode = -1;

    constexpr size_t kCarinaRingSize = 4;
    struct CarinaFrameSlot {
        std::vector<uint8_t> left;
        std::vector<uint8_t> right;
        int width = 0;
        int height = 0;
        uint32_t sequence = 0;
    };

    struct CarinaFrameRing {
        std::mutex mtx;
        CarinaFrameSlot slots[kCarinaRingSize];
        uint32_t latestSequence = 0;
        uint32_t lastReadSequence = 0;
    };
    CarinaFrameRing gCarinaFrame;

    struct CameraFrameState {
        std::mutex mtx;
        std::vector<uint8_t> data;
        uint32_t sequence = 0;
        uint32_t lastRead = 0;
    };
    CameraFrameState gRgbCameraFrame;

    struct CarinaPoseState {
        std::mutex mtx;
        float pose[7] = {0.0f, 0.0f, 0.0f, 1.0f, 0.0f, 0.0f, 0.0f}; // [px, py, pz, qw, qx, qy, qz]
        int status = 1; // 0 = stable, 1 = unstable
        bool fresh = false;
    };
    CarinaPoseState gCarinaPose;

    std::atomic<bool> gCarinaPollRunning{false};
    std::thread gCarinaPollThread;

    spatial::tracking::HandTrackingQnn* getOrCreateHandTracker() {
        if (!gHandTracker) {
            gHandTracker = std::make_unique<spatial::tracking::HandTrackingQnn>();
            gHandTracker->initialize();
            LOGI("HandTrackingQnn initialized");
        }
        return gHandTracker.get();
    }

    void onCarinaCamera(char* left0, char* right0,
                        char* /*left1*/, char* /*right1*/,
                        double /*ts*/, int width, int height) {
        int size = width * height;
        if (size <= 0 || !left0 || !right0) return;

        {
            std::lock_guard<std::mutex> lk(gCarinaFrame.mtx);
            uint32_t nextSeq = gCarinaFrame.latestSequence + 1;
            CarinaFrameSlot& slot = gCarinaFrame.slots[nextSeq % kCarinaRingSize];
            slot.left.assign(reinterpret_cast<uint8_t*>(left0),
                             reinterpret_cast<uint8_t*>(left0) + size);
            slot.right.assign(reinterpret_cast<uint8_t*>(right0),
                              reinterpret_cast<uint8_t*>(right0) + size);
            slot.width = width;
            slot.height = height;
            slot.sequence = nextSeq;
            gCarinaFrame.latestSequence = nextSeq;
        }
    }

    void onRgbCamera(const XRCameraFrame* frame, void* /*user_data*/) {
        if (!frame || !frame->data || frame->size == 0) return;
        std::lock_guard<std::mutex> lk(gRgbCameraFrame.mtx);
        gRgbCameraFrame.data.assign(frame->data, frame->data + frame->size);
        gRgbCameraFrame.sequence++;
    }

    void carinaPollWorker() {
        float pose[7] = {};
        while (gCarinaPollRunning) {
            int status = 1;
            int res = -1;
            {
                std::lock_guard<std::mutex> hlk(gVitureHandleMtx);
                if (gVitureHandle) {
                    res = xr_device_provider_get_gl_pose_carina(gVitureHandle, pose, 0.0, &status);
                }
            }
            if (res == VITURE_GLASSES_SUCCESS) {
                float qNormSq = pose[3] * pose[3] + pose[4] * pose[4] + pose[5] * pose[5] + pose[6] * pose[6];
                bool valid = (qNormSq > 0.25f && qNormSq < 4.0f);
                if (valid) {
                    std::lock_guard<std::mutex> lk(gCarinaPose.mtx);
                    memcpy(gCarinaPose.pose, pose, sizeof(pose));
                    gCarinaPose.status = status;
                    gCarinaPose.fresh = true;
                }
            }
            std::this_thread::sleep_for(std::chrono::microseconds(8333)); // ~120 Hz
        }
    }
}

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeInitCompositor(JNIEnv* env, jobject /*thiz*/, jobject surface) {
    if (!surface) {
        LOGE("nativeInitCompositor: surface is null");
        return JNI_FALSE;
    }

    if (gNativeWindow) {
        ANativeWindow_release(gNativeWindow);
        gNativeWindow = nullptr;
    }

    gNativeWindow = ANativeWindow_fromSurface(env, surface);
    if (!gNativeWindow) {
        LOGE("nativeInitCompositor: ANativeWindow_fromSurface failed");
        return JNI_FALSE;
    }

    gCompositor = std::make_unique<spatial::graphics::VulkanCompositor>();
    if (!gCompositor->initialize(gNativeWindow)) {
        LOGE("nativeInitCompositor: Vulkan compositor init failed");
        return JNI_FALSE;
    }

    if (!gVitureDevice) {
        gVitureDevice = std::make_unique<spatial::hardware::VitureDevice>();
        gVitureDevice->initialize();
    }

    LOGI("Compositor initialized successfully at %dx%d",
         spatial::graphics::StereoFrameConfig::TOTAL_WIDTH,
         spatial::graphics::StereoFrameConfig::TOTAL_HEIGHT);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeShutdownCompositor(JNIEnv* /*env*/, jobject /*thiz*/) {
    if (gCompositor) {
        gCompositor->shutdown();
        gCompositor.reset();
    }
    if (gNativeWindow) {
        ANativeWindow_release(gNativeWindow);
        gNativeWindow = nullptr;
    }
    LOGI("Compositor surface shut down");
}

JNIEXPORT jboolean JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeSet3DMode(JNIEnv* /*env*/, jobject /*thiz*/, jboolean enabled) {
    int targetMode = enabled ? 1 : 0;
    {
        std::lock_guard<std::mutex> lk(gVitureHandleMtx);
        if (gVitureHandle && gLast3DMode != targetMode) {
            xr_device_provider_switch_dimension(gVitureHandle, targetMode);
            xr_device_provider_set_display_mode(
                gVitureHandle,
                enabled ? VITURE_DISPLAY_MODE_3840_1080_60HZ : VITURE_DISPLAY_MODE_1920_1080_60HZ
            );
            gLast3DMode = targetMode;
        }
    }
    if (!gVitureDevice) {
        gVitureDevice = std::make_unique<spatial::hardware::VitureDevice>();
        gVitureDevice->initialize();
    }
    auto mode = enabled ? spatial::hardware::Display3DMode::Mode3DSideBySide
                        : spatial::hardware::Display3DMode::Mode2D;
    return gVitureDevice->set3DMode(mode) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeSetElectrochromicFilm(JNIEnv* /*env*/, jobject /*thiz*/, jboolean enabled) {
    int targetFilm = enabled ? 1 : 0;
    {
        std::lock_guard<std::mutex> lk(gVitureHandleMtx);
        if (gVitureHandle && gLastFilmMode != targetFilm) {
            xr_device_provider_set_film_mode(gVitureHandle, enabled ? 1.0f : 0.0f);
            gLastFilmMode = targetFilm;
        }
    }
    if (!gVitureDevice) {
        gVitureDevice = std::make_unique<spatial::hardware::VitureDevice>();
        gVitureDevice->initialize();
    }
    return gVitureDevice->setElectrochromicFilm(enabled ? true : false) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeRenderCalibrationPattern(JNIEnv* /*env*/, jobject /*thiz*/) {
    if (gCompositor) {
        gCompositor->renderCalibrationFrame();
    }
}

JNIEXPORT jboolean JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeStartImuWorker(JNIEnv* /*env*/, jobject /*thiz*/, jint /*usbFd*/) {
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeStopImuWorker(JNIEnv* /*env*/, jobject /*thiz*/) {
}

JNIEXPORT jboolean JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeGetLatestPose(JNIEnv* env, jobject /*thiz*/, jfloatArray outPoseArray) {
    if (!outPoseArray || env->GetArrayLength(outPoseArray) < 7) return JNI_FALSE;
    std::lock_guard<std::mutex> lk(gCarinaPose.mtx);
    if (!gCarinaPose.fresh || gCarinaPose.status != 0) {
        return JNI_FALSE;
    }
    env->SetFloatArrayRegion(outPoseArray, 0, 7, gCarinaPose.pose);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeVitureResetOrigin(JNIEnv* /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> hlk(gVitureHandleMtx);
    if (!gVitureHandle) {
        return JNI_FALSE;
    }
    float currentPose[7] = {0.0f, 0.0f, 0.0f, 1.0f, 0.0f, 0.0f, 0.0f};
    int status = 1;
    int gotPose = xr_device_provider_get_gl_pose_carina(gVitureHandle, currentPose, 0.0, &status);
    if (gotPose != VITURE_GLASSES_SUCCESS) {
        std::lock_guard<std::mutex> plk(gCarinaPose.mtx);
        if (!gCarinaPose.fresh) return JNI_FALSE;
        memcpy(currentPose, gCarinaPose.pose, sizeof(currentPose));
    }
    int res = xr_device_provider_reset_origin_carina(gVitureHandle, currentPose);
    if (res != VITURE_GLASSES_SUCCESS) {
        LOGE("xr_device_provider_reset_origin_carina failed: %d", res);
        return JNI_FALSE;
    }
    {
        std::lock_guard<std::mutex> plk(gCarinaPose.mtx);
        float identity[7] = {0.0f, 0.0f, 0.0f, 1.0f, 0.0f, 0.0f, 0.0f};
        memcpy(gCarinaPose.pose, identity, sizeof(identity));
        gCarinaPose.status = 0;
        gCarinaPose.fresh = true;
    }
    LOGI("Carina 6DoF origin recentered");
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativePredictPose(JNIEnv* env, jobject /*thiz*/, jlong /*predictedTimestampNs*/, jfloatArray outPoseArray) {
    if (!outPoseArray) return JNI_FALSE;
    jfloat pose[7] = {0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f};
    env->SetFloatArrayRegion(outPoseArray, 0, 7, pose);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeProcessCameraFrame(
    JNIEnv* env, jobject /*thiz*/, jint width, jint height, jbyteArray yPlane, jbyteArray uvPlane
) {
    if (!yPlane || width <= 0 || height <= 0) return JNI_FALSE;

    jbyte* yBytes = env->GetByteArrayElements(yPlane, nullptr);
    jbyte* uvBytes = uvPlane ? env->GetByteArrayElements(uvPlane, nullptr) : nullptr;

    bool result = false;
    {
        std::lock_guard<std::mutex> lk(gHandTrackerMtx);
        auto* tracker = getOrCreateHandTracker();
        result = tracker->processCameraFrame(
            width,
            height,
            reinterpret_cast<const uint8_t*>(yBytes),
            uvBytes ? reinterpret_cast<const uint8_t*>(uvBytes) : nullptr
        );
    }

    env->ReleaseByteArrayElements(yPlane, yBytes, JNI_ABORT);
    if (uvPlane && uvBytes) {
        env->ReleaseByteArrayElements(uvPlane, uvBytes, JNI_ABORT);
    }

    return result ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeUpdateHandJoints(
    JNIEnv* env, jobject /*thiz*/, jboolean isLeft, jfloatArray jointsArray, jfloat confidence
) {
    if (!jointsArray) return JNI_FALSE;
    jsize len = env->GetArrayLength(jointsArray);
    if (len < spatial::tracking::JOINT_COUNT * 3) return JNI_FALSE;

    jfloat* rawJoints = env->GetFloatArrayElements(jointsArray, nullptr);

    std::array<spatial::tracking::Joint3D, spatial::tracking::JOINT_COUNT> joints{};
    for (size_t i = 0; i < spatial::tracking::JOINT_COUNT; ++i) {
        joints[i].x = rawJoints[i * 3 + 0];
        joints[i].y = rawJoints[i * 3 + 1];
        joints[i].z = rawJoints[i * 3 + 2];
        joints[i].confidence = confidence;
    }

    env->ReleaseFloatArrayElements(jointsArray, rawJoints, JNI_ABORT);

    {
        std::lock_guard<std::mutex> lk(gHandTrackerMtx);
        auto* tracker = getOrCreateHandTracker();
        tracker->updateHandJoints(isLeft, joints, confidence);
        // Fist classification MUST run before pinch so fist closure suppresses false pinch on the same frame
        tracker->updateFistGesture(isLeft);
        tracker->updatePinchGesture(isLeft);
    }
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeResetHand(JNIEnv* /*env*/, jobject /*thiz*/, jboolean isLeft) {
    std::lock_guard<std::mutex> lk(gHandTrackerMtx);
    auto* tracker = getOrCreateHandTracker();
    tracker->resetHand(isLeft);
}

JNIEXPORT jint JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeGetHandSnapshot(
    JNIEnv* env, jobject /*thiz*/, jfloatArray outFloats
) {
    if (!outFloats || env->GetArrayLength(outFloats) < 32) return 0;

    jfloat buf[32] = {};
    int flags = 0;

    {
        std::lock_guard<std::mutex> lk(gHandTrackerMtx);
        auto* tracker = getOrCreateHandTracker();

        auto packHand = [&](bool isLeft, int offset) {
            const auto& hand = tracker->getHand(isLeft);
            if (!hand.isTracked) return;

            flags |= (isLeft ? (1 << 0) : (1 << 1));
            if (tracker->isPinching(isLeft)) flags |= (isLeft ? (1 << 2) : (1 << 3));
            if (tracker->isFist(isLeft)) flags |= (isLeft ? (1 << 4) : (1 << 5));
            if (tracker->isOpenHand(isLeft)) flags |= (isLeft ? (1 << 6) : (1 << 7));
            if (spatial::tracking::HandTrackingQnn::isLookingAtPalm(hand)) {
                flags |= (isLeft ? (1 << 8) : (1 << 9));
            }
            if (tracker->isThumbFacingViewpoint(isLeft)) {
                flags |= (isLeft ? (1 << 10) : (1 << 11));
            }

            const auto& thumb = hand.joints[spatial::tracking::THUMB_TIP];
            const auto& index = hand.joints[spatial::tracking::INDEX_FINGER_TIP];
            const auto& wrist = hand.joints[spatial::tracking::WRIST];
            const auto& mcp = hand.joints[spatial::tracking::MIDDLE_FINGER_MCP];
            auto ray = spatial::tracking::HandTrackingQnn::computeIndexPointerRay(hand);

            buf[offset + 0] = thumb.x;
            buf[offset + 1] = thumb.y;
            buf[offset + 2] = thumb.z;
            buf[offset + 3] = index.x;
            buf[offset + 4] = index.y;
            buf[offset + 5] = index.z;
            buf[offset + 6] = (wrist.x + mcp.x) * 0.5f;
            buf[offset + 7] = (wrist.y + mcp.y) * 0.5f;
            buf[offset + 8] = (wrist.z + mcp.z) * 0.5f;
            buf[offset + 9] = ray.origin[0];
            buf[offset + 10] = ray.origin[1];
            buf[offset + 11] = ray.origin[2];
            buf[offset + 12] = ray.direction[0];
            buf[offset + 13] = ray.direction[1];
            buf[offset + 14] = ray.direction[2];
            buf[offset + 15] = hand.trackingConfidence;
        };

        packHand(true, 0);
        packHand(false, 16);
    }

    env->SetFloatArrayRegion(outFloats, 0, 32, buf);
    return flags;
}

JNIEXPORT jint JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeGetHandTrackingDots(
    JNIEnv* env, jobject /*thiz*/, jfloatArray leftDots, jfloatArray rightDots
) {
    std::lock_guard<std::mutex> lk(gHandTrackerMtx);
    auto* tracker = getOrCreateHandTracker();
    int mask = 0;

    auto fillDots = [&](bool isLeft, jfloatArray outArray) {
        if (!outArray) return;
        float tx, ty, tz, ix, iy, iz;
        if (tracker->getThumbAndIndexPositions(isLeft, tx, ty, tz, ix, iy, iz)) {
            const auto& hand = tracker->getHand(isLeft);
            bool pinching = tracker->isPinching(isLeft);
            jfloat data[8] = {
                tx, ty, tz,
                ix, iy, iz,
                pinching ? 1.0f : 0.0f,
                hand.trackingConfidence
            };
            env->SetFloatArrayRegion(outArray, 0, 8, data);
            mask |= (isLeft ? 1 : 2);
        }
    };

    fillDots(true, leftDots);
    fillDots(false, rightDots);

    return mask;
}

JNIEXPORT jint JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeGetHandPointers(
    JNIEnv* env, jobject /*thiz*/, jfloatArray leftRay, jfloatArray rightRay
) {
    std::lock_guard<std::mutex> lk(gHandTrackerMtx);
    auto* tracker = getOrCreateHandTracker();
    int mask = 0;

    const auto& leftHand = tracker->getHand(true);
    if (leftHand.isTracked && leftRay) {
        auto ray = spatial::tracking::HandTrackingQnn::computeIndexPointerRay(leftHand);
        jfloat rayData[6] = {
            ray.origin[0], ray.origin[1], ray.origin[2],
            ray.direction[0], ray.direction[1], ray.direction[2]
        };
        env->SetFloatArrayRegion(leftRay, 0, 6, rayData);
        mask |= 1;
    }

    const auto& rightHand = tracker->getHand(false);
    if (rightHand.isTracked && rightRay) {
        auto ray = spatial::tracking::HandTrackingQnn::computeIndexPointerRay(rightHand);
        jfloat rayData[6] = {
            ray.origin[0], ray.origin[1], ray.origin[2],
            ray.direction[0], ray.direction[1], ray.direction[2]
        };
        env->SetFloatArrayRegion(rightRay, 0, 6, rayData);
        mask |= 2;
    }

    return mask;
}

JNIEXPORT jint JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeGetPinchState(JNIEnv* /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lk(gHandTrackerMtx);
    auto* tracker = getOrCreateHandTracker();
    int mask = 0;
    if (tracker->isPinching(true)) mask |= 1;
    if (tracker->isPinching(false)) mask |= 2;
    return mask;
}

JNIEXPORT jint JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeGetFistState(JNIEnv* /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lk(gHandTrackerMtx);
    auto* tracker = getOrCreateHandTracker();
    int mask = 0;
    if (tracker->isFist(true)) mask |= 1;
    if (tracker->isFist(false)) mask |= 2;
    return mask;
}

JNIEXPORT jint JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeGetOpenHandState(JNIEnv* /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lk(gHandTrackerMtx);
    auto* tracker = getOrCreateHandTracker();
    int mask = 0;
    if (tracker->isOpenHand(true)) mask |= 1;
    if (tracker->isOpenHand(false)) mask |= 2;
    return mask;
}

JNIEXPORT jint JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeGetPinchPositions(
    JNIEnv* env, jobject /*thiz*/, jfloatArray leftPos, jfloatArray rightPos
) {
    std::lock_guard<std::mutex> lk(gHandTrackerMtx);
    auto* tracker = getOrCreateHandTracker();
    int mask = 0;

    const auto& leftHand = tracker->getHand(true);
    if (leftHand.isTracked && leftPos) {
        const auto& tip = leftHand.joints[spatial::tracking::INDEX_FINGER_TIP];
        jfloat pos[3] = {tip.x, tip.y, tip.z};
        env->SetFloatArrayRegion(leftPos, 0, 3, pos);
        mask |= 1;
    }

    const auto& rightHand = tracker->getHand(false);
    if (rightHand.isTracked && rightPos) {
        const auto& tip = rightHand.joints[spatial::tracking::INDEX_FINGER_TIP];
        jfloat pos[3] = {tip.x, tip.y, tip.z};
        env->SetFloatArrayRegion(rightPos, 0, 3, pos);
        mask |= 2;
    }

    return mask;
}

JNIEXPORT jint JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeGetHandPositions(
    JNIEnv* env, jobject /*thiz*/, jfloatArray leftPos, jfloatArray rightPos
) {
    std::lock_guard<std::mutex> lk(gHandTrackerMtx);
    auto* tracker = getOrCreateHandTracker();
    int mask = 0;

    auto fillPos = [&](bool isLeft, jfloatArray outArray) {
        if (!outArray) return;
        const auto& hand = tracker->getHand(isLeft);
        if (hand.isTracked) {
            const auto& wrist = hand.joints[spatial::tracking::WRIST];
            const auto& mcp = hand.joints[spatial::tracking::MIDDLE_FINGER_MCP];
            jfloat pos[3] = {
                (wrist.x + mcp.x) * 0.5f,
                (wrist.y + mcp.y) * 0.5f,
                (wrist.z + mcp.z) * 0.5f
            };
            env->SetFloatArrayRegion(outArray, 0, 3, pos);
            mask |= (isLeft ? 1 : 2);
        }
    };

    fillPos(true, leftPos);
    fillPos(false, rightPos);
    return mask;
}

JNIEXPORT jboolean JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeIsLookingAtPalm(JNIEnv* /*env*/, jobject /*thiz*/, jboolean isLeft) {
    std::lock_guard<std::mutex> lk(gHandTrackerMtx);
    auto* tracker = getOrCreateHandTracker();
    const auto& hand = tracker->getHand(isLeft);
    if (!hand.isTracked) return JNI_FALSE;
    return spatial::tracking::HandTrackingQnn::isLookingAtPalm(hand) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeIsThumbFacingViewpoint(
    JNIEnv* /*env*/, jobject /*thiz*/, jboolean isLeft
) {
    std::lock_guard<std::mutex> lk(gHandTrackerMtx);
    auto* tracker = getOrCreateHandTracker();
    return tracker->isThumbFacingViewpoint(isLeft) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeDetectTwoHandClaspClose(
    JNIEnv* /*env*/, jobject /*thiz*/, jboolean primaryIsLeft, jfloat maxDistanceMeters
) {
    std::lock_guard<std::mutex> lk(gHandTrackerMtx);
    auto* tracker = getOrCreateHandTracker();
    return tracker->detectTwoHandClaspClose(primaryIsLeft, maxDistanceMeters) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeGetTwoHandTransform(
    JNIEnv* env, jobject /*thiz*/,
    jfloatArray initLeftPos, jfloatArray initRightPos,
    jfloatArray outTransform
) {
    if (!initLeftPos || !initRightPos || !outTransform) return JNI_FALSE;
    std::lock_guard<std::mutex> lk(gHandTrackerMtx);
    auto* tracker = getOrCreateHandTracker();
    const auto& leftHand = tracker->getHand(true);
    const auto& rightHand = tracker->getHand(false);
    if (!leftHand.isTracked || !rightHand.isTracked) return JNI_FALSE;

    jfloat iL[3], iR[3];
    env->GetFloatArrayRegion(initLeftPos, 0, 3, iL);
    env->GetFloatArrayRegion(initRightPos, 0, 3, iR);

    const auto& cL = leftHand.joints[spatial::tracking::INDEX_FINGER_TIP];
    const auto& cR = rightHand.joints[spatial::tracking::INDEX_FINGER_TIP];

    std::array<float, 3> initH1 = {iL[0], iL[1], iL[2]};
    std::array<float, 3> initH2 = {iR[0], iR[1], iR[2]};
    std::array<float, 3> currH1 = {cL.x, cL.y, cL.z};
    std::array<float, 3> currH2 = {cR.x, cR.y, cR.z};

    spatial::tracking::HandTrackingQnn::TwoHandTransform tf;
    if (!spatial::tracking::HandTrackingQnn::computeTwoHandTransform(initH1, initH2, currH1, currH2, tf)) {
        return JNI_FALSE;
    }

    // outTransform: [scaleFactor, tx, ty, tz, yawDeltaRadians]
    jfloat res[5] = {
        tf.scaleFactor,
        tf.translationDelta[0],
        tf.translationDelta[1],
        tf.translationDelta[2],
        tf.yawDeltaRadians
    };
    env->SetFloatArrayRegion(outTransform, 0, 5, res);
    return JNI_TRUE;
}

JNIEXPORT jfloat JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeComputeStereoDepthForSequence(
    JNIEnv* /*env*/, jobject /*thiz*/,
    jint frameSequence,
    jfloat normWristX, jfloat normWristY,
    jfloat normMcpX, jfloat normMcpY,
    jfloat maxAvgSad
) {
    std::lock_guard<std::mutex> lk(gCarinaFrame.mtx);
    if (gCarinaFrame.latestSequence == 0) {
        return 0.0f;
    }

    const CarinaFrameSlot* selected = nullptr;
    if (frameSequence > 0) {
        const CarinaFrameSlot& candidate = gCarinaFrame.slots[static_cast<uint32_t>(frameSequence) % kCarinaRingSize];
        if (candidate.sequence == static_cast<uint32_t>(frameSequence) && !candidate.left.empty() && !candidate.right.empty()) {
            selected = &candidate;
        }
    }
    if (!selected) {
        const CarinaFrameSlot& latest = gCarinaFrame.slots[gCarinaFrame.latestSequence % kCarinaRingSize];
        if (!latest.left.empty() && !latest.right.empty()) {
            selected = &latest;
        }
    }
    if (!selected || selected->width <= 0 || selected->height <= 0) {
        return 0.0f;
    }

    auto res = spatial::tracking::computeStereoDepthFromImages(
        selected->left.data(),
        selected->right.data(),
        selected->width,
        selected->height,
        normWristX,
        normWristY,
        normMcpX,
        normMcpY,
        maxAvgSad > 1.0f ? maxAvgSad : 28.0f
    );
    return res.valid ? res.depthMeters : 0.0f;
}

JNIEXPORT jfloat JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeComputeStereoDepth(
    JNIEnv* env, jobject thiz,
    jfloat normWristX, jfloat normWristY,
    jfloat normMcpX, jfloat normMcpY
) {
    return Java_com_spatial_xr_bridge_NativeBridge_nativeComputeStereoDepthForSequence(
        env, thiz, -1, normWristX, normWristY, normMcpX, normMcpY, 28.0f
    );
}

JNIEXPORT jboolean JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeStartAtwThread(JNIEnv* /*env*/, jobject /*thiz*/) {
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeStopAtwThread(JNIEnv* /*env*/, jobject /*thiz*/) {
}

JNIEXPORT void JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeSubmitEyeFrame(JNIEnv* /*env*/, jobject /*thiz*/, jint /*eyeIndex*/, jint /*textureId*/, jlong /*poseTimestampNs*/) {
}

JNIEXPORT jboolean JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeVitureCreate(JNIEnv* /*env*/, jobject /*thiz*/, jint productId, jint fd) {
    if (gCarinaPollRunning) {
        gCarinaPollRunning = false;
        if (gCarinaPollThread.joinable()) {
            gCarinaPollThread.join();
        }
    }

    std::lock_guard<std::mutex> lk(gVitureHandleMtx);
    if (gVitureHandle) {
        xr_device_provider_stop(gVitureHandle);
        xr_device_provider_shutdown(gVitureHandle);
        xr_device_provider_destroy(gVitureHandle);
        gVitureHandle = nullptr;
    }
    gLast3DMode = -1;
    gLastFilmMode = -1;

    gVitureHandle = xr_device_provider_create(productId, fd);
    if (!gVitureHandle) {
        LOGE("xr_device_provider_create failed for PID 0x%04x, fd %d", productId, fd);
        return JNI_FALSE;
    }
    LOGI("Viture device provider created for PID 0x%04x, fd %d", productId, fd);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeVitureStartCarina(JNIEnv* /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lk(gVitureHandleMtx);
    if (!gVitureHandle) {
        LOGE("nativeVitureStartCarina: gVitureHandle is null");
        return JNI_FALSE;
    }

    xr_device_provider_set_dof_type_carina(gVitureHandle, 1);
    xr_device_provider_register_callbacks_carina(gVitureHandle, nullptr, nullptr, nullptr, onCarinaCamera);

    int initRes = xr_device_provider_initialize(gVitureHandle, nullptr, nullptr);
    if (initRes != VITURE_GLASSES_SUCCESS) {
        LOGE("xr_device_provider_initialize failed: %d", initRes);
        return JNI_FALSE;
    }

    int startRes = xr_device_provider_start(gVitureHandle);
    if (startRes != VITURE_GLASSES_SUCCESS) {
        LOGE("xr_device_provider_start failed: %d", startRes);
        return JNI_FALSE;
    }

    int expRes = xr_device_provider_set_auto_exposure_carina(gVitureHandle);
    if (expRes != VITURE_GLASSES_SUCCESS) {
        expRes = xr_device_provider_set_manual_exposure_carina(gVitureHandle, 8.0f, 15);
    }
    LOGI("Carina exposure set result (auto-exposure first): %d", expRes);

    if (!gCarinaPollRunning) {
        gCarinaPollRunning = true;
        gCarinaPollThread = std::thread(carinaPollWorker);
    }

    LOGI("Carina device and stereo cameras started successfully");
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeVitureStop(JNIEnv* /*env*/, jobject /*thiz*/) {
    if (gCarinaPollRunning) {
        gCarinaPollRunning = false;
        if (gCarinaPollThread.joinable()) {
            gCarinaPollThread.join();
        }
    }
    std::lock_guard<std::mutex> lk(gVitureHandleMtx);
    if (gVitureHandle) {
        xr_device_provider_stop(gVitureHandle);
        xr_device_provider_shutdown(gVitureHandle);
        xr_device_provider_destroy(gVitureHandle);
        gVitureHandle = nullptr;
    }
    gLast3DMode = -1;
    gLastFilmMode = -1;
    if (gVitureCameraHandle) {
        xr_camera_provider_stop(gVitureCameraHandle);
        xr_camera_provider_destroy(gVitureCameraHandle);
        gVitureCameraHandle = nullptr;
    }
    return JNI_TRUE;
}

JNIEXPORT jintArray JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeVitureGetCarinaFrame(JNIEnv* env, jobject /*thiz*/, jbyteArray outLeftFrame) {
    if (!outLeftFrame) return nullptr;

    std::lock_guard<std::mutex> lk(gCarinaFrame.mtx);
    if (gCarinaFrame.latestSequence == 0 || gCarinaFrame.latestSequence == gCarinaFrame.lastReadSequence) {
        return nullptr;
    }

    const CarinaFrameSlot& slot = gCarinaFrame.slots[gCarinaFrame.latestSequence % kCarinaRingSize];
    if (slot.left.empty()) {
        return nullptr;
    }

    gCarinaFrame.lastReadSequence = slot.sequence;
    jsize maxLen = env->GetArrayLength(outLeftFrame);
    jsize copyLen = std::min(maxLen, static_cast<jsize>(slot.left.size()));

    env->SetByteArrayRegion(outLeftFrame, 0, copyLen,
                            reinterpret_cast<const jbyte*>(slot.left.data()));

    jintArray dims = env->NewIntArray(3);
    jint d[3] = {slot.width, slot.height, static_cast<jint>(slot.sequence)};
    env->SetIntArrayRegion(dims, 0, 3, d);
    return dims;
}

JNIEXPORT jint JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeVitureGetCameraVid(JNIEnv* /*env*/, jobject /*thiz*/, jint glassesPid) {
    return xr_camera_provider_get_camera_vid(glassesPid);
}

JNIEXPORT jint JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeVitureGetCameraPid(JNIEnv* /*env*/, jobject /*thiz*/, jint glassesPid) {
    return xr_camera_provider_get_camera_pid(glassesPid);
}

JNIEXPORT jboolean JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeVitureCameraCreate(JNIEnv* /*env*/, jobject /*thiz*/, jint vid, jint pid, jint fd) {
    if (gVitureCameraHandle) {
        xr_camera_provider_destroy(gVitureCameraHandle);
        gVitureCameraHandle = nullptr;
    }
    gVitureCameraHandle = xr_camera_provider_create(vid, pid, fd);
    return gVitureCameraHandle != nullptr ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeVitureCameraStart(JNIEnv* /*env*/, jobject /*thiz*/) {
    if (!gVitureCameraHandle) return JNI_FALSE;
    int rc = xr_camera_provider_start(gVitureCameraHandle, onRgbCamera, nullptr);
    return rc == VITURE_GLASSES_SUCCESS ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeVitureCameraStop(JNIEnv* /*env*/, jobject /*thiz*/) {
    if (!gVitureCameraHandle) return JNI_TRUE;
    xr_camera_provider_stop(gVitureCameraHandle);
    xr_camera_provider_destroy(gVitureCameraHandle);
    gVitureCameraHandle = nullptr;
    return JNI_TRUE;
}

JNIEXPORT jbyteArray JNICALL
Java_com_spatial_xr_bridge_NativeBridge_nativeVitureCameraGetFrame(JNIEnv* env, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lk(gRgbCameraFrame.mtx);
    if (gRgbCameraFrame.sequence == gRgbCameraFrame.lastRead || gRgbCameraFrame.data.empty()) {
        return nullptr;
    }
    gRgbCameraFrame.lastRead = gRgbCameraFrame.sequence;
    jsize sz = static_cast<jsize>(gRgbCameraFrame.data.size());
    jbyteArray arr = env->NewByteArray(sz);
    env->SetByteArrayRegion(arr, 0, sz, reinterpret_cast<const jbyte*>(gRgbCameraFrame.data.data()));
    return arr;
}

} // extern "C"
