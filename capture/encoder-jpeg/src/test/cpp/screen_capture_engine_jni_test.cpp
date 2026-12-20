#include "native_jpeg_runtime.h"

#include <android/data_space.h>
#include <jni.h>

#include <algorithm>
#include <array>
#include <climits>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <vector>

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved);

struct _jmethodID {
};

namespace {

    using Probe = jboolean (*)(JNIEnv *, jobject) noexcept;
    using Compress = jint (*)(JNIEnv *, jobject, jobject, jint, jint, jint, jobject) noexcept;
    // JpegBlocks accepts direct views of at most 65,536 bytes, independent of the native writer.
    constexpr std::size_t kSegmentCapacityBytes = 65'536;

    // Production catches C++ exceptions at JNI boundaries, including those from the compressor.
    void check(bool condition, const char *message) noexcept {
        if (!condition) {
            std::fprintf(stderr, "FAIL: %s\n", message);
            std::exit(EXIT_FAILURE);
        }
    }

    enum class Failure {
        None, GetEnv, FindClass, Register, RegisterException, CapacityException, AddressException, SinkClassException, GetMethod, CodecException,
        NullView, NullViewException, ViewException, CopyFalse, CopyException, CopyInvalid, Overflow, CorruptClose,
    };

    struct Fixture;
    Fixture *active = nullptr;

    struct Fixture final {
        JNINativeInterface jni{};
        JNIInvokeInterface invocation{};
        JNIEnv env{&jni};
        JavaVM vm{&invocation};

        _jclass receiverClass, sinkClass;
        _jobject receiver, sink, rgba;
        _jmethodID copyMethod;
        _jthrowable throwable;
        jthrowable pending = nullptr;
        jobject local = nullptr;

        Failure failure = Failure::None;
        int registrations = 0;
        Probe probe = nullptr;
        Compress compress = nullptr;

        static constexpr jint width = 3;
        static constexpr jint height = 2;
        std::array<std::uint8_t, width * height * 4> pixels{};
        int capacityQueries = 0;
        jlong rgbaCapacity = pixels.size();
        void *address = pixels.data();
        jint quality = 80;
        int codecCalls = 0;
        int androidBitmapResult = ANDROID_BITMAP_RESULT_SUCCESS;
        screenstream::jpeg::NativeSegmentWriter *writerToCorrupt = nullptr;

        std::vector<std::uint8_t> encoded;
        std::array<_jobject, 3> views;
        std::vector<jlong> viewCapacities;
        const std::uint8_t *viewData = nullptr;
        int callbacks = 0;
        std::vector<std::uint8_t> copied;

        explicit Fixture(Failure failure = Failure::None);

        Fixture(const Fixture &) = delete;

        Fixture &operator=(const Fixture &) = delete;

        ~Fixture() {
            check(local == nullptr && viewData == nullptr, "JNI local reference leaked");
            check(writerToCorrupt == nullptr, "close fault injection was not reached");
            active = nullptr;
        }

        // At most one owned local should be live, even over a multi-segment transfer.
        void acquire(jobject ref) {
            check(local == nullptr, "previous local was not released");
            local = ref;
        }

        void load() {
            check(JNI_OnLoad(&vm, nullptr) == JNI_VERSION_1_6, "JNI_OnLoad failed");
            check(registrations == 1 && probe && compress, "expected one registration of both methods");
            check(local == nullptr && pending == nullptr, "registration left JNI state");
        }

        jint invoke() {
            return compress(&env, &receiver, &rgba, width, height, quality, &sink);
        }

        void expectNoTransfer(jint result, jthrowable expectedPending) const {
            check(result == -3 && codecCalls == 0, "malformed input reached compressor or returned wrong result");
            check(viewCapacities.empty() && callbacks == 0 && pending == expectedPending, "unexpected JNI state on invalid input");
        }
    };

    Fixture &state(JNIEnv *env) {
        check(active && env == &active->env, "wrong JNIEnv");
        check(active->pending == nullptr, "forbidden JNI call with a pending exception");
        return *active;
    }

    jint registerNatives(JNIEnv *env, jclass clazz, const JNINativeMethod *methods, jint count) {
        auto &f = state(env);
        check(clazz == &f.receiverClass && clazz == f.local && methods && count == 2, "incorrect registration packet");
        ++f.registrations;
        for (int index = 0; index < count; ++index) {
            const auto &method = methods[index];
            check(method.name && method.signature && method.fnPtr, "incomplete registration");
            if (std::strcmp(method.name, "nativeIsCompressorAvailable") == 0) {
                check(!f.probe && std::strcmp(method.signature, "()Z") == 0, "wrong probe descriptor or duplicate probe");
                f.probe = reinterpret_cast<Probe>(method.fnPtr);
            } else {
                check(!f.compress && std::strcmp(method.name, "nativeCompress") == 0, "wrong or duplicate compression method");
                check(std::strcmp(method.signature,
                                  "(Ljava/nio/ByteBuffer;IIILio/screenstream/capture/jpeg/internal/encoding/NativeSegmentSink;)I") == 0,
                      "wrong compression descriptor");
                f.compress = reinterpret_cast<Compress>(method.fnPtr);
            }
        }
        if (f.failure == Failure::RegisterException) f.pending = &f.throwable;
        return f.failure == Failure::Register ? JNI_ERR : JNI_OK;
    }

    jobject newView(JNIEnv *env, void *address, jlong capacity) {
        auto &f = state(env);
        const std::size_t index = f.viewCapacities.size();
        check(index < f.views.size() && address && capacity > 0 && capacity <= static_cast<jlong>(kSegmentCapacityBytes), "invalid view");
        f.viewCapacities.push_back(capacity);
        if (index == 1) {
            if (f.failure == Failure::ViewException || f.failure == Failure::NullViewException) f.pending = &f.throwable;
            if (f.failure == Failure::NullView || f.failure == Failure::NullViewException) return nullptr;
        }
        f.acquire(&f.views[index]);
        f.viewData = static_cast<const std::uint8_t *>(address);
        return f.local;
    }

    jboolean copySegment(JNIEnv *env, jobject sink, jmethodID method, va_list arguments) {
        auto &f = state(env);
        check(sink == &f.sink && method == &f.copyMethod, "wrong callback receiver or method");
        const auto view = va_arg(arguments, jobject);
        const auto count = va_arg(arguments, jint);
        check(f.viewData && view == f.local && count == f.viewCapacities.back(), "callback did not receive exact view");
        ++f.callbacks;
        if (f.callbacks == 2) {
            if (f.failure == Failure::CopyException) {
                f.pending = &f.throwable;
                // A throwing callback has no valid result. Its exception must take precedence over false.
                return JNI_FALSE;
            }
            if (f.failure == Failure::CopyFalse) return JNI_FALSE;
            if (f.failure == Failure::CopyInvalid) return 2; // Defensive case outside Kotlin Boolean values.
        }
        f.copied.insert(f.copied.end(), f.viewData, f.viewData + count);
        return JNI_TRUE;
    }

    Fixture::Fixture(Failure failure) : failure(failure) {
        check(active == nullptr, "nested JNI fixture");
        active = this;

        invocation.GetEnv = [](JavaVM *vm, void **out, jint version) {
            check(vm == &active->vm && out && version == JNI_VERSION_1_6, "invalid GetEnv request");
            if (active->failure == Failure::GetEnv) return JNI_EVERSION;
            *out = &active->env;
            return JNI_OK;
        };
        jni.FindClass = [](JNIEnv *env, const char *name) -> jclass {
            auto &f = state(env);
            check(name && std::strcmp(name, "io/screenstream/capture/jpeg/internal/encoding/NativeJpegCompressor") == 0,
                  "wrong JNI receiver class");
            if (f.failure == Failure::FindClass) {
                f.pending = &f.throwable;
                return nullptr;
            }
            f.acquire(&f.receiverClass);
            return &f.receiverClass;
        };
        jni.RegisterNatives = registerNatives;
        jni.GetDirectBufferCapacity = [](JNIEnv *env, jobject buffer) {
            auto &f = state(env);
            check(buffer == &f.rgba, "wrong RGBA capacity query");
            ++f.capacityQueries;
            // Return the exact capacity so only the injected exception can prevent address lookup.
            if (f.failure == Failure::CapacityException) f.pending = &f.throwable;
            return f.rgbaCapacity;
        };
        jni.GetDirectBufferAddress = [](JNIEnv *env, jobject buffer) {
            auto &f = state(env);
            check(buffer == &f.rgba && f.rgbaCapacity == static_cast<jlong>(f.pixels.size()), "address read before bounds check");
            if (f.failure == Failure::AddressException) f.pending = &f.throwable;
            return f.address;
        };
        jni.GetObjectClass = [](JNIEnv *env, jobject object) {
            auto &f = state(env);
            check(object == &f.sink, "wrong sink class lookup");
            f.acquire(&f.sinkClass);
            if (f.failure == Failure::SinkClassException) f.pending = &f.throwable;
            return &f.sinkClass;
        };
        jni.GetMethodID = [](JNIEnv *env, jclass clazz, const char *name, const char *descriptor) -> jmethodID {
            auto &f = state(env);
            check(clazz == &f.sinkClass && f.local == clazz, "invalid sink class");
            check(name && descriptor && std::strcmp(name, "copyNativeSegment") == 0 &&
                  std::strcmp(descriptor, "(Ljava/nio/ByteBuffer;I)Z") == 0, "wrong sink method or descriptor");
            if (f.failure == Failure::GetMethod) {
                f.pending = &f.throwable;
                return nullptr;
            }
            return &f.copyMethod;
        };
        jni.NewDirectByteBuffer = newView;
        jni.CallBooleanMethodV = copySegment;

        // Both operations remain valid while a Java exception is pending.
        jni.DeleteLocalRef = [](JNIEnv *env, jobject ref) {
            check(env == &active->env && ref && ref == active->local, "foreign or repeated local release");
            active->local = nullptr;
            active->viewData = nullptr;
        };
        jni.ExceptionCheck = [](JNIEnv *env) -> jboolean {
            check(env == &active->env, "wrong exception environment");
            if (active->writerToCorrupt) {
                // Inject only after a valid freeze, so this exercises cleanup precedence.
                auto *first = active->writerToCorrupt->firstSegment();
                check(first != nullptr, "missing segment at close injection");
                first->byteCount = 0;
                active->writerToCorrupt = nullptr;
            }
            return active->pending ? JNI_TRUE : JNI_FALSE;
        };
    }

    void testRegistrationAndProbe() {
        check(JNI_OnLoad(nullptr, nullptr) == JNI_ERR, "null VM accepted");
        for (const auto failure: {Failure::GetEnv, Failure::FindClass, Failure::Register, Failure::RegisterException}) {
            Fixture f(failure);
            check(JNI_OnLoad(&f.vm, nullptr) == JNI_ERR, "failed registration accepted");
            const bool reachedRegistration = failure == Failure::Register || failure == Failure::RegisterException;
            check(f.registrations == (reachedRegistration ? 1 : 0), "unexpected registration count");
            const bool exception = failure == Failure::FindClass || failure == Failure::RegisterException;
            check(f.pending == (exception ? &f.throwable : nullptr), "registration changed exception");
        }
        Fixture f;
        f.load();
        check(f.probe(&f.env, &f.receiver) == JNI_TRUE, "host compressor unavailable");
        f.pending = &f.throwable;
        check(f.probe(&f.env, &f.receiver) == JNI_FALSE && f.pending == &f.throwable, "probe ignored pending exception");
        f.expectNoTransfer(f.invoke(), &f.throwable);
    }

    void testInvalidInputsAndMethodLookup() {
        {
            Fixture f;
            f.load();
            const auto reject = [&](jobject rgba, jint width, jint height, jint quality, jobject sink) {
                f.expectNoTransfer(f.compress(&f.env, &f.receiver, rgba, width, height, quality, sink), nullptr);
            };
            reject(nullptr, f.width, f.height, 80, &f.sink);
            reject(&f.rgba, f.width, f.height, 80, nullptr);
            for (const int dimension: {-1, 0, INT_MAX / 4 + 1}) {
                reject(&f.rgba, dimension, f.height, 80, &f.sink);
                reject(&f.rgba, f.width, dimension, 80, &f.sink);
            }
            reject(&f.rgba, f.width, INT_MAX / (4 * f.width) + 1, 80, &f.sink);
            for (const int quality: {-1, 101}) reject(&f.rgba, f.width, f.height, quality, &f.sink);
            check(f.capacityQueries == 0, "invalid dimensions or quality reached buffer access");
            const auto required = static_cast<jlong>(f.pixels.size());
            for (const auto capacity: {required - 1, required + 1, jlong{-1}}) {
                f.rgbaCapacity = capacity;
                f.expectNoTransfer(f.invoke(), nullptr);
            }
            f.rgbaCapacity = required;
            f.address = nullptr;
            f.expectNoTransfer(f.invoke(), nullptr);
        }
        for (const auto failure: {Failure::CapacityException, Failure::AddressException, Failure::SinkClassException, Failure::GetMethod}) {
            Fixture f(failure);
            f.load();
            f.expectNoTransfer(f.invoke(), &f.throwable);
        }
    }

    void testExactMultiSegmentTransfer() {
        for (const int quality: {0, 100}) {
            Fixture f;
            f.load();
            f.quality = quality;
            f.encoded.resize(2 * kSegmentCapacityBytes + 13);
            for (std::size_t i = 0; i < f.encoded.size(); ++i) {
                f.encoded[i] = static_cast<std::uint8_t>(31 * i + i / kSegmentCapacityBytes);
            }
            check(f.invoke() == static_cast<jint>(f.encoded.size()), "wrong successful byte count");
            check(f.codecCalls == 1 && f.callbacks == 3 && f.pending == nullptr, "unexpected successful transfer state");
            check(f.viewCapacities == std::vector<jlong>{kSegmentCapacityBytes, kSegmentCapacityBytes, 13} && f.copied == f.encoded, "wrong segment transfer");
        }
    }

    void testSecondSegmentFailureStopsTransfer() {
        struct Case {
            Failure failure;
            jint expectedNativeResult;
            bool exception;
            int callbacks;
        };
        const Case cases[] = {
                {Failure::CopyFalse,         -2, false, 2},
                {Failure::CopyException,     -3, true,  2},
                {Failure::CopyInvalid,       -3, false, 2},
                {Failure::NullView,          -3, false, 1},
                {Failure::NullViewException, -3, true,  1},
                {Failure::ViewException,     -3, true,  1},
        };
        for (const auto &test: cases) {
            Fixture f(test.failure);
            f.load();
            f.encoded.resize(2 * kSegmentCapacityBytes + 13, 9);
            std::fill_n(f.encoded.begin(), kSegmentCapacityBytes, 17);
            check(f.invoke() == test.expectedNativeResult, "wrong second-segment failure result");
            check(f.pending == (test.exception ? &f.throwable : nullptr), "second-segment exception changed");
            check(f.codecCalls == 1 && f.callbacks == test.callbacks, "transfer continued after failure");
            check(f.viewCapacities == std::vector<jlong>{kSegmentCapacityBytes, kSegmentCapacityBytes}, "wrong views at failure");
            check(f.copied == std::vector<std::uint8_t>(kSegmentCapacityBytes, 17), "failure changed the copied prefix");
        }
    }

    void testCodecFailuresDoNotTransfer() {
        struct Case {
            int androidBitmapResult;
            Failure failure;
            jint expectedNativeResult;
        };
        const Case cases[] = {
                {ANDROID_BITMAP_RESULT_ALLOCATION_FAILED, Failure::None,           -1},
                {ANDROID_BITMAP_RESULT_JNI_EXCEPTION,     Failure::None,           -1},
                {ANDROID_BITMAP_RESULT_JNI_EXCEPTION,     Failure::CodecException, -3},
                {ANDROID_BITMAP_RESULT_BAD_PARAMETER,     Failure::None,           -3},
                {ANDROID_BITMAP_RESULT_SUCCESS,           Failure::CodecException, -3},
                {ANDROID_BITMAP_RESULT_SUCCESS,           Failure::Overflow,       -2},
                {ANDROID_BITMAP_RESULT_ALLOCATION_FAILED, Failure::Overflow,       -2},
                {ANDROID_BITMAP_RESULT_ALLOCATION_FAILED, Failure::CorruptClose,   -3},
        };
        for (const auto &test: cases) {
            Fixture f(test.failure);
            f.load();
            f.encoded = {2, 3, 4};
            f.androidBitmapResult = test.androidBitmapResult;
            check(f.invoke() == test.expectedNativeResult && f.codecCalls == 1, "unexpected codec failure result");
            check(f.pending == (test.failure == Failure::CodecException ? &f.throwable : nullptr), "codec exception changed");
            check(f.viewCapacities.empty() && f.callbacks == 0 && f.copied.empty(), "partial codec output transferred");
        }
    }
}

extern "C" int AndroidBitmap_compress(
        const AndroidBitmapInfo *info, int32_t dataspace, const void *pixels, int32_t format,
        int32_t quality, void *context, AndroidBitmap_CompressWriteFunc write
) {
    check(active != nullptr, "compressor called outside fixture");
    auto &f = *active;
    ++f.codecCalls;
    check(info && info->width == f.width && info->height == f.height && info->stride == f.width * 4, "incorrect dimensions");
    check(info->format == ANDROID_BITMAP_FORMAT_RGBA_8888 && info->flags == ANDROID_BITMAP_FLAGS_ALPHA_OPAQUE &&
          dataspace == ADATASPACE_SRGB && format == ANDROID_BITMAP_COMPRESS_FORMAT_JPEG, "incorrect compression format");
    check(pixels == f.pixels.data() && quality == f.quality && context && write, "incorrect compressor arguments");
    check(write(context, f.encoded.data(), f.encoded.size()), "unexpected writer failure");
    if (f.failure == Failure::Overflow || f.failure == Failure::CorruptClose) {
        check(!write(context, f.encoded.data(), static_cast<std::size_t>(INT_MAX) + 1), "writer accepted overflow");
        if (f.failure == Failure::CorruptClose) f.writerToCorrupt = static_cast<screenstream::jpeg::NativeSegmentWriter *>(context);
    }
    if (f.failure == Failure::CodecException) f.pending = &f.throwable;
    return f.androidBitmapResult;
}

int main() {
    testRegistrationAndProbe();
    testInvalidInputsAndMethodLookup();
    testExactMultiSegmentTransfer();
    testSecondSegmentFailureStopsTransfer();
    testCodecFailuresDoNotTransfer();
    return 0;
}
