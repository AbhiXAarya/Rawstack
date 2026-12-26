#include "lj92_codec.h"

#include <cstdint>
#include <cstring>
#include <fstream>
#include <vector>
#include <algorithm>

namespace rawstack {

struct DngMetadata {
    int width = 0;
    int height = 0;
    int bitDepth = 12;
    int cfaPattern = 0; // 0=RGGB, 1=GRBG, 2=GBRG, 3=BGGR
    float blackLevel[4] = {256.f, 256.f, 256.f, 256.f};
    float whiteLevel = 4095.f;
    float colorMatrix1[9] = {
        0.6722f, -0.0635f, -0.0963f,
        -0.4287f, 1.2460f, 0.2028f,
        -0.0908f, 0.2162f, 0.5668f
    };
    float asShotNeutral[3] = {0.52f, 1.0f, 0.62f};
    bool useLosslessLj92 = true;
};

struct TiffEntry {
    uint16_t tag;
    uint16_t type;   // 1=BYTE, 2=ASCII, 3=SHORT, 4=LONG, 5=RATIONAL, 10=SRATIONAL
    uint32_t count;
    uint32_t valueOrOffset;
};

static inline void putU16(std::vector<uint8_t>& buf, uint16_t v) {
    buf.push_back(static_cast<uint8_t>(v & 0xFF));
    buf.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
}
static inline void putU32(std::vector<uint8_t>& buf, uint32_t v) {
    for (int i = 0; i < 4; ++i) buf.push_back(static_cast<uint8_t>((v >> (i * 8)) & 0xFF));
}
static inline void putI32(std::vector<uint8_t>& buf, int32_t v) {
    putU32(buf, static_cast<uint32_t>(v));
}

bool exportDng12Bit(
    const uint16_t* bayer12Bit,
    const DngMetadata& meta,
    const char* outPath
) {
    if (!bayer12Bit || !outPath || meta.width <= 0 || meta.height <= 0) return false;

    std::vector<uint8_t> imagePayload;
    uint16_t compression = 1; // Uncompressed
    uint16_t bitsPerSample = 16; // Standard 16-bit container for uncompressed 12-bit RAW

    if (meta.useLosslessLj92) {
        Lj92Encoded encoded;
        if (!encodeLj92Bayer(bayer12Bit, meta.width, meta.height, meta.bitDepth, encoded)) {
            return false;
        }
        imagePayload = std::move(encoded.bytes);
        compression = 7; // Lossless JPEG (ITU-T T.81 SOF3 / LJ92)
        bitsPerSample = static_cast<uint16_t>(meta.bitDepth);
    } else {
        const size_t pixels = static_cast<size_t>(meta.width) * meta.height;
        imagePayload.resize(pixels * 2);
        std::memcpy(imagePayload.data(), bayer12Bit, pixels * 2);
    }

    // Little-endian TIFF/EP DNG header (II + 42 + IFD0 offset = 8)
    std::vector<uint8_t> file;
    file.reserve(4096 + imagePayload.size());
    file.push_back('I'); file.push_back('I');
    putU16(file, 42);
    putU32(file, 8);

    std::vector<TiffEntry> ifd;
    std::vector<uint8_t> extra;
    constexpr uint32_t kNumTags = 22;
    const uint32_t extraBase = 8 + 2 + kNumTags * 12 + 4;

    auto addRationals = [&](const float* vals, int count, bool isSigned) -> uint32_t {
        uint32_t off = extraBase + static_cast<uint32_t>(extra.size());
        for (int i = 0; i < count; ++i) {
            int32_t num = static_cast<int32_t>(vals[i] * 10000.f);
            if (isSigned) putI32(extra, num);
            else putU32(extra, static_cast<uint32_t>(std::max(0, num)));
            putU32(extra, 10000U);
        }
        return off;
    };

    const uint32_t blackOff = addRationals(meta.blackLevel, 4, false);
    const uint32_t cm1Off = addRationals(meta.colorMatrix1, 9, true);
    const uint32_t neutralOff = addRationals(meta.asShotNeutral, 3, false);

    uint32_t cfaBytes = 0x02010100U; // RGGB
    if (meta.cfaPattern == 1) cfaBytes = 0x02010001U;
    else if (meta.cfaPattern == 2) cfaBytes = 0x01000201U;
    else if (meta.cfaPattern == 3) cfaBytes = 0x00010102U;

    const uint32_t stripOffset = extraBase + static_cast<uint32_t>(extra.size());
    const uint32_t stripByteCount = static_cast<uint32_t>(imagePayload.size());

    // TIFF tags MUST be sorted strictly in ascending tag ID order per TIFF 6.0 spec
    ifd.push_back({0x00FE, 4, 1, 0});                                   // NewSubfileType (Full-res RAW)
    ifd.push_back({0x0100, 4, 1, static_cast<uint32_t>(meta.width)});   // ImageWidth
    ifd.push_back({0x0101, 4, 1, static_cast<uint32_t>(meta.height)});  // ImageLength
    ifd.push_back({0x0102, 3, 1, bitsPerSample});                       // BitsPerSample
    ifd.push_back({0x0103, 3, 1, compression});                         // Compression (1=None, 7=LJ92)
    ifd.push_back({0x0106, 3, 1, 32803});                               // PhotometricInterpretation = CFA
    ifd.push_back({0x0111, 4, 1, stripOffset});                         // StripOffsets
    ifd.push_back({0x0112, 3, 1, 1});                                   // Orientation
    ifd.push_back({0x0115, 3, 1, 1});                                   // SamplesPerPixel
    ifd.push_back({0x0116, 4, 1, static_cast<uint32_t>(meta.height)});  // RowsPerStrip
    ifd.push_back({0x0117, 4, 1, stripByteCount});                      // StripByteCounts
    ifd.push_back({0x011C, 3, 1, 1});                                   // PlanarConfiguration
    ifd.push_back({0x828D, 3, 2, 0x00020002U});                         // CFARepeatPatternDim (2x2)
    ifd.push_back({0x828E, 1, 4, cfaBytes});                            // CFAPattern
    ifd.push_back({0xC612, 1, 4, 0x00000401U});                         // DNGVersion 1.4.0.0
    ifd.push_back({0xC613, 1, 4, 0x00000401U});                         // DNGBackwardVersion 1.4.0.0
    ifd.push_back({0xC619, 3, 2, 0x00020002U});                         // BlackLevelRepeatDim (2x2)
    ifd.push_back({0xC61A, 5, 4, blackOff});                            // BlackLevel [R,Gr,Gb,B]
    ifd.push_back({0xC61D, 4, 1, static_cast<uint32_t>(meta.whiteLevel)}); // WhiteLevel (4095)
    ifd.push_back({0xC621, 10, 9, cm1Off});                             // ColorMatrix1
    ifd.push_back({0xC628, 5, 3, neutralOff});                          // AsShotNeutral
    ifd.push_back({0xC65A, 3, 1, 21});                                  // CalibrationIlluminant1 = D65

    std::sort(ifd.begin(), ifd.end(), [](const TiffEntry& a, const TiffEntry& b) {
        return a.tag < b.tag;
    });

    putU16(file, static_cast<uint16_t>(ifd.size()));
    for (const auto& e : ifd) {
        putU16(file, e.tag);
        putU16(file, e.type);
        putU32(file, e.count);
        putU32(file, e.valueOrOffset);
    }
    putU32(file, 0); // Next IFD = none
    file.insert(file.end(), extra.begin(), extra.end());
    file.insert(file.end(), imagePayload.begin(), imagePayload.end());

    std::ofstream ofs(outPath, std::ios::binary | std::ios::trunc);
    if (!ofs) return false;
    ofs.write(reinterpret_cast<const char*>(file.data()), static_cast<std::streamsize>(file.size()));
    return ofs.good();
}

} // namespace rawstack
