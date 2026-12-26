package com.example.raw

/**
 * Optional JNI bridge to `app/src/main/cpp` (OpenCV + C++ LJ92 + DNG exporter).
 * Automatically used when compiled with `-PenableNativeNdk=true` and an OpenCV Android SDK.
 * When the native shared library is absent, RawStack HDR runs its bit-exact Kotlin engine.
 */
object NativeRawEngine {

    val isLoaded: Boolean = runCatching {
        System.loadLibrary("rawstack_hdr_native")
        nativeIsAvailable()
    }.getOrDefault(false)

    private external fun nativeIsAvailable(): Boolean

    external fun nativeEncodeLj92Bayer(
        bayerPixels: ShortArray,
        width: Int,
        height: Int,
        bitDepth: Int,
    ): ByteArray?
}
