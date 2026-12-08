#include "native_jpeg_runtime.h"

#include <android/api-level.h>
#include <android/bitmap.h>
#include <android/data_space.h>
#include <jni.h>

#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <map>
#include <memory>
#include <mutex>
#include <new>

namespace {

    using screenstream::jpeg::CompressionResult;
    using screenstream::jpeg::CompressorFunction;
    using screenstream::jpeg::NativeFrameDescriptor;
    using screenstream::jpeg::NativeSegment;
    using screenstream::jpeg::NativeSegmentWriter;
    using screenstream::jpeg::NativeWireStatus;
    using screenstream::jpeg::WriterFault;

    constexpr jlong kResultBlockByteCount = 16;
    constexpr std::size_t kProducedByteCountOffset = 0;
    constexpr std::size_t kWireStatusOffset = 8;
    constexpr const char *kReceiverClassName = "io/screenstream/capture/jpeg/internal/encoding/NativeJpegProcess";
    constexpr const char *kSinkMethodName = "copyNativeSegment";
    constexpr const char *kSinkMethodDescriptor = "(Ljava/nio/ByteBuffer;I)V";

    std::mutex carrierOwnersMutex;
    std::map<void *, jweak> carrierOwnerRefsByAddress;

    class ResultBlockWriter final {
    public:
        ResultBlockWriter(JNIEnv *env, jobject resultBlock) noexcept {
            if (env == nullptr || env->ExceptionCheck() || resultBlock == nullptr) return;
            void *address = env->GetDirectBufferAddress(resultBlock);
            if (env->ExceptionCheck() || address == nullptr) return;
            const jlong capacity = env->GetDirectBufferCapacity(resultBlock);
            if (env->ExceptionCheck() || capacity != kResultBlockByteCount) return;
            address_ = static_cast<std::uint8_t *>(address);
        }

        [[nodiscard]] bool armed() const noexcept { return address_ != nullptr; }

        void writeResult(NativeWireStatus wireStatus, std::int64_t producedByteCount) noexcept {
            if (address_ == nullptr) return;
            // The saved address allows writes while leaving a pending Java throwable intact. Write status last
            // as the result block's completion marker.
            const auto wireStatusValue = static_cast<std::int64_t>(wireStatus);
            std::memcpy(address_ + kProducedByteCountOffset, &producedByteCount, sizeof(producedByteCount));
            std::memcpy(address_ + kWireStatusOffset, &wireStatusValue, sizeof(wireStatusValue));
        }

    private:
        std::uint8_t *address_ = nullptr;
    };

    void throwNew(JNIEnv *env, const char *className, const char *message) noexcept {
        if (env == nullptr || env->ExceptionCheck()) return;
        jclass exceptionClass = env->FindClass(className);
        if (exceptionClass == nullptr) return;
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(exceptionClass);
            return;
        }
        env->ThrowNew(exceptionClass, message);
        env->DeleteLocalRef(exceptionClass);
    }

    jobject nativeAllocateCarrier(JNIEnv *env, jobject, jlong carrierByteCount) noexcept {
        if (env == nullptr || env->ExceptionCheck()) return nullptr;
        if (carrierByteCount <= 0 || carrierByteCount > std::numeric_limits<jint>::max()) {
            throwNew(env, "java/lang/IllegalArgumentException", "native carrier byte count is invalid");
            return nullptr;
        }

        jobject carrierBuffer = nullptr;
        jweak ownerRef = nullptr;
        try {
            std::unique_ptr<void, decltype(&std::free)> allocation(
                    std::malloc(static_cast<std::size_t>(carrierByteCount)), &std::free);
            if (allocation == nullptr) {
                throwNew(env, "java/lang/OutOfMemoryError", "native carrier allocation failed");
                return nullptr;
            }
            carrierBuffer = env->NewDirectByteBuffer(allocation.get(), carrierByteCount);
            if (carrierBuffer == nullptr || env->ExceptionCheck()) {
                if (carrierBuffer != nullptr) env->DeleteLocalRef(carrierBuffer);
                throwNew(env, "java/lang/IllegalStateException", "native carrier direct view creation failed");
                return nullptr;
            }
            ownerRef = env->NewWeakGlobalRef(carrierBuffer);
            if (ownerRef != nullptr && !env->ExceptionCheck()) {
                std::lock_guard<std::mutex> lock(carrierOwnersMutex);
                if (carrierOwnerRefsByAddress.emplace(allocation.get(), ownerRef).second) {
                    allocation.release();
                    return carrierBuffer;
                }
            }
            throwNew(env, "java/lang/IllegalStateException", "native carrier owner registration failed");
        } catch (const std::bad_alloc &) {
            throwNew(env, "java/lang/OutOfMemoryError", "native carrier allocation failed");
        } catch (...) {
            throwNew(env, "java/lang/IllegalStateException", "native carrier allocation failed internally");
        }
        if (ownerRef != nullptr) env->DeleteWeakGlobalRef(ownerRef);
        if (carrierBuffer != nullptr) env->DeleteLocalRef(carrierBuffer);
        return nullptr;
    }

    void nativeFreeCarrier(JNIEnv *env, jobject, jobject carrierBuffer) noexcept {
        try {
            if (env == nullptr || env->ExceptionCheck()) return;
            if (carrierBuffer == nullptr) {
                throwNew(env, "java/lang/IllegalArgumentException", "native carrier is missing");
                return;
            }
            void *address = env->GetDirectBufferAddress(carrierBuffer);
            if (env->ExceptionCheck()) return;
            if (address == nullptr) {
                throwNew(env, "java/lang/IllegalArgumentException", "native carrier is not a positive direct range");
                return;
            }
            const jlong capacity = env->GetDirectBufferCapacity(carrierBuffer);
            if (env->ExceptionCheck() || capacity <= 0 || capacity > std::numeric_limits<jint>::max()) {
                if (!env->ExceptionCheck()) {
                    throwNew(env, "java/lang/IllegalArgumentException", "native carrier is not a positive direct range");
                }
                return;
            }
            {
                std::lock_guard<std::mutex> lock(carrierOwnersMutex);
                const auto ownerEntry = carrierOwnerRefsByAddress.find(address);
                if (ownerEntry != carrierOwnerRefsByAddress.end() && env->IsSameObject(carrierBuffer, ownerEntry->second) == JNI_TRUE) {
                    env->DeleteWeakGlobalRef(ownerEntry->second);
                    carrierOwnerRefsByAddress.erase(ownerEntry);
                    std::free(address);
                    return;
                }
            }
            throwNew(env, "java/lang/IllegalArgumentException", "native carrier is not a live allocation owner");
        } catch (...) {
            throwNew(env, "java/lang/IllegalStateException", "native carrier free failed internally");
        }
    }

    jboolean nativeHasWeakCompressor(JNIEnv *env, jobject) noexcept {
        try {
            if (env == nullptr || env->ExceptionCheck()) return JNI_FALSE;
            if (__builtin_available(android __ANDROID_API_R__, *)) {
                auto compressor = &AndroidBitmap_compress;
                if (compressor != nullptr) return JNI_TRUE;
            }
            return JNI_FALSE;
        } catch (...) {
            throwNew(env, "java/lang/IllegalStateException", "native compressor capability failed internally");
            return JNI_FALSE;
        }
    }

    bool validateDescriptor(
            jobject carrierBuffer,
            jlong rgbaByteCount,
            jint widthPx,
            jint heightPx,
            jint rowByteCount,
            jint format,
            jlong flags,
            jint dataspace,
            jint compressFormat,
            jint quality,
            jobject sink
    ) noexcept {
        if (carrierBuffer == nullptr || sink == nullptr || rgbaByteCount <= 0 || widthPx <= 0 || heightPx <= 0 ||
            rowByteCount <= 0) {
            return false;
        }
        const std::int64_t expectedRowByteCount = static_cast<std::int64_t>(widthPx) * 4;
        if (expectedRowByteCount != rowByteCount || expectedRowByteCount > std::numeric_limits<std::int64_t>::max() / heightPx ||
            expectedRowByteCount * heightPx != rgbaByteCount) {
            return false;
        }
        return format == ANDROID_BITMAP_FORMAT_RGBA_8888 &&
               flags == ANDROID_BITMAP_FLAGS_ALPHA_OPAQUE &&
               dataspace == ADATASPACE_SRGB &&
               compressFormat == ANDROID_BITMAP_COMPRESS_FORMAT_JPEG &&
               quality >= 0 && quality <= 100 &&
               rgbaByteCount <= std::numeric_limits<std::int32_t>::max();
    }

    void compressAndTransferSegments(
            JNIEnv *env,
            jobject sink,
            jmethodID copyMethod,
            NativeFrameDescriptor descriptor,
            CompressorFunction compressor,
            ResultBlockWriter &result
    ) noexcept {
        std::int64_t producedByteCount = 0;
        try {
            NativeSegmentWriter writer;

            NativeWireStatus wireStatus = NativeWireStatus::InternalFailure;
            try {
                const CompressionResult compressionResult = screenstream::jpeg::compressFrame(descriptor, compressor, writer);
                producedByteCount = compressionResult.producedByteCount;

                const bool compressionLeftPendingJavaThrowable = env->ExceptionCheck();
                wireStatus = screenstream::jpeg::classifyPreTransferWireStatus(
                        compressionResult,
                        compressionLeftPendingJavaThrowable
                );
                if (wireStatus == NativeWireStatus::NativeTransferComplete) {
                    while (NativeSegment *nativeSegment = writer.firstSegment()) {
                        const auto segmentByteCount = static_cast<jint>(nativeSegment->segmentByteCount);
                        jobject nativeSegmentView = env->NewDirectByteBuffer(nativeSegment->payload(), segmentByteCount);
                        if (nativeSegmentView == nullptr || env->ExceptionCheck()) {
                            const bool directViewLeftPendingJavaThrowable = env->ExceptionCheck();
                            if (nativeSegmentView != nullptr) env->DeleteLocalRef(nativeSegmentView);
                            if (!writer.freeFrontSegment(nativeSegment)) {
                                wireStatus = NativeWireStatus::InternalFailure;
                            } else {
                                wireStatus = directViewLeftPendingJavaThrowable ? NativeWireStatus::JavaThrowable : NativeWireStatus::InternalFailure;
                            }
                            break;
                        }

                        // Java copies this borrowed native view synchronously before the callback returns.
                        env->CallVoidMethod(sink, copyMethod, nativeSegmentView, segmentByteCount);
                        const bool copyLeftPendingJavaThrowable = env->ExceptionCheck();
                        env->DeleteLocalRef(nativeSegmentView);
                        if (!writer.freeFrontSegment(nativeSegment)) {
                            wireStatus = NativeWireStatus::InternalFailure;
                            break;
                        }
                        if (copyLeftPendingJavaThrowable) {
                            wireStatus = NativeWireStatus::JavaThrowable;
                            break;
                        }
                    }
                    if (wireStatus == NativeWireStatus::NativeTransferComplete && writer.firstSegment() != nullptr) {
                        wireStatus = NativeWireStatus::InternalFailure;
                    }
                }

                if (env->ExceptionCheck() && wireStatus != NativeWireStatus::JavaThrowable &&
                    wireStatus != NativeWireStatus::InternalFailure) {
                    wireStatus = NativeWireStatus::JavaThrowable;
                }
            } catch (const std::bad_alloc &) {
                producedByteCount = writer.producedByteCount();
                wireStatus = NativeWireStatus::InternalFailure;
            } catch (...) {
                producedByteCount = writer.producedByteCount();
                wireStatus = NativeWireStatus::InternalFailure;
            }

            // The wire count includes all bytes the writer accepted, even if transfer stopped before copying them.
            const bool closed = writer.close() && writer.closed();
            if (!closed || writer.fault() == WriterFault::InternalFailure ||
                (wireStatus == NativeWireStatus::SafeCompressorRejection &&
                 writer.fault() != WriterFault::None)) {
                wireStatus = NativeWireStatus::InternalFailure;
            }
            result.writeResult(wireStatus, producedByteCount);
        } catch (const std::bad_alloc &) {
            result.writeResult(NativeWireStatus::InternalFailure, producedByteCount);
        } catch (...) {
            result.writeResult(NativeWireStatus::InternalFailure, producedByteCount);
        }
    }

    void nativeCompress(
            JNIEnv *env,
            jobject,
            jobject carrierBuffer,
            jlong rgbaByteCount,
            jint widthPx,
            jint heightPx,
            jint rowByteCount,
            jint format,
            jlong flags,
            jint dataspace,
            jint compressFormat,
            jint quality,
            jobject sink,
            jobject resultBlock
    ) noexcept {
        ResultBlockWriter result(env, resultBlock);
        if (!result.armed()) return;

        try {
            if (!validateDescriptor(carrierBuffer, rgbaByteCount, widthPx, heightPx, rowByteCount, format, flags, dataspace, compressFormat, quality, sink)) {
                result.writeResult(NativeWireStatus::InternalFailure, 0);
                return;
            }

            void *pixelAddress = env->GetDirectBufferAddress(carrierBuffer);
            if (env->ExceptionCheck() || pixelAddress == nullptr) {
                result.writeResult(NativeWireStatus::InternalFailure, 0);
                return;
            }
            const jlong pixelCapacityBytes = env->GetDirectBufferCapacity(carrierBuffer);
            if (env->ExceptionCheck() || pixelCapacityBytes != rgbaByteCount) {
                result.writeResult(NativeWireStatus::InternalFailure, 0);
                return;
            }

            jclass sinkClass = env->GetObjectClass(sink);
            if (sinkClass == nullptr || env->ExceptionCheck()) {
                if (sinkClass != nullptr) env->DeleteLocalRef(sinkClass);
                result.writeResult(NativeWireStatus::InternalFailure, 0);
                return;
            }
            jmethodID copyMethod = env->GetMethodID(sinkClass, kSinkMethodName, kSinkMethodDescriptor);
            env->DeleteLocalRef(sinkClass);
            if (copyMethod == nullptr || env->ExceptionCheck()) {
                result.writeResult(NativeWireStatus::InternalFailure, 0);
                return;
            }

            NativeFrameDescriptor descriptor{};
            descriptor.bitmapInfo.width = static_cast<std::uint32_t>(widthPx);
            descriptor.bitmapInfo.height = static_cast<std::uint32_t>(heightPx);
            descriptor.bitmapInfo.stride = static_cast<std::uint32_t>(rowByteCount);
            descriptor.bitmapInfo.format = static_cast<std::int32_t>(format);
            descriptor.bitmapInfo.flags = static_cast<std::uint32_t>(flags);
            descriptor.dataspace = static_cast<std::int32_t>(dataspace);
            descriptor.compressFormat = static_cast<std::int32_t>(compressFormat);
            descriptor.quality = static_cast<std::int32_t>(quality);
            descriptor.pixels = pixelAddress;

            if (__builtin_available(android __ANDROID_API_R__, *)) {
                auto compressor = &AndroidBitmap_compress;
                if (compressor != nullptr) {
                    compressAndTransferSegments(env, sink, copyMethod, descriptor, compressor, result);
                    return;
                }
            }
            result.writeResult(NativeWireStatus::InternalFailure, 0);
        } catch (const std::bad_alloc &) {
            result.writeResult(NativeWireStatus::InternalFailure, 0);
        } catch (...) {
            result.writeResult(NativeWireStatus::InternalFailure, 0);
        }
    }

    const JNINativeMethod kRuntimeMethods[] = {
            {
                    const_cast<char *>("nativeAllocateCarrier"),
                    const_cast<char *>("(J)Ljava/nio/ByteBuffer;"),
                    reinterpret_cast<void *>(nativeAllocateCarrier),
            },
            {
                    const_cast<char *>("nativeFreeCarrier"),
                    const_cast<char *>("(Ljava/nio/ByteBuffer;)V"),
                    reinterpret_cast<void *>(nativeFreeCarrier),
            },
            {
                    const_cast<char *>("nativeHasWeakCompressor"),
                    const_cast<char *>("()Z"),
                    reinterpret_cast<void *>(nativeHasWeakCompressor),
            },
            {
                    const_cast<char *>("nativeCompress"),
                    const_cast<char *>(
                            "(Ljava/nio/ByteBuffer;JIIIIJIIILio/screenstream/capture/jpeg/internal/"
                            "encoding/NativeSegmentSink;Ljava/nio/ByteBuffer;)V"
                    ),
                    reinterpret_cast<void *>(nativeCompress),
            },
    };
    constexpr std::size_t kRuntimeMethodArraySize = sizeof(kRuntimeMethods) / sizeof(kRuntimeMethods[0]);
    static_assert(kRuntimeMethodArraySize == 4);
    static_assert(kRuntimeMethodArraySize <= static_cast<std::size_t>(std::numeric_limits<jint>::max()));
    constexpr jint kRuntimeMethodCount = static_cast<jint>(kRuntimeMethodArraySize);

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

        const jint registration = env->RegisterNatives(receiverClass, kRuntimeMethods, kRuntimeMethodCount);
        env->DeleteLocalRef(receiverClass);
        if (registration != JNI_OK || env->ExceptionCheck()) return JNI_ERR;
        return JNI_VERSION_1_6;
    } catch (...) {
        return JNI_ERR;
    }
}
