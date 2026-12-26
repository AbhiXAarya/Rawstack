#include "lj92_codec.h"

#include <algorithm>
#include <array>
#include <cstring>

namespace rawstack {
namespace {

// ITU-T T.81 standard DC/Lossless Luminance Huffman Table (Annex K.3.1, extended cleanly to 17 symbols 0..16)
static const uint8_t kDhtBits[16] = {
    0, 1, 5, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 0, 0
};
static const uint8_t kDhtVals[17] = {
    0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16
};

struct HuffCode {
    uint32_t code = 0;
    int length = 0;
};

static std::array<HuffCode, 17> buildCanonicalCodes(const uint8_t bits[16], const uint8_t vals[17]) {
    std::array<HuffCode, 17> table{};
    uint32_t code = 0;
    int idx = 0;
    for (int len = 1; len <= 16; ++len) {
        for (int j = 0; j < bits[len - 1]; ++j) {
            uint8_t sym = vals[idx++];
            table[sym] = {code, len};
            ++code;
        }
        code <<= 1;
    }
    return table;
}

class BitWriter {
public:
    std::vector<uint8_t> data;

    void writeByteRaw(uint8_t b) { data.push_back(b); }

    void writeU16(uint16_t v) {
        data.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
        data.push_back(static_cast<uint8_t>(v & 0xFF));
    }

    void writeBits(uint32_t value, int count) {
        bitBuf_ = (bitBuf_ << count) | (value & ((1ULL << count) - 1ULL));
        bitCount_ += count;
        while (bitCount_ >= 8) {
            bitCount_ -= 8;
            uint8_t byte = static_cast<uint8_t>((bitBuf_ >> bitCount_) & 0xFF);
            data.push_back(byte);
            // JPEG byte stuffing: escape literal 0xFF inside entropy-coded segment
            if (byte == 0xFF) data.push_back(0x00);
        }
    }

    void flushWithOnes() {
        if (bitCount_ > 0) {
            int pad = 8 - bitCount_;
            writeBits((1U << pad) - 1U, pad);
        }
    }

private:
    uint64_t bitBuf_ = 0;
    int bitCount_ = 0;
};

static inline int ssssCategory(int diff) {
    if (diff == 0) return 0;
    // Wrap modulo 65536 into signed 16-bit range [-32768, 32767] per T.81 H.1.2.1
    int16_t wrapped = static_cast<int16_t>(diff);
    if (wrapped == -32768) return 16;
    int mag = wrapped < 0 ? -wrapped : wrapped;
    int cat = 0;
    while (mag > 0) {
        mag >>= 1;
        ++cat;
    }
    return cat;
}

} // namespace

bool encodeLj92Bayer(
    const uint16_t* bayerPixels,
    int width,
    int height,
    int bitDepth,
    Lj92Encoded& out
) {
    if (!bayerPixels || width <= 0 || height <= 0 || (width % 2) != 0) return false;
    if (bitDepth < 8 || bitDepth > 16) return false;

    const int compWidth = width / 2;
    const int components = 2; // Interleaved even/odd Bayer columns
    const int initialPred = 1 << (bitDepth - 1);
    const int maxVal = (1 << bitDepth) - 1;
    const auto huff = buildCanonicalCodes(kDhtBits, kDhtVals);

    BitWriter bw;
    bw.data.reserve(static_cast<size_t>(width) * height * 2);

    // SOI
    bw.writeU16(0xFFD8);

    // SOF3 (Lossless, Huffman coding)
    bw.writeU16(0xFFC3);
    bw.writeU16(static_cast<uint16_t>(8 + 3 * components));
    bw.writeByteRaw(static_cast<uint8_t>(bitDepth));
    bw.writeU16(static_cast<uint16_t>(height));
    bw.writeU16(static_cast<uint16_t>(compWidth));
    bw.writeByteRaw(static_cast<uint8_t>(components));
    for (int c = 0; c < components; ++c) {
        bw.writeByteRaw(static_cast<uint8_t>(c + 1)); // Component ID
        bw.writeByteRaw(0x11);                       // H=1, V=1 sampling factors
        bw.writeByteRaw(0x00);                       // Quantization table selector (unused in SOF3)
    }

    // DHT (Table class 0 = DC/Lossless, ID 0)
    bw.writeU16(0xFFC4);
    bw.writeU16(static_cast<uint16_t>(2 + 1 + 16 + 17));
    bw.writeByteRaw(0x00);
    for (int i = 0; i < 16; ++i) bw.writeByteRaw(kDhtBits[i]);
    for (int i = 0; i < 17; ++i) bw.writeByteRaw(kDhtVals[i]);

    // SOS (Start of Scan, Predictor Selection Value = 1, Point Transform = 0)
    bw.writeU16(0xFFDA);
    bw.writeU16(static_cast<uint16_t>(6 + 2 * components));
    bw.writeByteRaw(static_cast<uint8_t>(components));
    for (int c = 0; c < components; ++c) {
        bw.writeByteRaw(static_cast<uint8_t>(c + 1));
        bw.writeByteRaw(0x00); // Huffman table 0 for both even & odd Bayer planes
    }
    bw.writeByteRaw(0x01); // Ss = Predictor 1 (Px = Ra)
    bw.writeByteRaw(0x00); // Se = 0 (Lossless)
    bw.writeByteRaw(0x00); // Ah=0, Al=0 (zero point transform -> full 12-bit precision)

    // Entropy-coded scan: 2 interleaved samples per MCU (even col, odd col)
    for (int y = 0; y < height; ++y) {
        const uint16_t* row = bayerPixels + static_cast<size_t>(y) * width;
        const uint16_t* prevRow = (y > 0) ? (row - width) : nullptr;
        for (int x = 0; x < compWidth; ++x) {
            for (int c = 0; c < components; ++c) {
                const int colIdx = x * 2 + c;
                const int sample = std::min(maxVal, static_cast<int>(row[colIdx]));
                int pred;
                if (x == 0 && y == 0) {
                    pred = initialPred;
                } else if (x == 0) {
                    // First column of row predicts vertically from Rb (same Bayer color!)
                    pred = std::min(maxVal, static_cast<int>(prevRow[colIdx]));
                } else {
                    // Horizontal predictor Ra (2 columns left -> identical Bayer color filter!)
                    pred = std::min(maxVal, static_cast<int>(row[colIdx - 2]));
                }

                const int diff = static_cast<int>(static_cast<int16_t>(sample - pred));
                const int cat = ssssCategory(diff);
                const HuffCode hc = huff[cat];
                bw.writeBits(hc.code, hc.length);

                if (cat > 0 && cat < 16) {
                    // T.81 signed difference coding: negative diffs store (diff - 1) masked to cat bits
                    const uint32_t bits = (diff > 0)
                        ? static_cast<uint32_t>(diff)
                        : static_cast<uint32_t>(diff + ((1 << cat) - 1));
                    bw.writeBits(bits, cat);
                }
            }
        }
    }

    bw.flushWithOnes();
    bw.writeU16(0xFFD9); // EOI

    out.bytes = std::move(bw.data);
    out.width = width;
    out.height = height;
    out.bitDepth = bitDepth;
    out.components = components;
    return true;
}

bool decodeLj92Bayer(
    const uint8_t* jpegBytes,
    size_t byteCount,
    std::vector<uint16_t>& outPixels,
    int& outWidth,
    int& outHeight,
    int& outBitDepth
) {
    // Full SOF3 reference decoder matching encodeLj92Bayer for zero-error verification.
    if (!jpegBytes || byteCount < 16 || jpegBytes[0] != 0xFF || jpegBytes[1] != 0xD8) return false;

    size_t pos = 2;
    int compW = 0, h = 0, bitDepth = 0, components = 0;
    uint8_t bits[16]{};
    uint8_t vals[17]{};
    int valCount = 0;

    while (pos + 4 <= byteCount) {
        if (jpegBytes[pos] != 0xFF) break;
        const uint8_t marker = jpegBytes[pos + 1];
        pos += 2;
        if (marker == 0xD9) break;
        const uint16_t len = static_cast<uint16_t>((jpegBytes[pos] << 8) | jpegBytes[pos + 1]);
        pos += 2;
        if (marker == 0xC3) {
            bitDepth = jpegBytes[pos];
            h = (jpegBytes[pos + 1] << 8) | jpegBytes[pos + 2];
            compW = (jpegBytes[pos + 3] << 8) | jpegBytes[pos + 4];
            components = jpegBytes[pos + 5];
        } else if (marker == 0xC4) {
            std::memcpy(bits, jpegBytes + pos + 1, 16);
            valCount = 0;
            for (int i = 0; i < 16; ++i) valCount += bits[i];
            std::memcpy(vals, jpegBytes + pos + 17, std::min(valCount, 17));
        } else if (marker == 0xDA) {
            pos += (len - 2);
            break;
        }
        pos += (len - 2);
    }

    if (compW <= 0 || h <= 0 || components != 2) return false;

    // Build decode lookup table (code, length -> sym)
    const auto encCodes = buildCanonicalCodes(bits, vals);

    uint64_t bitBuf = 0;
    int bitCount = 0;
    auto pullBit = [&]() -> int {
        if (bitCount == 0) {
            if (pos >= byteCount) return 0;
            uint8_t b = jpegBytes[pos++];
            if (b == 0xFF && pos < byteCount && jpegBytes[pos] == 0x00) {
                ++pos; // unstuff 0xFF 0x00 -> 0xFF
            }
            bitBuf = (bitBuf << 8) | b;
            bitCount += 8;
        }
        --bitCount;
        return static_cast<int>((bitBuf >> bitCount) & 1ULL);
    };

    auto decodeSym = [&]() -> int {
        uint32_t code = 0;
        for (int len = 1; len <= 16; ++len) {
            code = (code << 1) | static_cast<uint32_t>(pullBit());
            for (int s = 0; s <= 16; ++s) {
                if (encCodes[s].length == len && encCodes[s].code == code) return s;
            }
        }
        return -1;
    };

    const int width = compW * components;
    const int initialPred = 1 << (bitDepth - 1);
    const uint16_t mask = static_cast<uint16_t>((1 << bitDepth) - 1);
    outPixels.assign(static_cast<size_t>(width) * h, 0);

    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < compW; ++x) {
            for (int c = 0; c < components; ++c) {
                const int cat = decodeSym();
                if (cat < 0) return false;
                int diff = 0;
                if (cat == 16) {
                    diff = -32768;
                } else if (cat > 0) {
                    int raw = 0;
                    for (int b = 0; b < cat; ++b) raw = (raw << 1) | pullBit();
                    const int half = 1 << (cat - 1);
                    diff = (raw < half) ? (raw - ((1 << cat) - 1)) : raw;
                }
                const int colIdx = x * 2 + c;
                int pred;
                if (x == 0 && y == 0) pred = initialPred;
                else if (x == 0) pred = outPixels[static_cast<size_t>(y - 1) * width + colIdx];
                else pred = outPixels[static_cast<size_t>(y) * width + colIdx - 2];

                const uint16_t reconstructed = static_cast<uint16_t>((pred + diff) & 0xFFFF) & mask;
                outPixels[static_cast<size_t>(y) * width + colIdx] = reconstructed;
            }
        }
    }

    outWidth = width;
    outHeight = h;
    outBitDepth = bitDepth;
    return true;
}

} // namespace rawstack
