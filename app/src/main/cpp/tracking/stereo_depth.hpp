#pragma once

#include <cstdint>

namespace spatial::tracking {

struct StereoDepthResult {
    float depthMeters{0.0f};
    float disparityPx{0.0f};
    float avgSad{0.0f};
    bool valid{false};
};

/**
 * 1D epipolar SAD stereo disparity matcher with texture variance check,
 * SAD confidence rejection, and vertical-offset-consistent sub-pixel parabolic refinement.
 */
StereoDepthResult computeStereoDepthFromImages(
    const uint8_t* leftImg,
    const uint8_t* rightImg,
    int width,
    int height,
    float normWristX,
    float normWristY,
    float normMcpX,
    float normMcpY,
    float maxAvgSad = 28.0f,
    float minPatchAvgAbsDev = 4.0f
);

} // namespace spatial::tracking
