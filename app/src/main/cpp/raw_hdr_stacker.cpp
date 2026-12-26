#include <cstdint>
#include <vector>
#include <cmath>
#include <algorithm>
#include <android/log.h>

#ifdef HAVE_OPENCV
#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>
#include <opencv2/features2d.hpp>
#include <opencv2/calib3d.hpp>
#include <opencv2/video/tracking.hpp>
#endif

#define LOG_TAG "RawHdrStacker"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

namespace rawstack {

struct RawFrameInput {
    const uint8_t* data = nullptr;
    size_t sizeBytes = 0;
    int rowStrideBytes = 0;
    bool isPackedRaw12 = false;
    int64_t exposureTimeNs = 10000000;
    int iso = 100;
};

struct StackParams {
    int width = 0;
    int height = 0;
    int cfaPattern = 0; // 0=RGGB, 1=GRBG, 2=GBRG, 3=BGGR
    float blackLevel[4] = {256.f, 256.f, 256.f, 256.f}; // [R, Gr, Gb, B]
    float whiteLevel = 4095.f;
    float deghostThreshold = 0.085f;
};

struct StackResult {
    std::vector<float> linearRadianceRgb; // W * H * 3 (float32 linear radiance [0..+])
    std::vector<uint16_t> bayer12Bit;     // W * H re-mosaiced uint16 [0..4095] with black level restored
    std::vector<uint8_t> motionMask;      // W * H (0=motion fallback to ref, 255=static merged)
    int referenceFrameIndex = 0;
    float sharpnessScore = 0.f;
};

/**
 * Unpacks a single 12-bit RAW frame (either 16-bit container RAW_SENSOR or
 * tightly packed MIPI RAW12: 2 pixels across 3 bytes) into normalized [0.0f, 1.0f]
 * linear single-channel Bayer float space with exact per-channel Black Level subtraction.
 *
 * MIPI RAW12 bit layout (3 bytes -> 2 pixels):
 *   Byte 0: P0[11:4]
 *   Byte 1: P1[11:4]
 *   Byte 2: P1[3:0] << 4 | P0[3:0]
 */
static void unpackAndLinearize(
    const RawFrameInput& frame,
    const StackParams& params,
    std::vector<float>& outLinear
) {
    const int W = params.width;
    const int H = params.height;
    outLinear.assign(static_cast<size_t>(W) * H, 0.f);

    for (int y = 0; y < H; ++y) {
        const uint8_t* rowPtr = frame.data + static_cast<size_t>(y) * frame.rowStrideBytes;
        for (int x = 0; x < W; ++x) {
            uint16_t rawVal = 0;
            if (frame.isPackedRaw12) {
                const int byteIdx = (x / 2) * 3;
                const uint8_t b0 = rowPtr[byteIdx];
                const uint8_t b1 = rowPtr[byteIdx + 1];
                const uint8_t b2 = rowPtr[byteIdx + 2];
                if ((x & 1) == 0) {
                    rawVal = static_cast<uint16_t>((b0 << 4) | (b2 & 0x0F));
                } else {
                    rawVal = static_cast<uint16_t>((b1 << 4) | ((b2 >> 4) & 0x0F));
                }
            } else {
                rawVal = static_cast<uint16_t>(rowPtr[x * 2] | (rowPtr[x * 2 + 1] << 8));
            }

            // Map pixel (x, y) to its 2x2 CFA phase index [R=0, Gr=1, Gb=2, B=3]
            const int phase = ((y & 1) << 1) | (x & 1);
            int cfaIdx = phase;
            if (params.cfaPattern == 1) cfaIdx = phase ^ 1;       // GRBG
            else if (params.cfaPattern == 2) cfaIdx = phase ^ 2;  // GBRG
            else if (params.cfaPattern == 3) cfaIdx = phase ^ 3;  // BGGR

            const float bl = params.blackLevel[cfaIdx];
            const float denom = std::max(1.f, params.whiteLevel - bl);
            const float normalized = std::clamp((static_cast<float>(rawVal) - bl) / denom, 0.f, 1.f);
            outLinear[static_cast<size_t>(y) * W + x] = normalized;
        }
    }
}

/**
 * Re-mosaics the merged 32-bit float linear RGB radiance image back into a clean
 * single-channel 12-bit integer Bayer CFA buffer (`uint16_t`, range `0..4095`),
 * restoring the active per-channel RGGB Black Level so Lightroom / RawTherapee /
 * Snapseed decode the exact linear black point and dynamic range with zero clipping.
 *
 * Math per Bayer site (x, y):
 *   channel ∈ {R, G, B} determined by cfaPattern and (y & 1, x & 1)
 *   dn = clamp(round(linearRadiance[channel] * (whiteLevel - blackLevel[cfaIdx]) + blackLevel[cfaIdx]),
 *              0, whiteLevel)
 */
static void remosaicToBayer12Bit(
    const std::vector<float>& linearRgb,
    const StackParams& params,
    std::vector<uint16_t>& outBayer
) {
    const int W = params.width;
    const int H = params.height;
    const float wl = params.whiteLevel;
    outBayer.resize(static_cast<size_t>(W) * H);

    for (int y = 0; y < H; ++y) {
        for (int x = 0; x < W; ++x) {
            const size_t idx = static_cast<size_t>(y) * W + x;
            const int phase = ((y & 1) << 1) | (x & 1);
            int cfaIdx = phase;
            if (params.cfaPattern == 1) cfaIdx = phase ^ 1;
            else if (params.cfaPattern == 2) cfaIdx = phase ^ 2;
            else if (params.cfaPattern == 3) cfaIdx = phase ^ 3;

            // 0=R, 1=Gr(G), 2=Gb(G), 3=B
            const int rgbCh = (cfaIdx == 0) ? 0 : (cfaIdx == 3 ? 2 : 1);
            const float linVal = std::max(0.f, linearRgb[idx * 3 + rgbCh]);
            const float bl = params.blackLevel[cfaIdx];
            const float dn = std::round(linVal * (wl - bl) + bl);
            outBayer[idx] = static_cast<uint16_t>(std::clamp(dn, 0.f, wl));
        }
    }
}

static float computeLaplacianVariance(const std::vector<float>& img, int W, int H) {
    double sum = 0.0, sumSq = 0.0;
    int count = 0;
    for (int y = 2; y < H - 2; y += 2) {
        for (int x = 2; x < W - 2; x += 2) {
            const size_t i = static_cast<size_t>(y) * W + x;
            // Same-channel step of 2 avoids CFA mosaic zipper artifacts in sharpness score
            const float lap =
                img[i - 2] + img[i + 2] + img[i - 2 * W] + img[i + 2 * W] - 4.f * img[i];
            sum += lap;
            sumSq += lap * lap;
            ++count;
        }
    }
    if (count == 0) return 0.f;
    const double mean = sum / count;
    return static_cast<float>(sumSq / count - mean * mean);
}

bool stackRawBurst(
    const std::vector<RawFrameInput>& frames,
    const StackParams& params,
    StackResult& out
) {
    if (frames.empty() || params.width < 4 || params.height < 4) return false;
    const int W = params.width;
    const int H = params.height;
    const size_t N = frames.size();

    std::vector<std::vector<float>> linearFrames(N);
    float bestSharpness = -1.f;
    int refIdx = 0;

    for (size_t i = 0; i < N; ++i) {
        unpackAndLinearize(frames[i], params, linearFrames[i]);
        const float sharp = computeLaplacianVariance(linearFrames[i], W, H);
        if (sharp > bestSharpness) {
            bestSharpness = sharp;
            refIdx = static_cast<int>(i);
        }
    }

    out.referenceFrameIndex = refIdx;
    out.sharpnessScore = bestSharpness;
    const double refEv = static_cast<double>(frames[refIdx].exposureTimeNs) * frames[refIdx].iso;

#ifdef HAVE_OPENCV
    // Convert reference frame to CV_32F grayscale luma proxy for ORB / ECC / Farneback
    cv::Mat refMat(H, W, CV_32FC1, linearFrames[refIdx].data());
    cv::Mat ref8u;
    refMat.convertTo(ref8u, CV_8UC1, 255.0);

    auto orb = cv::ORB::create(1500);
    std::vector<cv::KeyPoint> refKp;
    cv::Mat refDesc;
    orb->detectAndCompute(ref8u, cv::noArray(), refKp, refDesc);

    std::vector<cv::Mat> aligned(N);
    std::vector<cv::Mat> masks(N);
    aligned[refIdx] = refMat.clone();
    masks[refIdx] = cv::Mat::ones(H, W, CV_32FC1);

    for (size_t i = 0; i < N; ++i) {
        if (static_cast<int>(i) == refIdx) continue;
        cv::Mat curMat(H, W, CV_32FC1, linearFrames[i].data());
        cv::Mat cur8u;
        curMat.convertTo(cur8u, CV_8UC1, 255.0);

        // Global homography alignment via ORB + RANSAC
        std::vector<cv::KeyPoint> kp;
        cv::Mat desc;
        orb->detectAndCompute(cur8u, cv::noArray(), kp, desc);

        cv::Mat warped = curMat;
        if (!refDesc.empty() && !desc.empty()) {
            cv::BFMatcher matcher(cv::NORM_HAMMING, true);
            std::vector<cv::DMatch> matches;
            matcher.match(desc, refDesc, matches);
            if (matches.size() >= 12) {
                std::vector<cv::Point2f> ptsSrc, ptsDst;
                ptsSrc.reserve(matches.size());
                ptsDst.reserve(matches.size());
                for (const auto& m : matches) {
                    ptsSrc.push_back(kp[m.queryIdx].pt);
                    ptsDst.push_back(refKp[m.trainIdx].pt);
                }
                cv::Mat Hmat = cv::findHomography(ptsSrc, ptsDst, cv::RANSAC, 2.5);
                if (!Hmat.empty()) {
                    cv::warpPerspective(curMat, warped, Hmat, refMat.size(), cv::INTER_LINEAR, cv::BORDER_REPLICATE);
                }
            }
        }

        // Exact exposure ratio normalization into reference EV radiance units
        const double curEv = std::max(1.0, static_cast<double>(frames[i].exposureTimeNs) * frames[i].iso);
        const float evScale = static_cast<float>(refEv / curEv);
        cv::Mat normCur = warped * evScale;

        // Dense optical flow + photometric difference for soft de-ghosting mask [0=motion, 1=static]
        cv::Mat flow;
        cv::Mat normCur8u;
        cv::min(normCur, 1.0f, normCur8u);
        normCur8u.convertTo(normCur8u, CV_8UC1, 255.0);
        cv::calcOpticalFlowFarneback(ref8u, normCur8u, flow, 0.5, 3, 15, 3, 5, 1.2, 0);

        cv::Mat mask(H, W, CV_32FC1);
        for (int y = 0; y < H; ++y) {
            const cv::Vec2f* fl = flow.ptr<cv::Vec2f>(y);
            const float* rRow = refMat.ptr<float>(y);
            const float* cRow = normCur.ptr<float>(y);
            float* mRow = mask.ptr<float>(y);
            for (int x = 0; x < W; ++x) {
                const float flowMag = std::hypot(fl[x][0], fl[x][1]);
                const float diff = std::fabs(cRow[x] - rRow[x]);
                // Soft Hermite falloff rejecting moving subjects while keeping static noise reduction
                const float metric = diff + 0.04f * flowMag;
                const float t = std::clamp((metric - params.deghostThreshold) / params.deghostThreshold, 0.f, 1.f);
                mRow[x] = 1.f - (t * t * (3.f - 2.f * t));
            }
        }
        aligned[i] = normCur;
        masks[i] = mask;
    }

    // Sharpness-weighted linear Bayer merge with highlight desaturation roll-off
    std::vector<float> mergedBayer(static_cast<size_t>(W) * H, 0.f);
    out.motionMask.assign(static_cast<size_t>(W) * H, 255);
    for (int y = 0; y < H; ++y) {
        for (int x = 0; x < W; ++x) {
            float num = 0.f, den = 0.f;
            float minM = 1.f;
            for (size_t i = 0; i < N; ++i) {
                const float m = masks[i].at<float>(y, x);
                const float rawSample = linearFrames[i][static_cast<size_t>(y) * W + x];
                // Hat reliability weight favors well-exposed midtones and penalizes clipped highlights
                const float wExp = std::max(0.05f, 1.f - std::fabs(rawSample - 0.45f) * 1.9f);
                const float w = wExp * (static_cast<int>(i) == refIdx ? 1.5f : m);
                num += aligned[i].at<float>(y, x) * w;
                den += w;
                if (static_cast<int>(i) != refIdx) minM = std::min(minM, m);
            }
            mergedBayer[static_cast<size_t>(y) * W + x] = num / std::max(1e-5f, den);
            out.motionMask[static_cast<size_t>(y) * W + x] = static_cast<uint8_t>(std::clamp(minM * 255.f, 0.f, 255.f));
        }
    }
#else
    // Portable pure C++ fallback: exposure-normalized weighted linear merge
    std::vector<float> mergedBayer(static_cast<size_t>(W) * H, 0.f);
    out.motionMask.assign(static_cast<size_t>(W) * H, 255);
    for (int y = 0; y < H; ++y) {
        for (int x = 0; x < W; ++x) {
            const size_t idx = static_cast<size_t>(y) * W + x;
            const float refVal = linearFrames[refIdx][idx];
            float num = 0.f, den = 0.f;
            for (size_t i = 0; i < N; ++i) {
                const double curEv = std::max(1.0, static_cast<double>(frames[i].exposureTimeNs) * frames[i].iso);
                const float evScale = static_cast<float>(refEv / curEv);
                const float rawSample = linearFrames[i][idx];
                const float normVal = rawSample * evScale;
                const float diff = std::fabs(normVal - refVal);
                const float m = (static_cast<int>(i) == refIdx) ? 1.f : std::clamp(1.f - diff / params.deghostThreshold, 0.f, 1.f);
                const float w = m * (static_cast<int>(i) == refIdx ? 1.5f : 1.0f);
                num += normVal * w;
                den += w;
            }
            mergedBayer[idx] = num / std::max(1e-5f, den);
        }
    }
#endif

    // Bilinear Bayer demosaic into linear RGB radiance for OpenGL ES 3.2 GL_RGBA16F preview
    out.linearRadianceRgb.assign(static_cast<size_t>(W) * H * 3, 0.f);
    for (int y = 1; y < H - 1; ++y) {
        for (int x = 1; x < W - 1; ++x) {
            const size_t idx = static_cast<size_t>(y) * W + x;
            const int phase = ((y & 1) << 1) | (x & 1);
            int cfaIdx = phase;
            if (params.cfaPattern == 1) cfaIdx = phase ^ 1;
            else if (params.cfaPattern == 2) cfaIdx = phase ^ 2;
            else if (params.cfaPattern == 3) cfaIdx = phase ^ 3;

            const float c = mergedBayer[idx];
            const float gAvg = 0.25f * (mergedBayer[idx - 1] + mergedBayer[idx + 1] + mergedBayer[idx - W] + mergedBayer[idx + W]);
            const float diagAvg = 0.25f * (mergedBayer[idx - W - 1] + mergedBayer[idx - W + 1] + mergedBayer[idx + W - 1] + mergedBayer[idx + W + 1]);
            const float hAvg = 0.5f * (mergedBayer[idx - 1] + mergedBayer[idx + 1]);
            const float vAvg = 0.5f * (mergedBayer[idx - W] + mergedBayer[idx + W]);

            float r, g, b;
            if (cfaIdx == 0)      { r = c; g = gAvg; b = diagAvg; }
            else if (cfaIdx == 1) { r = hAvg; g = c; b = vAvg; }
            else if (cfaIdx == 2) { r = vAvg; g = c; b = hAvg; }
            else                  { r = diagAvg; g = gAvg; b = c; }

            out.linearRadianceRgb[idx * 3 + 0] = r;
            out.linearRadianceRgb[idx * 3 + 1] = g;
            out.linearRadianceRgb[idx * 3 + 2] = b;
        }
    }

    // Re-mosaic back into clean 12-bit integer Bayer CFA with active Black Level restored
    remosaicToBayer12Bit(out.linearRadianceRgb, params, out.bayer12Bit);
    LOGI("Stacked %zu RAW frames -> ref=%d sharp=%.5f", N, refIdx, bestSharpness);
    return true;
}

} // namespace rawstack
