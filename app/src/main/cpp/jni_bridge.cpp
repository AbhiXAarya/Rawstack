#include <jni.h>
#include <string>
#include <vector>
#include "lj92_codec.h"

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_example_raw_NativeRawEngine_nativeIsAvailable(JNIEnv*, jobject) {
    return JNI_TRUE;
}

JNIEXPORT jbyteArray JNICALL
Java_com_example_raw_NativeRawEngine_nativeEncodeLj92Bayer(
    JNIEnv* env,
    jobject,
    jshortArray bayerPixels,
    jint width,
    jint height,
    jint bitDepth
) {
    if (!bayerPixels || width <= 0 || height <= 0) return nullptr;
    const jsize count = env->GetArrayLength(bayerPixels);
    std::vector<uint16_t> input(static_cast<size_t>(count));
    env->GetShortArrayRegion(bayerPixels, 0, count, reinterpret_cast<jshort*>(input.data()));

    rawstack::Lj92Encoded encoded;
    if (!rawstack::encodeLj92Bayer(input.data(), width, height, bitDepth, encoded)) {
        return nullptr;
    }

    jbyteArray out = env->NewByteArray(static_cast<jsize>(encoded.bytes.size()));
    if (!out) return nullptr;
    env->SetByteArrayRegion(
        out, 0, static_cast<jsize>(encoded.bytes.size()),
        reinterpret_cast<const jbyte*>(encoded.bytes.data())
    );
    return out;
}

} // extern "C"
