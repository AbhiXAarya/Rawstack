#ifndef RAWSTACK_LJ92_CODEC_H
#define RAWSTACK_LJ92_CODEC_H

#include <cstdint>
#include <cstddef>
#include <vector>

namespace rawstack {

/**
 * Bit-Exact ITU-T T.81 / Lossless JPEG (SOF3, LJ92) encoder & decoder
 * tailored for DNG Compression = 7 with 12-bit (or 10/14/16-bit) Bayer CFA tiles.
 *
 * DNG Bayer Prediction Layout (RFC / Adobe DNG Spec 1.4, Section 6):
 *   A single-channel Bayer image of width W and height H is re-interpreted as a
 *   2-component interleaved image of width (W / 2) and height H:
 *     - Component 0 (even columns): R / Gb (or G / B depending on CFA phase)
 *     - Component 1 (odd columns):  Gr / B (or R / G depending on CFA phase)
 *   Because adjacent columns belong to different color filters, predicting across
 *   separate components avoids huge chroma prediction residuals and improves lossless
 *   compression ratio by ~12-18% while preserving 100% mathematical bit-exactness.
 */
struct Lj92Encoded {
    std::vector<uint8_t> bytes;
    int width = 0;
    int height = 0;
    int bitDepth = 12;
    int components = 2;
};

/**
 * Encodes a single-channel 12-bit Bayer buffer into a lossless JPEG (SOF3) stream.
 * Predictor 1: Px = Ra (left neighbor in the SAME color-plane component)
 *   - Row 0, Col 0: Px = 1 << (bitDepth - 1)
 *   - Row 0, Col > 0: Px = Ra
 *   - Row > 0, Col 0: Px = Rb (above neighbor in the SAME component)
 *   - Row > 0, Col > 0: Px = Ra (Predictor 1; exact modular 16-bit wrap)
 * Zero quantization is performed: decoded_pixel == original_pixel for every sample.
 */
bool encodeLj92Bayer(
    const uint16_t* bayerPixels,
    int width,
    int height,
    int bitDepth,
    Lj92Encoded& out
);

/**
 * Decodes an LJ92 stream back into a single-channel 16-bit-container Bayer buffer
 * for mathematical round-trip verification.
 */
bool decodeLj92Bayer(
    const uint8_t* jpegBytes,
    size_t byteCount,
    std::vector<uint16_t>& outPixels,
    int& outWidth,
    int& outHeight,
    int& outBitDepth
);

} // namespace rawstack

#endif // RAWSTACK_LJ92_CODEC_H
