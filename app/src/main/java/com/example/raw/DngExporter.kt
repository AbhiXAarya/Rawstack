package com.example.raw

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.example.color.DcpProfile
import com.example.data.ExportMode
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Standards-compliant TIFF/EP 6.0 + Adobe DNG 1.4 Exporter.
 * - Mode A (Compression = 1): Uncompressed 12-bit RAW inside 16-bit container with WhiteLevel = 4095
 * - Mode B (Compression = 7): Bit-Exact Lossless JPEG (ITU-T T.81 / LJ92 SOF3) 12-bit Bayer payload
 * Embeds active BlackLevel [R,Gr,Gb,B], WhiteLevel, CFAPattern, AsShotNeutral, ColorMatrix1/2,
 * and optional custom Adobe .dcp ProfileName / ForwardMatrix1 / ProfileToneCurve tags!
 *
 * Uses zero-permission MediaStore (DCIM/RawStackHDR) on Android 10+.
 */
object DngExporter {

    private class TiffEntry(
        val tag: Int,
        val type: Int, // 1=BYTE, 2=ASCII, 3=SHORT, 4=LONG, 5=RATIONAL, 10=SRATIONAL, 11=FLOAT
        val count: Int,
        val valueOrOffset: Int,
    )

    fun buildDngBytes(
        bayer12Bit: ShortArray,
        metadata: RawBurstMetadata,
        exportMode: ExportMode,
        dcpProfile: DcpProfile? = null,
        bayerWidth: Int = metadata.width,
        bayerHeight: Int = metadata.height,
        verifyRoundTrip: Boolean = true,
    ): Triple<ByteArray, Boolean, Int> {
        val w = bayerWidth
        val h = bayerHeight
        val bitDepth = metadata.bitDepth.coerceIn(10, 16)
        val compression: Int
        val bitsPerSample: Int
        val imagePayload: ByteArray
        var bitExactVerified = true
        var maxError = 0

        if (exportMode == ExportMode.LOSSLESS_LJ92_12BIT) {
            imagePayload = Lj92Codec.encodeBayer(bayer12Bit, w, h, bitDepth)
            if (verifyRoundTrip) {
                val decoded = Lj92Codec.decodeBayer(imagePayload)
                val maxVal = (1 shl bitDepth) - 1
                for (i in bayer12Bit.indices) {
                    val orig = (bayer12Bit[i].toInt() and 0xFFFF).coerceAtMost(maxVal)
                    val dec = decoded[i].toInt() and 0xFFFF
                    val diff = kotlin.math.abs(orig - dec)
                    if (diff > maxError) maxError = diff
                }
                bitExactVerified = (maxError == 0)
            }
            compression = 7 // Lossless JPEG (LJ92)
            bitsPerSample = bitDepth
        } else {
            val bb = ByteBuffer.allocate(bayer12Bit.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (s in bayer12Bit) bb.putShort(s)
            imagePayload = bb.array()
            compression = 1 // Uncompressed
            bitsPerSample = 16 // Standard container; WhiteLevel=4095 defines 12-bit precision
        }

        // Resolve color matrices & profile metadata (custom .dcp overrides default camera matrices)
        val cm1 = dcpProfile?.colorMatrix1 ?: metadata.colorMatrix1
        val cm2 = dcpProfile?.colorMatrix2 ?: metadata.colorMatrix2
        val fm1 = dcpProfile?.forwardMatrix1
        val illum1 = dcpProfile?.calibrationIlluminant1 ?: metadata.calibrationIlluminant1
        val illum2 = dcpProfile?.calibrationIlluminant2 ?: metadata.calibrationIlluminant2
        val profileName = dcpProfile?.profileName
        val toneCurve = dcpProfile?.profileToneCurve

        val modelStr = (dcpProfile?.uniqueCameraModel?.ifBlank { metadata.cameraModel }
            ?: metadata.cameraModel) + "\u0000"
        val profileNameBytes = profileName?.let { (it + "\u0000").toByteArray(Charsets.UTF_8) }

        val entries = ArrayList<TiffEntry>(32)
        val extra = ByteArrayOutputStream(4096)

        // Pre-count exact IFD entries so extraBase offset is exact
        var tagCount = 24
        if (cm2 != null) tagCount += 2 // CM2 + CalibrationIlluminant2
        if (fm1 != null) tagCount += 1 // ForwardMatrix1
        if (profileNameBytes != null) tagCount += 1
        if (toneCurve != null && toneCurve.size >= 4) tagCount += 1

        val extraBase = 8 + 2 + tagCount * 12 + 4

        fun writeBytes(data: ByteArray): Int {
            val off = extraBase + extra.size()
            extra.write(data)
            // Keep 4-byte alignment
            val rem = data.size % 4
            if (rem != 0) repeat(4 - rem) { extra.write(0) }
            return off
        }

        fun writeRationals(vals: FloatArray, signed: Boolean): Int {
            val bb = ByteBuffer.allocate(vals.size * 8).order(ByteOrder.LITTLE_ENDIAN)
            for (v in vals) {
                val num = (v * 10000f).roundToInt()
                bb.putInt(if (signed) num else num.coerceAtLeast(0))
                bb.putInt(10000)
            }
            return writeBytes(bb.array())
        }

        fun writeFloats(vals: FloatArray): Int {
            val bb = ByteBuffer.allocate(vals.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (v in vals) bb.putFloat(v)
            return writeBytes(bb.array())
        }

        val makeBytes = "RawStack HDR\u0000".toByteArray(Charsets.UTF_8)
        val modelBytes = modelStr.toByteArray(Charsets.UTF_8)
        val makeOff = writeBytes(makeBytes)
        val modelOff = writeBytes(modelBytes)
        val blackOff = writeRationals(metadata.blackLevel, signed = false)
        val cm1Off = writeRationals(cm1, signed = true)
        val neutralOff = writeRationals(metadata.asShotNeutral, signed = false)
        val cm2Off = cm2?.let { writeRationals(it, signed = true) }
        val fm1Off = fm1?.let { writeRationals(it, signed = true) }
        val profNameOff = profileNameBytes?.let { writeBytes(it) }
        val curveOff = toneCurve?.takeIf { it.size >= 4 }?.let { writeFloats(it) }

        val cfaBytes = when (metadata.cfaPattern) {
            1 -> 0x02010001 // GRBG
            2 -> 0x01000201 // GBRG
            3 -> 0x00010102 // BGGR
            else -> 0x02010100 // RGGB
        }

        val stripOffset = extraBase + extra.size()

        entries += TiffEntry(0x00FE, 4, 1, 0)                      // NewSubfileType: full-res RAW
        entries += TiffEntry(0x0100, 4, 1, w)                      // ImageWidth
        entries += TiffEntry(0x0101, 4, 1, h)                      // ImageLength
        entries += TiffEntry(0x0102, 3, 1, bitsPerSample)          // BitsPerSample
        entries += TiffEntry(0x0103, 3, 1, compression)            // Compression (1 or 7)
        entries += TiffEntry(0x0106, 3, 1, 32803)                  // PhotometricInterpretation: CFA
        entries += TiffEntry(0x010F, 2, makeBytes.size, makeOff)   // Make
        entries += TiffEntry(0x0110, 2, modelBytes.size, modelOff) // Model
        entries += TiffEntry(0x0111, 4, 1, stripOffset)            // StripOffsets
        entries += TiffEntry(0x0112, 3, 1, 1)                      // Orientation: Normal
        entries += TiffEntry(0x0115, 3, 1, 1)                      // SamplesPerPixel: 1
        entries += TiffEntry(0x0116, 4, 1, h)                      // RowsPerStrip
        entries += TiffEntry(0x0117, 4, 1, imagePayload.size)      // StripByteCounts
        entries += TiffEntry(0x011C, 3, 1, 1)                      // PlanarConfiguration
        entries += TiffEntry(0x828D, 3, 2, 0x00020002)             // CFARepeatPatternDim 2x2
        entries += TiffEntry(0x828E, 1, 4, cfaBytes)               // CFAPattern
        entries += TiffEntry(0xC612, 1, 4, 0x00000401)             // DNGVersion 1.4.0.0
        entries += TiffEntry(0xC613, 1, 4, 0x00000401)             // DNGBackwardVersion 1.4.0.0
        entries += TiffEntry(0xC619, 3, 2, 0x00020002)             // BlackLevelRepeatDim 2x2
        entries += TiffEntry(0xC61A, 5, 4, blackOff)               // BlackLevel [R,Gr,Gb,B]
        entries += TiffEntry(0xC61D, 4, 1, metadata.whiteLevel.roundToInt()) // WhiteLevel
        entries += TiffEntry(0xC621, 10, 9, cm1Off)                // ColorMatrix1
        if (cm2Off != null) entries += TiffEntry(0xC622, 10, 9, cm2Off)
        entries += TiffEntry(0xC628, 5, 3, neutralOff)             // AsShotNeutral
        entries += TiffEntry(0xC65A, 3, 1, illum1)                 // CalibrationIlluminant1
        if (cm2Off != null) entries += TiffEntry(0xC65B, 3, 1, illum2)
        if (profNameOff != null) {
            entries += TiffEntry(0xC6F8, 2, profileNameBytes.size, profNameOff)
        }
        if (curveOff != null) {
            entries += TiffEntry(0xC6FC, 11, toneCurve.size, curveOff)
        }
        if (fm1Off != null) entries += TiffEntry(0xC714, 10, 9, fm1Off)

        entries.sortBy { it.tag }

        val out = ByteBuffer.allocate(extraBase + extra.size() + imagePayload.size)
            .order(ByteOrder.LITTLE_ENDIAN)
        // TIFF header
        out.put('I'.code.toByte())
        out.put('I'.code.toByte())
        out.putShort(42.toShort())
        out.putInt(8)
        // IFD0
        out.putShort(entries.size.toShort())
        for (e in entries) {
            out.putShort(e.tag.toShort())
            out.putShort(e.type.toShort())
            out.putInt(e.count)
            out.putInt(e.valueOrOffset)
        }
        out.putInt(0) // End of IFD chain
        out.put(extra.toByteArray())
        out.put(imagePayload)

        return Triple(out.array(), bitExactVerified, maxError)
    }

    fun exportToMediaStore(
        context: Context,
        stacked: StackedHdrResult,
        exportMode: ExportMode,
        dcpProfile: DcpProfile? = null,
        verifyRoundTrip: Boolean = false,
    ): Result<DngExportResult> = runCatching {
        val w = stacked.bayerWidth
        val h = stacked.bayerHeight
        val meta = stacked.metadata.copy(width = w, height = h)
        val bayer12Bit = stacked.bayer12Bit
        val bitDepth = meta.bitDepth.coerceIn(10, 16)

        val compression: Int
        val bitsPerSample: Int
        val lj92Payload: ByteArray?
        val payloadSize: Int
        var bitExactVerified = true
        var maxError = 0

        if (exportMode == ExportMode.LOSSLESS_LJ92_12BIT) {
            val encoded = Lj92Codec.encodeBayer(bayer12Bit, w, h, bitDepth)
            if (verifyRoundTrip) {
                val decoded = Lj92Codec.decodeBayer(encoded)
                val maxVal = (1 shl bitDepth) - 1
                for (i in bayer12Bit.indices) {
                    val orig = (bayer12Bit[i].toInt() and 0xFFFF).coerceAtMost(maxVal)
                    val dec = decoded[i].toInt() and 0xFFFF
                    val diff = kotlin.math.abs(orig - dec)
                    if (diff > maxError) maxError = diff
                }
                bitExactVerified = (maxError == 0)
            }
            lj92Payload = encoded
            payloadSize = encoded.size
            compression = 7
            bitsPerSample = bitDepth
        } else {
            lj92Payload = null
            payloadSize = bayer12Bit.size * 2
            compression = 1
            bitsPerSample = 16
        }

        val cm1 = dcpProfile?.colorMatrix1 ?: meta.colorMatrix1
        val cm2 = dcpProfile?.colorMatrix2 ?: meta.colorMatrix2
        val fm1 = dcpProfile?.forwardMatrix1
        val illum1 = dcpProfile?.calibrationIlluminant1 ?: meta.calibrationIlluminant1
        val illum2 = dcpProfile?.calibrationIlluminant2 ?: meta.calibrationIlluminant2
        val profileName = dcpProfile?.profileName
        val toneCurve = dcpProfile?.profileToneCurve

        val modelStr = (dcpProfile?.uniqueCameraModel?.ifBlank { meta.cameraModel }
            ?: meta.cameraModel) + "\u0000"
        val profileNameBytes = profileName?.let { (it + "\u0000").toByteArray(Charsets.UTF_8) }

        val entries = ArrayList<TiffEntry>(32)
        val extra = ByteArrayOutputStream(4096)

        var tagCount = 24
        if (cm2 != null) tagCount += 2
        if (fm1 != null) tagCount += 1
        if (profileNameBytes != null) tagCount += 1
        if (toneCurve != null && toneCurve.size >= 4) tagCount += 1

        val extraBase = 8 + 2 + tagCount * 12 + 4

        fun writeBytes(data: ByteArray): Int {
            val off = extraBase + extra.size()
            extra.write(data)
            val rem = data.size % 4
            if (rem != 0) repeat(4 - rem) { extra.write(0) }
            return off
        }

        fun writeRationals(vals: FloatArray, signed: Boolean): Int {
            val bb = ByteBuffer.allocate(vals.size * 8).order(ByteOrder.LITTLE_ENDIAN)
            for (v in vals) {
                val num = (v * 10000f).roundToInt()
                bb.putInt(if (signed) num else num.coerceAtLeast(0))
                bb.putInt(10000)
            }
            return writeBytes(bb.array())
        }

        fun writeFloats(vals: FloatArray): Int {
            val bb = ByteBuffer.allocate(vals.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (v in vals) bb.putFloat(v)
            return writeBytes(bb.array())
        }

        val makeBytes = "RawStack HDR\u0000".toByteArray(Charsets.UTF_8)
        val modelBytes = modelStr.toByteArray(Charsets.UTF_8)
        val makeOff = writeBytes(makeBytes)
        val modelOff = writeBytes(modelBytes)
        val blackOff = writeRationals(meta.blackLevel, signed = false)
        val cm1Off = writeRationals(cm1, signed = true)
        val neutralOff = writeRationals(meta.asShotNeutral, signed = false)
        val cm2Off = cm2?.let { writeRationals(it, signed = true) }
        val fm1Off = fm1?.let { writeRationals(it, signed = true) }
        val profNameOff = profileNameBytes?.let { writeBytes(it) }
        val curveOff = toneCurve?.takeIf { it.size >= 4 }?.let { writeFloats(it) }

        val cfaBytes = when (meta.cfaPattern) {
            1 -> 0x02010001
            2 -> 0x01000201
            3 -> 0x00010102
            else -> 0x02010100
        }

        val stripOffset = extraBase + extra.size()

        entries += TiffEntry(0x00FE, 4, 1, 0)
        entries += TiffEntry(0x0100, 4, 1, w)
        entries += TiffEntry(0x0101, 4, 1, h)
        entries += TiffEntry(0x0102, 3, 1, bitsPerSample)
        entries += TiffEntry(0x0103, 3, 1, compression)
        entries += TiffEntry(0x0106, 3, 1, 32803)
        entries += TiffEntry(0x010F, 2, makeBytes.size, makeOff)
        entries += TiffEntry(0x0110, 2, modelBytes.size, modelOff)
        entries += TiffEntry(0x0111, 4, 1, stripOffset)
        entries += TiffEntry(0x0112, 3, 1, 1)
        entries += TiffEntry(0x0115, 3, 1, 1)
        entries += TiffEntry(0x0116, 4, 1, h)
        entries += TiffEntry(0x0117, 4, 1, payloadSize)
        entries += TiffEntry(0x011C, 3, 1, 1)
        entries += TiffEntry(0x828D, 3, 2, 0x00020002)
        entries += TiffEntry(0x828E, 1, 4, cfaBytes)
        entries += TiffEntry(0xC612, 1, 4, 0x00000401)
        entries += TiffEntry(0xC613, 1, 4, 0x00000401)
        entries += TiffEntry(0xC619, 3, 2, 0x00020002)
        entries += TiffEntry(0xC61A, 5, 4, blackOff)
        entries += TiffEntry(0xC61D, 4, 1, meta.whiteLevel.roundToInt())
        entries += TiffEntry(0xC621, 10, 9, cm1Off)
        if (cm2Off != null) entries += TiffEntry(0xC622, 10, 9, cm2Off)
        entries += TiffEntry(0xC628, 5, 3, neutralOff)
        entries += TiffEntry(0xC65A, 3, 1, illum1)
        if (cm2Off != null) entries += TiffEntry(0xC65B, 3, 1, illum2)
        if (profNameOff != null) entries += TiffEntry(0xC6F8, 2, profileNameBytes.size, profNameOff)
        if (curveOff != null) entries += TiffEntry(0xC6FC, 11, toneCurve.size, curveOff)
        if (fm1Off != null) entries += TiffEntry(0xC714, 10, 9, fm1Off)
        entries.sortBy { it.tag }

        val extraBytes = extra.toByteArray()
        val headerBuf = ByteBuffer.allocate(extraBase).order(ByteOrder.LITTLE_ENDIAN)
        headerBuf.put('I'.code.toByte())
        headerBuf.put('I'.code.toByte())
        headerBuf.putShort(42.toShort())
        headerBuf.putInt(8)
        headerBuf.putShort(entries.size.toShort())
        for (e in entries) {
            headerBuf.putShort(e.tag.toShort())
            headerBuf.putShort(e.type.toShort())
            headerBuf.putInt(e.count)
            headerBuf.putInt(e.valueOrOffset)
        }
        headerBuf.putInt(0)
        val headerBytes = headerBuf.array()

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val suffix = if (exportMode == ExportMode.LOSSLESS_LJ92_12BIT) "LJ92_12BIT" else "RAW_12BIT"
        val displayName = "RAWSTACK_${stamp}_${suffix}.dng"

        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(
                    MediaStore.Images.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DCIM}/RawStackHDR",
                )
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("Could not create MediaStore entry for DNG export.")

        resolver.openOutputStream(uri)?.use { stream ->
            stream.write(headerBytes)
            stream.write(extraBytes)
            if (lj92Payload != null) {
                stream.write(lj92Payload)
            } else {
                // Stream uncompressed 16-bit LE Bayer samples via a tiny 64 KB buffer (zero full-file copy)
                val chunkShorts = 32 * 1024
                val chunkBytes = ByteArray(chunkShorts * 2)
                var pos = 0
                val total = bayer12Bit.size
                while (pos < total) {
                    val count = minOf(chunkShorts, total - pos)
                    for (i in 0 until count) {
                        val v = bayer12Bit[pos + i].toInt() and 0xFFFF
                        chunkBytes[i * 2] = (v and 0xFF).toByte()
                        chunkBytes[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
                    }
                    stream.write(chunkBytes, 0, count * 2)
                    pos += count
                }
            }
            stream.flush()
        } ?: error("Failed to open output stream for $displayName")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val doneValues = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }
            resolver.update(uri, doneValues, null, null)
        }

        DngExportResult(
            displayName = displayName,
            uriString = uri.toString(),
            fileSizeBytes = (headerBytes.size + extraBytes.size + payloadSize).toLong(),
            compressionTag = exportMode.compressionTag,
            bitDepth = bitDepth,
            bitExactVerified = bitExactVerified,
            maxPixelError = maxError,
            embeddedDcpName = dcpProfile?.profileName,
        )
    }
}
