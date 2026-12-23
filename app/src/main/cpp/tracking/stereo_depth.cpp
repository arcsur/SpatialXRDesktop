#include "stereo_depth.hpp"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <limits>

namespace spatial::tracking {

namespace {
constexpr int kPatchRadius = 5; // 11x11 patch
constexpr int kPatchPixels = (2 * kPatchRadius + 1) * (2 * kPatchRadius + 1); // 121
constexpr int kMinDisparity = 16;
constexpr int kMaxDisparity = 115;
// Baseline B = 0.064m, Focal length f_px = 368px => f*B = 23.552
constexpr float kFbConstant = 23.552f;
constexpr float kMinDepthMeters = -1.30f;
constexpr float kMaxDepthMeters = -0.22f;

struct FeatureMatch {
    float disparityPx{-1.0f};
    float avgSad{255.0f};
    bool valid{false};
};

FeatureMatch matchFeature(
    const uint8_t* leftImg,
    const uint8_t* rightImg,
    int width,
    int height,
    float nx,
    float ny,
    float maxAvgSad,
    float minPatchAvgAbsDev
) {
    FeatureMatch out{};
    int lx = static_cast<int>(nx * width);
    int ly = static_cast<int>(ny * height);

    if (lx - kPatchRadius < 0 || lx + kPatchRadius >= width ||
        ly - kPatchRadius - 1 < 0 || ly + kPatchRadius + 1 >= height) {
        return out;
    }

    // 1. Texture / contrast gate: reject flat, saturated, or blank patches
    uint32_t sumL = 0;
    for (int v = -kPatchRadius; v <= kPatchRadius; ++v) {
        int leftRow = (ly + v) * width;
        for (int u = -kPatchRadius; u <= kPatchRadius; ++u) {
            sumL += leftImg[leftRow + (lx + u)];
        }
    }
    float meanL = static_cast<float>(sumL) / static_cast<float>(kPatchPixels);
    float absDevSum = 0.0f;
    for (int v = -kPatchRadius; v <= kPatchRadius; ++v) {
        int leftRow = (ly + v) * width;
        for (int u = -kPatchRadius; u <= kPatchRadius; ++u) {
            absDevSum += std::abs(static_cast<float>(leftImg[leftRow + (lx + u)]) - meanL);
        }
    }
    float avgAbsDev = absDevSum / static_cast<float>(kPatchPixels);
    if (avgAbsDev < minPatchAvgAbsDev) {
        return out;
    }

    // 2. Epipolar horizontal SAD search with small vertical tolerance (dy in [-1, 1])
    int minDisp = kMinDisparity;
    int maxDisp = std::min(kMaxDisparity, lx - kPatchRadius);
    if (minDisp >= maxDisp) {
        return out;
    }

    auto computeSadAt = [&](int d, int dy) -> uint32_t {
        uint32_t sad = 0;
        for (int v = -kPatchRadius; v <= kPatchRadius; ++v) {
            int leftRow = (ly + v) * width;
            int rightRow = (ly + dy + v) * width;
            for (int u = -kPatchRadius; u <= kPatchRadius; ++u) {
                int lVal = static_cast<int>(leftImg[leftRow + (lx + u)]);
                int rVal = static_cast<int>(rightImg[rightRow + (lx - d + u)]);
                sad += static_cast<uint32_t>(std::abs(lVal - rVal));
            }
        }
        return sad;
    };

    int bestDisp = -1;
    int bestDy = 0;
    uint32_t minSad = std::numeric_limits<uint32_t>::max();

    for (int d = minDisp; d <= maxDisp; ++d) {
        for (int dy = -1; dy <= 1; ++dy) {
            uint32_t sad = computeSadAt(d, dy);
            if (sad < minSad) {
                minSad = sad;
                bestDisp = d;
                bestDy = dy;
            }
        }
    }

    if (bestDisp <= 0) {
        return out;
    }

    // 3. SAD confidence gate: reject poor matches (occlusion, motion blur, lighting mismatch)
    float avgSad = static_cast<float>(minSad) / static_cast<float>(kPatchPixels);
    if (avgSad > maxAvgSad) {
        out.avgSad = avgSad;
        return out;
    }

    // 4. Sub-pixel parabolic refinement along the SAME bestDy epipolar line
    float subDisp = static_cast<float>(bestDisp);
    if (bestDisp > minDisp && bestDisp < maxDisp) {
        uint32_t s0 = computeSadAt(bestDisp - 1, bestDy);
        uint32_t s1 = minSad;
        uint32_t s2 = computeSadAt(bestDisp + 1, bestDy);
        float denom = 2.0f * (static_cast<float>(s0) - 2.0f * static_cast<float>(s1) + static_cast<float>(s2));
        if (std::abs(denom) > 1e-4f) {
            float delta = (static_cast<float>(s0) - static_cast<float>(s2)) / denom;
            if (std::abs(delta) < 1.0f) {
                subDisp += delta;
            }
        }
    }

    out.disparityPx = subDisp;
    out.avgSad = avgSad;
    out.valid = (subDisp > 12.0f);
    return out;
}
} // namespace

StereoDepthResult computeStereoDepthFromImages(
    const uint8_t* leftImg,
    const uint8_t* rightImg,
    int width,
    int height,
    float normWristX,
    float normWristY,
    float normMcpX,
    float normMcpY,
    float maxAvgSad,
    float minPatchAvgAbsDev
) {
    StereoDepthResult result{};
    if (!leftImg || !rightImg || width <= 0 || height <= 0) {
        return result;
    }

    FeatureMatch m1 = matchFeature(leftImg, rightImg, width, height, normWristX, normWristY, maxAvgSad, minPatchAvgAbsDev);
    FeatureMatch m2 = matchFeature(leftImg, rightImg, width, height, normMcpX, normMcpY, maxAvgSad, minPatchAvgAbsDev);

    float validDispSum = 0.0f;
    float validSadSum = 0.0f;
    int count = 0;
    if (m1.valid) {
        validDispSum += m1.disparityPx;
        validSadSum += m1.avgSad;
        count++;
    }
    if (m2.valid) {
        validDispSum += m2.disparityPx;
        validSadSum += m2.avgSad;
        count++;
    }

    if (count == 0) {
        result.avgSad = std::min(m1.avgSad, m2.avgSad);
        return result;
    }

    float avgDisp = validDispSum / static_cast<float>(count);
    float depth = -kFbConstant / avgDisp;
    depth = std::clamp(depth, kMinDepthMeters, kMaxDepthMeters);

    result.depthMeters = depth;
    result.disparityPx = avgDisp;
    result.avgSad = validSadSum / static_cast<float>(count);
    result.valid = true;
    return result;
}

} // namespace spatial::tracking
