package com.example.camera

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build

data class InspectedKeyInfo(
    val name: String,
    val scope: String, // "CaptureRequest" or "Characteristics"
    val isVendor: Boolean,
    val valuePreview: String,
)

data class DeviceRawCapabilities(
    val cameraId: String,
    val lensFacingLabel: String,
    val supportsRawCapability: Boolean,
    val supportsRawSensor: Boolean,
    val supportsRaw12: Boolean,
    val rawWidth: Int,
    val rawHeight: Int,
    val reportedWhiteLevel: Int?,
    val reportedBlackLevel: IntArray?,
    val cfaPatternLabel: String,
    val hardwareLevelLabel: String,
    val keys: List<InspectedKeyInfo>,
)

object VendorTagInspector {

    fun inspectDefaultCamera(context: Context): DeviceRawCapabilities? {
        return runCatching {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return null
            val ids = runCatching { cm.cameraIdList }.getOrNull() ?: return null
            if (ids.isEmpty()) return null

            val targetId = ids.firstOrNull { id ->
                runCatching {
                    cm.getCameraCharacteristics(id)
                        .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
                }.getOrDefault(false)
            } ?: ids.first()

            inspectCamera(cm, targetId)
        }.getOrNull()
    }

    fun inspectCamera(cm: CameraManager, cameraId: String): DeviceRawCapabilities {
        val chars = cm.getCameraCharacteristics(cameraId)
        val caps = runCatching { chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) }.getOrNull() ?: IntArray(0)
        val supportsRawCap = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
        val map = runCatching { chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) }.getOrNull()
        val rawSensorSizes = runCatching { map?.getOutputSizes(ImageFormat.RAW_SENSOR) }.getOrNull()
        val raw12Sizes = runCatching { map?.getOutputSizes(ImageFormat.RAW12) }.getOrNull()
        val bestRaw = rawSensorSizes?.maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: raw12Sizes?.maxByOrNull { it.width.toLong() * it.height.toLong() }

        val blPattern = runCatching { chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN) }.getOrNull()
        val blArr = blPattern?.let {
            runCatching {
                val out = IntArray(4)
                it.copyTo(out, 0)
                out
            }.getOrNull()
        }
        val whiteLevel = runCatching { chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) }.getOrNull()
        val cfa = runCatching { chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) }.getOrNull()
        val cfaLabel = when (cfa) {
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB -> "RGGB"
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> "GRBG"
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> "GBRG"
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> "BGGR"
            else -> "Unknown"
        }

        val hwLevel = when (runCatching { chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) }.getOrNull()) {
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
            else -> "UNKNOWN"
        }

        val lensLabel = when (runCatching { chars.get(CameraCharacteristics.LENS_FACING) }.getOrNull()) {
            CameraCharacteristics.LENS_FACING_BACK -> "Rear Main"
            CameraCharacteristics.LENS_FACING_FRONT -> "Front"
            else -> "External"
        }

        val allKeys = ArrayList<InspectedKeyInfo>()
        runCatching {
            chars.keys.forEach { key ->
                val isVendor = !key.name.startsWith("android.")
                val preview = runCatching {
                    val v = chars.get(key)
                    formatValue(v)
                }.getOrDefault("—")
                allKeys += InspectedKeyInfo(
                    name = key.name,
                    scope = "Characteristics",
                    isVendor = isVendor,
                    valuePreview = preview,
                )
            }
        }

        runCatching {
            chars.availableCaptureRequestKeys.forEach { key ->
                val isVendor = !key.name.startsWith("android.")
                allKeys += InspectedKeyInfo(
                    name = key.name,
                    scope = "CaptureRequest",
                    isVendor = isVendor,
                    valuePreview = if (isVendor) "Writable Vendor Tag" else "Standard AOSP Key",
                )
            }
        }

        // Vendor keys first, then alphabetical
        allKeys.sortWith(compareByDescending<InspectedKeyInfo> { it.isVendor }.thenBy { it.name })

        return DeviceRawCapabilities(
            cameraId = cameraId,
            lensFacingLabel = lensLabel,
            supportsRawCapability = supportsRawCap,
            supportsRawSensor = !rawSensorSizes.isNullOrEmpty(),
            supportsRaw12 = !raw12Sizes.isNullOrEmpty(),
            rawWidth = bestRaw?.width ?: 0,
            rawHeight = bestRaw?.height ?: 0,
            reportedWhiteLevel = whiteLevel,
            reportedBlackLevel = blArr,
            cfaPatternLabel = cfaLabel,
            hardwareLevelLabel = hwLevel,
            keys = allKeys,
        )
    }

    private fun formatValue(value: Any?): String {
        if (value == null) return "null"
        return when (value) {
            is IntArray -> value.take(6).joinToString(", ", "[", if (value.size > 6) ", …]" else "]")
            is FloatArray -> value.take(4).joinToString(", ", "[", if (value.size > 4) ", …]" else "]") {
                "%.2f".format(it)
            }
            is ByteArray -> "${value.size} bytes"
            is Array<*> -> value.take(3).joinToString(", ", "[", if (value.size > 3) ", …]" else "]")
            else -> value.toString().take(48)
        }
    }

    val suggestedVendorPresets = listOf(
        "org.codeaurora.qcamera3.sensor_mode.sensor_mode",
        "com.mediatek.configure.setting.raw12",
        "com.xiaomi.camera.supportedfeatures.remosaic",
        "com.samsung.android.control.raw_bpp",
    )

    fun apiNote(): String = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
}
