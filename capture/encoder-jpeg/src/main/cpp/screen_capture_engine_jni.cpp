#include "native_jpeg_runtime.h"

#include <android/api-level.h>
#include <android/bitmap.h>
#include <jni.h>

#include <cstdint>
#include <limits>

namespace {

    using screenstream::jpeg::CompressorFunction;
    using screenstream::jpeg::CompressionInput;
    using screenstream::jpeg::NativeSegment;
    using screenstream::jpeg::NativeSegmentWriter;
    using screenstream::jpeg::WriterFault;
    using screenstream::jpeg::kInternalFailure;
    using screenstream::jpeg::kResourceExhausted;

    constexpr const char *kReceiverClassName = "io/screenstream/capture/jpeg/internal/encoding/NativeJpegCompressor";
    constexpr const char *kCopySegmentMethodName = "copyNativeSegment";
    constexpr const char *kCopySegmentMethodDescriptor = "(Ljava/nio/ByteBuffer;I)Z";

    CompressorFunction platformCompressor() noexcept {
        if (__builtin_available(android __ANDROID_API_R__, *)) {
            return &AndroidBitmap_compress;
        }
        return nullptr;
    }

    jboolean nativeIsCompressorAvailable(JNIEnv *env, jobject) noexcept {
        if (env == nullptr || env->ExceptionCheck()) return JNI_FALSE;
        return platformCompressor() != nullptr ? JNI_TRUE : JNI_FALSE;
    }

    // Each segment view points into writer-owned memory. Release copied segments as we go to limit peak memory.
    jint drainSegmentsToSink(
            JNIEnv *env,
            jobject sink,
            jmethodID copySegmentMethod,
            NativeSegmentWriter &writer,
            jint producedBytes
    ) {
        jint remainingBytes = producedBytes;
        while (NativeSegment *segment = writer.firstSegment()) {
            const jint segmentByteCount = segment->byteCount;
            if (segmentByteCount <= 0 || segmentByteCount > remainingBytes) return kInternalFailure;
            jobject view = env->NewDirectByteBuffer(segment->payload(), segmentByteCount);
            if (view == nullptr) return kInternalFailure;
            if (env->ExceptionCheck()) {
                env->DeleteLocalRef(view);
                return kInternalFailure;
            }

            const jboolean copied = env->CallBooleanMethod(sink, copySegmentMethod, view, segmentByteCount);
            // A throwing callback leaves no valid return value. Keep the exception pending for Kotlin.
            const bool exceptionPending = env->ExceptionCheck();
            env->DeleteLocalRef(view);
            if (exceptionPending) return kInternalFailure;
            if (copied == JNI_FALSE) return kResourceExhausted;
            if (copied != JNI_TRUE || !writer.freeFirstSegment(segment)) return kInternalFailure;
            remainingBytes -= segmentByteCount;
        }
        return remainingBytes == 0 ? producedBytes : kInternalFailure;
    }

    jint compressAndCopyToSink(
            JNIEnv *env,
            jobject sink,
            jmethodID copySegmentMethod,
            const CompressionInput &input,
            CompressorFunction compressor
    ) {
        NativeSegmentWriter writer;
        jint nativeResult = screenstream::jpeg::compressFrame(input, compressor, writer);
        // ANDROID_BITMAP_RESULT_JNI_EXCEPTION can permit a retry. A pending Java exception always rules it out.
        if (env->ExceptionCheck()) {
            nativeResult = kInternalFailure;
        } else if (nativeResult > 0) {
            nativeResult = drainSegmentsToSink(env, sink, copySegmentMethod, writer, nativeResult);
        }

        // Close frees any remaining segments. A cleanup failure overrides the result even if the writer
        // retained an earlier resource fault.
        if (!writer.close() || !writer.isClosed()) return kInternalFailure;
        const auto writerFault = writer.fault();
        if (writerFault == WriterFault::InternalFailure || (writerFault == WriterFault::ResourceExhausted && nativeResult != kResourceExhausted)) {
            return kInternalFailure;
        }
        return nativeResult;
    }

    jint nativeCompress(
            JNIEnv *env,
            jobject,
            jobject rgbaBuffer,
            jint widthPx,
            jint heightPx,
            jint quality,
            jobject sink
    ) noexcept {
        try {
            if (env == nullptr || env->ExceptionCheck() || rgbaBuffer == nullptr || sink == nullptr ||
                widthPx <= 0 || heightPx <= 0 || quality < 0 || quality > 100) {
                return kInternalFailure;
            }
            constexpr jint kMaxByteCount = std::numeric_limits<jint>::max();
            if (widthPx > kMaxByteCount / 4) return kInternalFailure;
            const jint rowByteCount = widthPx * 4;
            if (heightPx > kMaxByteCount / rowByteCount) return kInternalFailure;
            const jlong capacityBytes = env->GetDirectBufferCapacity(rgbaBuffer);
            if (env->ExceptionCheck() || capacityBytes != rowByteCount * heightPx) return kInternalFailure;
            const void *pixels = env->GetDirectBufferAddress(rgbaBuffer);
            if (env->ExceptionCheck() || pixels == nullptr) return kInternalFailure;

            const auto compressor = platformCompressor();
            if (compressor == nullptr) return kInternalFailure;
            jclass sinkClass = env->GetObjectClass(sink);
            if (sinkClass == nullptr) return kInternalFailure;
            if (env->ExceptionCheck()) {
                env->DeleteLocalRef(sinkClass);
                return kInternalFailure;
            }
            jmethodID copySegmentMethod = env->GetMethodID(sinkClass, kCopySegmentMethodName, kCopySegmentMethodDescriptor);
            env->DeleteLocalRef(sinkClass);
            if (env->ExceptionCheck() || copySegmentMethod == nullptr) return kInternalFailure;

            CompressionInput input{};
            input.bitmapInfo.width = static_cast<std::uint32_t>(widthPx);
            input.bitmapInfo.height = static_cast<std::uint32_t>(heightPx);
            input.bitmapInfo.stride = static_cast<std::uint32_t>(rowByteCount);
            input.bitmapInfo.format = ANDROID_BITMAP_FORMAT_RGBA_8888;
            input.bitmapInfo.flags = ANDROID_BITMAP_FLAGS_ALPHA_OPAQUE;
            input.quality = quality;
            input.pixels = pixels;
            return compressAndCopyToSink(env, sink, copySegmentMethod, input, compressor);
        } catch (...) {
            return kInternalFailure;
        }
    }

    const JNINativeMethod kNativeMethods[] = {
            {
                    "nativeIsCompressorAvailable",
                    "()Z",
                    reinterpret_cast<void *>(nativeIsCompressorAvailable),
            },
            {
                    "nativeCompress",
                    "(Ljava/nio/ByteBuffer;IIILio/screenstream/capture/jpeg/internal/encoding/NativeSegmentSink;)I",
                    reinterpret_cast<void *>(nativeCompress),
            },
    };
    constexpr std::size_t kNativeMethodArraySize = sizeof(kNativeMethods) / sizeof(kNativeMethods[0]);
    static_assert(kNativeMethodArraySize == 2);
    constexpr jint kNativeMethodCount = static_cast<jint>(kNativeMethodArraySize);

}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
    try {
        JNIEnv *env = nullptr;
        if (vm == nullptr ||
            vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK ||
            env == nullptr) {
            return JNI_ERR;
        }

        jclass receiverClass = env->FindClass(kReceiverClassName);
        if (receiverClass == nullptr) return JNI_ERR;
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(receiverClass);
            return JNI_ERR;
        }

        const jint registrationResult = env->RegisterNatives(receiverClass, kNativeMethods, kNativeMethodCount);
        env->DeleteLocalRef(receiverClass);
        if (registrationResult != JNI_OK || env->ExceptionCheck()) return JNI_ERR;
        return JNI_VERSION_1_6;
    } catch (...) {
        return JNI_ERR;
    }
}
