#include <android/bitmap.h>
#include <android/data_space.h>
#include <jni.h>

#include "native_jpeg_runtime.h"

#include <algorithm>
#include <array>
#include <climits>
#include <cstdarg>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <iostream>
#include <memory>
#include <new>
#include <stdexcept>
#include <string>
#include <utility>
#include <vector>

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved);

struct _jmethodID final {
    int value = 0;
};

namespace {

    constexpr const char *kFacadeClassName =
            "io/screenstream/capture/jpeg/internal/encoding/NativeJpegProcess";
    constexpr const char *kSinkMethodName = "copyNativeSegment";
    constexpr const char *kSinkMethodDescriptor = "(Ljava/nio/ByteBuffer;I)V";
    constexpr std::size_t kResultBlockByteCount = 16;
    constexpr std::size_t kProducedByteCountOffset = 0;
    constexpr std::size_t kWireStatusOffset = 8;
    constexpr std::size_t kResultGuardByteCount = 8;
    constexpr std::uint8_t kResultGuardByte = 0x5a;
    constexpr std::int64_t kPendingWord = -1;
    constexpr std::int64_t kCompleteStatus = 0;
    constexpr std::int64_t kSafeCompressorRejectionStatus = 1;
    constexpr std::int64_t kNativeOutOfMemoryStatus = 2;
    constexpr std::int64_t kInternalFailureStatus = 3;
    constexpr std::int64_t kJavaThrowableStatus = 4;

    enum class ReferenceKind {
        Generic,
        Class,
        Buffer,
        Sink,
        Throwable,
        Weak,
    };

    enum class CompressorException {
        None, BadAlloc, Ordinary
    };

    struct FakeReference final : _jclass {
        ReferenceKind kind = ReferenceKind::Generic;
        void *address = nullptr;
        jlong capacity = -1;
        bool local = false;
        bool active = true;
        FakeReference *referent = nullptr;
        std::string className;
    };

    struct RegisteredMethod final {
        std::string name;
        std::string descriptor;
        void *function = nullptr;
    };

    struct FakeJniState final {
        std::vector<std::unique_ptr<FakeReference>> references;
        std::vector<RegisteredMethod> registeredMethods;
        std::vector<std::uint8_t> copiedBytes;
        std::vector<std::size_t> copiedSegmentByteCounts;
        std::vector<jlong> directViewCapacities;

        FakeReference *facadeClass = nullptr;
        FakeReference *registeredClass = nullptr;
        FakeReference *lastSegmentView = nullptr;
        std::size_t classLookupCalls = 0;
        std::size_t registrationCalls = 0;
        std::string lastMethodName;
        std::string lastMethodDescriptor;
        std::string thrownClassName;
        jint requestedJniVersion = 0;

        jint getEnvResult = JNI_OK;
        bool getEnvReturnsNull = false;
        bool failFacadeLookup = false;
        jint registerResult = JNI_OK;
        jthrowable failureThrowable = nullptr;
        jthrowable pendingThrowable = nullptr;
        std::size_t failDirectViewCall = 0;
        jthrowable directViewThrowable = nullptr;
        jthrowable failNextWeakRefWith = nullptr;
        jthrowable sinkLookupThrowable = nullptr;
        jthrowable sinkThrowable = nullptr;
        jthrowable compressorThrowable = nullptr;
        bool compressorRequestsOversizedWrite = false;
        bool failWriterClose = false;
        screenstream::jpeg::NativeSegmentWriter *writerToInvalidate = nullptr;
        bool invalidatedFrozenSegment = false;
        bool invalidJniUseObserved = false;
        std::size_t copyAttemptCount = 0;
        std::size_t failCopyCall = 0;
        std::size_t liveWeakReferences = 0;

        std::vector<std::uint8_t> compressorBytes = {0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77};
        std::int32_t compressorResult = ANDROID_BITMAP_RESULT_SUCCESS;
        CompressorException compressorException = CompressorException::None;
        bool compressorDescriptorMatched = false;
        bool writerAcceptedAllCompressorWrites = false;
        bool compressorReachedException = false;
        std::size_t compressorEntryCalls = 0;

        const void *expectedPixels = nullptr;
        std::uint32_t expectedWidth = 3;
        std::uint32_t expectedHeight = 2;
        std::uint32_t expectedStride = 12;
        std::uint32_t expectedFlags = ANDROID_BITMAP_FLAGS_ALPHA_OPAQUE;
        std::int32_t expectedFormat = ANDROID_BITMAP_FORMAT_RGBA_8888;
        std::int32_t expectedDataspace = ADATASPACE_SRGB;
        std::int32_t expectedCompressFormat = ANDROID_BITMAP_COMPRESS_FORMAT_JPEG;
        std::int32_t expectedQuality = 80;

        FakeReference *makeReference(
                ReferenceKind kind,
                bool local = false,
                void *address = nullptr,
                jlong capacity = -1,
                std::string className = {}
        ) {
            auto reference = std::make_unique<FakeReference>();
            reference->kind = kind;
            reference->address = address;
            reference->capacity = capacity;
            reference->local = local;
            reference->className = std::move(className);
            FakeReference *result = reference.get();
            references.push_back(std::move(reference));
            return result;
        }

        jthrowable makeThrowable(const std::string &className) {
            return reinterpret_cast<jthrowable>(
                    makeReference(ReferenceKind::Throwable, false, nullptr, -1, className)
            );
        }

        FakeReference *findReference(jobject object) {
            for (const auto &reference: references) {
                if (static_cast<jobject>(reference.get()) == object) return reference.get();
            }
            return nullptr;
        }

        [[nodiscard]] bool hasLiveWeakOwner(jobject owner) const {
            return std::any_of(references.begin(), references.end(), [owner](const auto &reference) {
                return reference->kind == ReferenceKind::Weak && reference->active && reference->referent == owner;
            });
        }

        [[nodiscard]] std::size_t liveLocalReferenceCount() const {
            std::size_t result = 0;
            for (const auto &reference: references) {
                if (reference->local && reference->active) ++result;
            }
            return result;
        }
    };

    struct FakeEnvironment final {
        JNIEnv interface{};
        FakeJniState *state = nullptr;
    };

    struct FakeVirtualMachine final {
        JavaVM interface{};
        FakeJniState *state = nullptr;
        FakeEnvironment *environment = nullptr;
    };

    FakeJniState &stateOf(JNIEnv *environment) {
        return *reinterpret_cast<FakeEnvironment *>(environment)->state;
    }

    FakeVirtualMachine &vmOf(JavaVM *vm) {
        return *reinterpret_cast<FakeVirtualMachine *>(vm);
    }

    bool rejectForbiddenPendingCall(FakeJniState &state) {
        if (state.pendingThrowable == nullptr) return false;
        state.invalidJniUseObserved = true;
        return true;
    }

    jclass fakeFindClass(JNIEnv *environment, const char *name) {
        FakeJniState &state = stateOf(environment);
        ++state.classLookupCalls;
        if (rejectForbiddenPendingCall(state)) return nullptr;
        const std::string className = name == nullptr ? "" : name;
        if (state.failFacadeLookup && className == kFacadeClassName) {
            state.pendingThrowable = state.failureThrowable;
            return nullptr;
        }
        auto *reference = state.makeReference(ReferenceKind::Class, true, nullptr, -1, className);
        if (className == kFacadeClassName) state.facadeClass = reference;
        return reference;
    }

    jint fakeThrowNew(JNIEnv *environment, jclass clazz, const char *) {
        FakeJniState &state = stateOf(environment);
        if (rejectForbiddenPendingCall(state)) return JNI_ERR;
        FakeReference *reference = state.findReference(clazz);
        if (reference == nullptr || reference->kind != ReferenceKind::Class) return JNI_ERR;
        state.thrownClassName = reference->className;
        state.pendingThrowable = state.makeThrowable(state.thrownClassName);
        return JNI_OK;
    }

    void fakeDeleteLocalRef(JNIEnv *environment, jobject object) {
        FakeJniState &state = stateOf(environment);
        FakeReference *reference = state.findReference(object);
        if (reference == nullptr || !reference->local || !reference->active) {
            state.invalidJniUseObserved = true;
            return;
        }
        reference->active = false;
    }

    jclass fakeGetObjectClass(JNIEnv *environment, jobject object) {
        FakeJniState &state = stateOf(environment);
        if (rejectForbiddenPendingCall(state) || state.findReference(object) == nullptr) return nullptr;
        return state.makeReference(ReferenceKind::Class, true, nullptr, -1, "NativeSegmentSink");
    }

    _jmethodID copyMethodId{};

    jmethodID fakeGetMethodID(JNIEnv *environment, jclass clazz, const char *name, const char *descriptor) {
        FakeJniState &state = stateOf(environment);
        if (rejectForbiddenPendingCall(state)) return nullptr;
        const auto *reference = state.findReference(clazz);
        if (reference == nullptr || !reference->active || reference->className != "NativeSegmentSink") {
            state.invalidJniUseObserved = true;
            return nullptr;
        }
        state.lastMethodName = name == nullptr ? "" : name;
        state.lastMethodDescriptor = descriptor == nullptr ? "" : descriptor;
        if (state.lastMethodName != kSinkMethodName || state.lastMethodDescriptor != kSinkMethodDescriptor) {
            return nullptr;
        }
        if (state.sinkLookupThrowable != nullptr) {
            state.pendingThrowable = state.sinkLookupThrowable;
            return nullptr;
        }
        return &copyMethodId;
    }

    void fakeCallVoidMethodV(JNIEnv *environment, jobject sink, jmethodID method, va_list arguments) {
        FakeJniState &state = stateOf(environment);
        if (rejectForbiddenPendingCall(state)) return;
        jobject buffer = va_arg(arguments, jobject);
        const jint byteCount = va_arg(arguments, jint);
        FakeReference *sinkReference = state.findReference(sink);
        FakeReference *bufferReference = state.findReference(buffer);
        if (sinkReference == nullptr || sinkReference->kind != ReferenceKind::Sink ||
            method != &copyMethodId || bufferReference == nullptr ||
            bufferReference->kind != ReferenceKind::Buffer || !bufferReference->active ||
            byteCount <= 0 || bufferReference->address == nullptr || bufferReference->capacity != byteCount) {
            state.invalidJniUseObserved = true;
            return;
        }
        ++state.copyAttemptCount;
        if (state.copyAttemptCount == state.failCopyCall) {
            state.pendingThrowable = state.sinkThrowable;
            return;
        }
        const auto *first = static_cast<const std::uint8_t *>(bufferReference->address);
        state.copiedBytes.insert(state.copiedBytes.end(), first, first + byteCount);
        state.copiedSegmentByteCounts.push_back(static_cast<std::size_t>(byteCount));
    }

    jint fakeRegisterNatives(
            JNIEnv *environment,
            jclass clazz,
            const JNINativeMethod *methods,
            jint methodCount
    ) {
        FakeJniState &state = stateOf(environment);
        ++state.registrationCalls;
        if (rejectForbiddenPendingCall(state)) return JNI_ERR;
        state.registeredClass = state.findReference(clazz);
        if (state.registeredClass == nullptr || state.registeredClass != state.facadeClass ||
            !state.registeredClass->active || !state.registeredClass->local || methods == nullptr || methodCount <= 0) {
            state.invalidJniUseObserved = true;
            return JNI_ERR;
        }
        state.registeredMethods.clear();
        for (jint index = 0; index < methodCount; ++index) {
            state.registeredMethods.push_back({
                                                      methods[index].name == nullptr ? "" : methods[index].name,
                                                      methods[index].signature == nullptr ? "" : methods[index].signature,
                                                      methods[index].fnPtr,
                                              });
        }
        if (state.registerResult != JNI_OK) state.pendingThrowable = state.failureThrowable;
        return state.registerResult;
    }

    jboolean fakeExceptionCheck(JNIEnv *environment) {
        FakeJniState &state = stateOf(environment);
        if (auto *writer = std::exchange(state.writerToInvalidate, nullptr)) {
            // The first check after the compressor returns follows freeze. Invalidate the segment length while
            // leaving the chain linked so the real close path can detect the fault and release the chain.
            auto *segment = writer->firstSegment();
            if (writer->fault() == screenstream::jpeg::WriterFault::ResourceExhausted &&
                segment != nullptr && segment->segmentByteCount > 0 &&
                static_cast<std::size_t>(segment->segmentByteCount) == state.compressorBytes.size()) {
                segment->segmentByteCount = 0;
                state.invalidatedFrozenSegment = true;
            }
        }
        return state.pendingThrowable == nullptr ? JNI_FALSE : JNI_TRUE;
    }

    jobject fakeNewDirectByteBuffer(JNIEnv *environment, void *address, jlong capacity) {
        FakeJniState &state = stateOf(environment);
        if (rejectForbiddenPendingCall(state)) return nullptr;
        state.directViewCapacities.push_back(capacity);
        if (state.lastSegmentView != nullptr && state.lastSegmentView->active) {
            state.invalidJniUseObserved = true;
            return nullptr;
        }
        if (state.directViewCapacities.size() == state.failDirectViewCall) {
            state.pendingThrowable = state.directViewThrowable;
            return nullptr;
        }
        if (address == nullptr || capacity <= 0) return nullptr;
        auto *view = state.makeReference(ReferenceKind::Buffer, true, address, capacity);
        if (state.compressorEntryCalls != 0) state.lastSegmentView = view;
        return view;
    }

    void *fakeGetDirectBufferAddress(JNIEnv *environment, jobject buffer) {
        FakeJniState &state = stateOf(environment);
        if (rejectForbiddenPendingCall(state)) return nullptr;
        FakeReference *reference = state.findReference(buffer);
        if (reference == nullptr || reference->kind != ReferenceKind::Buffer || !reference->active) return nullptr;
        return reference->address;
    }

    jlong fakeGetDirectBufferCapacity(JNIEnv *environment, jobject buffer) {
        FakeJniState &state = stateOf(environment);
        if (rejectForbiddenPendingCall(state)) return -1;
        FakeReference *reference = state.findReference(buffer);
        if (reference == nullptr || reference->kind != ReferenceKind::Buffer || !reference->active) return -1;
        return reference->capacity;
    }

    jweak fakeNewWeakGlobalRef(JNIEnv *environment, jobject object) {
        FakeJniState &state = stateOf(environment);
        if (rejectForbiddenPendingCall(state)) return nullptr;
        if (state.failNextWeakRefWith != nullptr) {
            state.pendingThrowable = state.failNextWeakRefWith;
            state.failNextWeakRefWith = nullptr;
            return nullptr;
        }
        FakeReference *referent = state.findReference(object);
        if (referent == nullptr || !referent->active) return nullptr;
        FakeReference *reference = state.makeReference(ReferenceKind::Weak);
        reference->referent = referent;
        ++state.liveWeakReferences;
        return reference;
    }

    void fakeDeleteWeakGlobalRef(JNIEnv *environment, jweak reference) {
        FakeJniState &state = stateOf(environment);
        FakeReference *stored = state.findReference(reference);
        if (stored == nullptr || stored->kind != ReferenceKind::Weak || !stored->active) {
            state.invalidJniUseObserved = true;
            return;
        }
        stored->active = false;
        --state.liveWeakReferences;
    }

    jboolean fakeIsSameObject(JNIEnv *environment, jobject first, jobject second) {
        FakeJniState &state = stateOf(environment);
        if (rejectForbiddenPendingCall(state)) return JNI_FALSE;
        const auto referentOf = [&state](jobject object) {
            FakeReference *reference = state.findReference(object);
            if (reference == nullptr || !reference->active) return static_cast<FakeReference *>(nullptr);
            return reference->kind == ReferenceKind::Weak ? reference->referent : reference;
        };
        return referentOf(first) == referentOf(second) ? JNI_TRUE : JNI_FALSE;
    }

    jint fakeGetEnv(JavaVM *vm, void **environment, jint version) {
        FakeVirtualMachine &virtualMachine = vmOf(vm);
        FakeJniState &state = *virtualMachine.state;
        state.requestedJniVersion = version;
        if (state.getEnvResult != JNI_OK) {
            *environment = nullptr;
            return state.getEnvResult;
        }
        *environment = state.getEnvReturnsNull ? nullptr : &virtualMachine.environment->interface;
        return JNI_OK;
    }

    const JNINativeInterface jniFunctions = {
            nullptr,
            nullptr,
            nullptr,
            nullptr,
            &fakeFindClass,
            &fakeThrowNew,
            &fakeDeleteLocalRef,
            &fakeGetObjectClass,
            &fakeGetMethodID,
            &fakeCallVoidMethodV,
            &fakeRegisterNatives,
            &fakeExceptionCheck,
            &fakeNewDirectByteBuffer,
            &fakeGetDirectBufferAddress,
            &fakeGetDirectBufferCapacity,
            &fakeNewWeakGlobalRef,
            &fakeDeleteWeakGlobalRef,
            &fakeIsSameObject,
    };

    const JNIInvokeInterface invocationFunctions = {
            nullptr,
            nullptr,
            nullptr,
            &fakeGetEnv,
    };

    struct Harness final {
        FakeJniState state;
        FakeEnvironment environment;
        FakeVirtualMachine vm;

        Harness() {
            environment.interface.functions = &jniFunctions;
            environment.state = &state;
            vm.interface.functions = &invocationFunctions;
            vm.state = &state;
            vm.environment = &environment;
        }

        jobject makeBuffer(void *address, jlong capacity) {
            return state.makeReference(ReferenceKind::Buffer, false, address, capacity);
        }

        jobject makeSink() {
            return state.makeReference(ReferenceKind::Sink);
        }
    };

    FakeJniState *activeCompressorState = nullptr;

    class ActiveCompressorState final {
    public:
        explicit ActiveCompressorState(FakeJniState &state) {
            if (activeCompressorState != nullptr) throw std::runtime_error("nested compressor state");
            activeCompressorState = &state;
        }

        ~ActiveCompressorState() {
            activeCompressorState = nullptr;
        }

        ActiveCompressorState(const ActiveCompressorState &) = delete;

        ActiveCompressorState &operator=(const ActiveCompressorState &) = delete;
    };

    void require(bool condition, const std::string &message) {
        if (!condition) throw std::runtime_error(message);
    }

    bool sameReference(jthrowable first, jthrowable second) {
        return reinterpret_cast<void *>(first) == reinterpret_cast<void *>(second);
    }

    std::int64_t readWord(const std::uint8_t *block, std::size_t offset) {
        std::int64_t result = 0;
        std::memcpy(&result, block + offset, sizeof(result));
        return result;
    }

    using AllocateFunction = jobject (*)(JNIEnv *, jobject, jlong);
    using FreeFunction = void (*)(JNIEnv *, jobject, jobject);
    using CapabilityFunction = jboolean (*)(JNIEnv *, jobject);
    using CompressFunction = void (*)(
            JNIEnv *,
            jobject,
            jobject,
            jlong,
            jint,
            jint,
            jint,
            jint,
            jlong,
            jint,
            jint,
            jint,
            jobject,
            jobject
    );

    struct RegisteredJniEntries final {
        AllocateFunction allocate = nullptr;
        FreeFunction free = nullptr;
        CapabilityFunction hasCompressor = nullptr;
        CompressFunction compress = nullptr;
    };

    void requireExactRegistration(const FakeJniState &state) {
        require(state.requestedJniVersion == JNI_VERSION_1_6, "JNI version mismatch");
        require(state.classLookupCalls == 1 && state.registrationCalls == 1,
                "expected one class lookup and one registration");
        require(state.facadeClass != nullptr && state.registeredClass == state.facadeClass &&
                state.registeredClass->className == kFacadeClassName, "registered facade class identity mismatch");
        require(!state.registeredClass->active, "registration left the receiver class local reference live");
        const std::array<std::pair<const char *, const char *>, 4> expected = {{
                                                                                       {"nativeAllocateCarrier", "(J)Ljava/nio/ByteBuffer;"},
                                                                                       {"nativeFreeCarrier", "(Ljava/nio/ByteBuffer;)V"},
                                                                                       {"nativeHasWeakCompressor", "()Z"},
                                                                                       {"nativeCompress",
                                                                                        "(Ljava/nio/ByteBuffer;JIIIIJIIILio/screenstream/capture/jpeg/internal/"
                                                                                        "encoding/NativeSegmentSink;Ljava/nio/ByteBuffer;)V"},
                                                                               }};
        require(state.registeredMethods.size() == expected.size(), "registered packet size mismatch");
        for (std::size_t index = 0; index < expected.size(); ++index) {
            const auto &method = state.registeredMethods[index];
            require(method.name == expected[index].first && method.descriptor == expected[index].second &&
                    method.function != nullptr, "registration entry mismatch for " + std::string(expected[index].first));
        }
    }

    RegisteredJniEntries registerJniEntries(Harness &harness) {
        require(JNI_OnLoad(&harness.vm.interface, nullptr) == JNI_VERSION_1_6, "JNI_OnLoad failed");
        require(harness.state.pendingThrowable == nullptr, "successful JNI_OnLoad left a Throwable");
        // Check the actual name and descriptor before any fixture reinterprets a function pointer.
        requireExactRegistration(harness.state);
        const auto &methods = harness.state.registeredMethods;
        return {
                reinterpret_cast<AllocateFunction>(methods[0].function),
                reinterpret_cast<FreeFunction>(methods[1].function),
                reinterpret_cast<CapabilityFunction>(methods[2].function),
                reinterpret_cast<CompressFunction>(methods[3].function),
        };
    }

    class ScopedCarrier final {
    public:
        ScopedCarrier(Harness &harness, const RegisteredJniEntries &packet, jlong byteCount) :
                harness_(harness), packet_(packet),
                carrier_(packet.allocate(&harness.environment.interface, nullptr, byteCount)) {}

        ~ScopedCarrier() {
            if (carrier_ == nullptr) return;
            auto *environment = &harness_.environment.interface;
            if (harness_.state.hasLiveWeakOwner(carrier_)) {
                // Best-effort cleanup when an assertion failed before the explicit release.
                harness_.state.pendingThrowable = nullptr;
                packet_.free(environment, nullptr, carrier_);
            }
            environment->DeleteLocalRef(carrier_);
        }

        ScopedCarrier(const ScopedCarrier &) = delete;

        ScopedCarrier &operator=(const ScopedCarrier &) = delete;

        [[nodiscard]] jobject get() const { return carrier_; }

    private:
        Harness &harness_;
        const RegisteredJniEntries &packet_;
        jobject carrier_;
    };

    struct FrameInput final {
        jlong rgbaByteCount = 24;
        jint width = 3;
        jint height = 2;
        jint stride = 12;
        jint quality = 80;
    };

    struct CompressionFixture final {
        Harness harness;
        RegisteredJniEntries packet;
        std::array<std::uint8_t, 24> pixels{};
        alignas(std::int64_t) std::array<std::uint8_t, kResultBlockByteCount + 2 * kResultGuardByteCount> resultStorage{};
        FakeReference *carrierReference = nullptr;
        jobject carrier = nullptr;
        jobject sink = nullptr;
        jobject result = nullptr;

        explicit CompressionFixture(jlong resultCapacity = static_cast<jlong>(kResultBlockByteCount)) :
                packet(registerJniEntries(harness)) {
            pixels.fill(0x7a);
            resultStorage.fill(kResultGuardByte);
            const auto resultBlock = resultStorage.begin() + kResultGuardByteCount;
            std::fill_n(resultBlock, kResultBlockByteCount, 0xff);
            carrierReference = harness.state.makeReference(
                    ReferenceKind::Buffer,
                    false,
                    pixels.data(),
                    static_cast<jlong>(pixels.size())
            );
            carrier = carrierReference;
            sink = harness.makeSink();
            result = harness.makeBuffer(resultStorage.data() + kResultGuardByteCount, resultCapacity);
            harness.state.expectedPixels = pixels.data();
        }

        void invoke(const FrameInput &input = {}) {
            ActiveCompressorState active(harness.state);
            packet.compress(
                    &harness.environment.interface,
                    nullptr,
                    carrier,
                    input.rgbaByteCount,
                    input.width,
                    input.height,
                    input.stride,
                    ANDROID_BITMAP_FORMAT_RGBA_8888,
                    ANDROID_BITMAP_FLAGS_ALPHA_OPAQUE,
                    ADATASPACE_SRGB,
                    ANDROID_BITMAP_COMPRESS_FORMAT_JPEG,
                    input.quality,
                    sink,
                    result
            );
        }

        [[nodiscard]] std::int64_t producedByteCount() const {
            return readWord(resultStorage.data() + kResultGuardByteCount, kProducedByteCountOffset);
        }

        [[nodiscard]] std::int64_t status() const {
            return readWord(resultStorage.data() + kResultGuardByteCount, kWireStatusOffset);
        }

        void requireIntactResultGuards(const std::string &context) const {
            const auto intact = [](std::uint8_t byte) { return byte == kResultGuardByte; };
            require(std::all_of(resultStorage.begin(), resultStorage.begin() + kResultGuardByteCount, intact) &&
                    std::all_of(resultStorage.end() - kResultGuardByteCount, resultStorage.end(), intact),
                    context + ": result block wrote outside its two words");
        }
    };

    void requireCleanLocalsAndJniUse(const FakeJniState &state, const std::string &context) {
        require(state.liveLocalReferenceCount() == 0, context + ": live call-local reference remained");
        require(!state.invalidJniUseObserved, context + ": invalid JNI use was observed");
    }

    // Verification: ENC-04
    void testOnLoadRegistersExactMethodsAndReturnsJniErrOnFailure() {
        require(JNI_OnLoad(nullptr, nullptr) == JNI_ERR, "null VM was accepted");
        {
            Harness harness;
            registerJniEntries(harness);
            requireCleanLocalsAndJniUse(harness.state, "successful registration");
        }
        for (const jint getEnvResult: {JNI_EVERSION, JNI_OK}) {
            Harness harness;
            FakeJniState &state = harness.state;
            state.getEnvResult = getEnvResult;
            state.getEnvReturnsNull = getEnvResult == JNI_OK;
            require(JNI_OnLoad(&harness.vm.interface, nullptr) == JNI_ERR, "unavailable environment was accepted");
            require(state.requestedJniVersion == JNI_VERSION_1_6 &&
                    state.classLookupCalls == 0 && state.registrationCalls == 0,
                    "unavailable environment advanced to registration");
            requireCleanLocalsAndJniUse(state, "unavailable environment");
        }
        {
            Harness harness;
            FakeJniState &state = harness.state;
            const jthrowable original = state.makeThrowable("java/lang/NoClassDefFoundError");
            state.failureThrowable = original;
            state.failFacadeLookup = true;
            require(JNI_OnLoad(&harness.vm.interface, nullptr) == JNI_ERR, "class lookup failure was accepted");
            require(state.classLookupCalls == 1 && state.registrationCalls == 0,
                    "failed class lookup advanced to registration");
            require(sameReference(state.pendingThrowable, original), "class lookup Throwable was replaced or cleared");
            requireCleanLocalsAndJniUse(state, "class lookup failure");
        }
        for (const bool withThrowable: {false, true}) {
            Harness harness;
            FakeJniState &state = harness.state;
            const jthrowable original = withThrowable ? state.makeThrowable("java/lang/NoSuchMethodError") : nullptr;
            state.failureThrowable = original;
            state.registerResult = JNI_ERR;
            require(JNI_OnLoad(&harness.vm.interface, nullptr) == JNI_ERR, "registration failure was accepted");
            requireExactRegistration(state);
            require(sameReference(state.pendingThrowable, original), "registration changed the pending Throwable");
            requireCleanLocalsAndJniUse(state, "registration failure");
        }
    }

    // Verification: ENC-04
    void testCarrierRequiresExactLiveView() {
        Harness harness;
        const RegisteredJniEntries packet = registerJniEntries(harness);
        FakeJniState &state = harness.state;
        JNIEnv *environment = &harness.environment.interface;
        require(packet.hasCompressor(environment, nullptr) == JNI_TRUE && state.pendingThrowable == nullptr,
                "linked host compressor capability was not visible");

        {
            ScopedCarrier allocated(harness, packet, 64);
            jobject carrier = allocated.get();
            const FakeReference *reference = state.findReference(carrier);
            require(reference != nullptr && reference->kind == ReferenceKind::Buffer &&
                    reference->address != nullptr && reference->capacity == 64 && state.pendingThrowable == nullptr,
                    "native carrier was not the exact positive direct range");
            require(state.hasLiveWeakOwner(carrier), "carrier identity was not retained");

            jobject alias = harness.makeBuffer(reference->address, reference->capacity);
            packet.free(environment, nullptr, alias);
            require(state.pendingThrowable != nullptr && state.thrownClassName == "java/lang/IllegalArgumentException" &&
                    state.hasLiveWeakOwner(carrier), "a different direct view consumed the carrier owner");
            state.pendingThrowable = nullptr;

            packet.free(environment, nullptr, carrier);
            require(state.pendingThrowable == nullptr && state.liveWeakReferences == 0,
                    "free did not consume the exact carrier owner");
            packet.free(environment, nullptr, carrier);
            require(state.pendingThrowable != nullptr && state.thrownClassName == "java/lang/IllegalArgumentException",
                    "free accepted an already released carrier");
            state.pendingThrowable = nullptr;
        }
        requireCleanLocalsAndJniUse(state, "carrier lifecycle");
    }

    // Verification: ENC-04
    void testCarrierAllocationRejectsBoundsAndRollsBackFailedSetup() {
        Harness harness;
        const RegisteredJniEntries packet = registerJniEntries(harness);
        FakeJniState &state = harness.state;
        for (const jlong invalidSize: {jlong{-1}, jlong{0}, static_cast<jlong>(INT_MAX) + 1}) {
            ScopedCarrier allocation(harness, packet, invalidSize);
            require(allocation.get() == nullptr && state.pendingThrowable != nullptr &&
                    state.thrownClassName == "java/lang/IllegalArgumentException" && state.directViewCapacities.empty(),
                    "invalid carrier size was not rejected before direct-view creation");
            state.pendingThrowable = nullptr;
            requireCleanLocalsAndJniUse(state, "invalid carrier size");
        }

        for (const bool failView: {true, false}) {
            const std::string context = failView ? "carrier direct-view failure" : "carrier owner registration failure";
            const jthrowable original = state.makeThrowable("java/lang/OutOfMemoryError");
            if (failView) {
                state.failDirectViewCall = state.directViewCapacities.size() + 1;
                state.directViewThrowable = original;
            } else {
                state.failNextWeakRefWith = original;
            }
            ScopedCarrier allocation(harness, packet, 48);
            require(allocation.get() == nullptr && sameReference(state.pendingThrowable, original) &&
                    state.liveWeakReferences == 0, context + ": failed allocation changed the Throwable or retained ownership");
            state.pendingThrowable = nullptr;
            requireCleanLocalsAndJniUse(state, context);
        }
    }

    // Verification: ENC-04
    void testEntriesPreservePreexistingThrowable() {
        CompressionFixture fixture;
        FakeJniState &state = fixture.harness.state;
        JNIEnv *environment = &fixture.harness.environment.interface;
        {
            ScopedCarrier allocated(fixture.harness, fixture.packet, 32);
            jobject carrier = allocated.get();
            require(carrier != nullptr && state.hasLiveWeakOwner(carrier), "pending-entry carrier setup failed");
            const auto viewCount = state.directViewCapacities.size();
            const jthrowable original = state.makeThrowable("java/lang/RuntimeException");
            state.pendingThrowable = original;

            ScopedCarrier refused(fixture.harness, fixture.packet, 16);
            require(refused.get() == nullptr && sameReference(state.pendingThrowable, original),
                    "allocation did not preserve the preexisting Throwable");
            require(fixture.packet.hasCompressor(environment, nullptr) == JNI_FALSE &&
                    sameReference(state.pendingThrowable, original), "capability did not preserve the preexisting Throwable");
            fixture.invoke();
            require(sameReference(state.pendingThrowable, original) &&
                    fixture.producedByteCount() == kPendingWord && fixture.status() == kPendingWord,
                    "compression changed the preexisting Throwable or armed the wire");
            fixture.requireIntactResultGuards("preexisting Throwable");
            require(state.compressorEntryCalls == 0 && state.directViewCapacities.size() == viewCount &&
                    state.copyAttemptCount == 0 && state.copiedBytes.empty(),
                    "pending entry reached the compressor or segment sink");

            fixture.packet.free(environment, nullptr, carrier);
            require(sameReference(state.pendingThrowable, original) && state.hasLiveWeakOwner(carrier),
                    "pending free changed the Throwable or consumed the carrier");
            state.pendingThrowable = nullptr;
            fixture.packet.free(environment, nullptr, carrier);
            require(state.pendingThrowable == nullptr && state.liveWeakReferences == 0,
                    "exact free after the pending attempt did not release the carrier");
        }
        requireCleanLocalsAndJniUse(state, "preexisting Throwable entries");
    }

    // Verification: ENC-04
    void testMalformedCompressionInputsFailBeforeCompressorEntry() {
        for (const jlong capacity: {jlong{15}, jlong{17}}) {
            CompressionFixture fixture(capacity);
            fixture.invoke();
            const FakeJniState &state = fixture.harness.state;
            require(fixture.producedByteCount() == kPendingWord && fixture.status() == kPendingWord,
                    "wrong-sized result block was mutated");
            require(state.compressorEntryCalls == 0 && state.directViewCapacities.empty() &&
                    state.copyAttemptCount == 0 && state.copiedBytes.empty() && state.pendingThrowable == nullptr,
                    "wrong-sized result block reached compression or transfer");
            fixture.requireIntactResultGuards("wrong-sized result block");
            requireCleanLocalsAndJniUse(state, "wrong-sized result block");
        }

        struct InvalidInput final {
            const char *name;
            FrameInput frame;
            jlong carrierCapacity = 24;
            bool failsSinkLookup = false;
        };
        constexpr jlong oversizedBytes = static_cast<jlong>(INT_MAX) + 1;
        const std::array<InvalidInput, 7> invalidInputs = {{
                                                                   {"non-tight row", {24, 3, 2, 16, 80}},
                                                                   {"inconsistent total", {25, 3, 2, 12, 80}, 25},
                                                                   {"consistent oversized total", {oversizedBytes, 1 << 28, 2, 1 << 30, 80}, oversizedBytes},
                                                                   {"quality outside range", {24, 3, 2, 12, 101}},
                                                                   {"short direct carrier", {}, 23},
                                                                   {"oversized direct carrier", {}, 25},
                                                                   {"failed sink lookup", {}, 24, true},
                                                           }};
        for (const auto &invalid: invalidInputs) {
            CompressionFixture fixture;
            FakeJniState &state = fixture.harness.state;
            fixture.carrierReference->capacity = invalid.carrierCapacity;
            const jthrowable original = invalid.failsSinkLookup ?
                                        state.makeThrowable("java/lang/NoSuchMethodError") : nullptr;
            state.sinkLookupThrowable = original;

            fixture.invoke(invalid.frame);

            const std::string context = invalid.name;
            require(fixture.producedByteCount() == 0 && fixture.status() == kInternalFailureStatus,
                    context + ": rejected input did not return zero bytes and InternalFailure");
            require(sameReference(state.pendingThrowable, original), context + ": pending Throwable changed");
            require(state.compressorEntryCalls == 0 && state.directViewCapacities.empty() &&
                    state.copyAttemptCount == 0 && state.copiedBytes.empty(),
                    context + ": rejected input reached compression or transfer");
            fixture.requireIntactResultGuards(context);
            requireCleanLocalsAndJniUse(state, context);
        }
    }

    constexpr std::size_t kFullSegmentBytes = screenstream::jpeg::kNativeSegmentPayloadCapacity;

    std::vector<std::uint8_t> transferBytes() {
        std::vector<std::uint8_t> bytes(2 * kFullSegmentBytes + 17);
        for (std::size_t index = 0; index < bytes.size(); ++index) {
            // A position-only byte pattern would repeat on the next full segment.
            bytes[index] = static_cast<std::uint8_t>(index * 31U + 37U * (index / kFullSegmentBytes + 1U));
        }
        return bytes;
    }

    // Verification: ENC-04
    void testCompressTransfersExactBytesAndCompletesWire() {
        CompressionFixture fixture;
        FakeJniState &state = fixture.harness.state;
        const auto expected = transferBytes();
        state.compressorBytes = expected;

        fixture.invoke();

        require(state.compressorEntryCalls == 1 && state.compressorDescriptorMatched,
                "compression did not enter once with the exact maintained descriptor");
        require(state.writerAcceptedAllCompressorWrites, "fake compressor output was rejected");
        require(state.copiedBytes == expected, "sink bytes were not exact FIFO output");
        require(state.directViewCapacities == std::vector<jlong>({kFullSegmentBytes, kFullSegmentBytes, 17}) &&
                state.copyAttemptCount == 3 &&
                state.copiedSegmentByteCounts == std::vector<std::size_t>({kFullSegmentBytes, kFullSegmentBytes, 17}),
                "successful transfer did not copy the exact three-segment FIFO");
        require(fixture.producedByteCount() == static_cast<std::int64_t>(expected.size()) &&
                fixture.status() == kCompleteStatus, "successful transfer wire result mismatch");
        require(state.pendingThrowable == nullptr, "successful transfer left a Throwable");
        require(state.lastMethodName == kSinkMethodName && state.lastMethodDescriptor == kSinkMethodDescriptor,
                "sink boundary descriptor mismatch");
        fixture.requireIntactResultGuards("successful compression");
        requireCleanLocalsAndJniUse(state, "successful compression");
    }

    // Verification: ENC-04
    void testSecondSegmentFailureStopsTransfer() {
        struct TransferFailure final {
            const char *name;
            bool failsCopy;
            const char *throwableClass;
            std::int64_t expectedStatus;
        };
        const std::array<TransferFailure, 3> failures = {{
                                                                 {"second sink copy throws", true, "java/lang/RuntimeException", kJavaThrowableStatus},
                                                                 {"second view creation throws", false, "java/lang/OutOfMemoryError", kJavaThrowableStatus},
                                                                 {"second view creation returns null", false, nullptr, kInternalFailureStatus},
                                                         }};
        const auto expected = transferBytes();
        const std::vector<std::uint8_t> expectedPrefix(expected.begin(), expected.begin() + kFullSegmentBytes);
        for (const auto &failure: failures) {
            CompressionFixture fixture;
            FakeJniState &state = fixture.harness.state;
            state.compressorBytes = expected;
            const jthrowable original = failure.throwableClass == nullptr ?
                                        nullptr : state.makeThrowable(failure.throwableClass);
            if (failure.failsCopy) {
                state.failCopyCall = 2;
                state.sinkThrowable = original;
            } else {
                state.failDirectViewCall = 2;
                state.directViewThrowable = original;
            }

            fixture.invoke();

            const std::string context = failure.name;
            require(sameReference(state.pendingThrowable, original), context + ": pending Throwable changed");
            require(fixture.producedByteCount() == static_cast<std::int64_t>(expected.size()) &&
                    fixture.status() == failure.expectedStatus, context + ": wire result mismatch");
            require(state.directViewCapacities == std::vector<jlong>({kFullSegmentBytes, kFullSegmentBytes}) &&
                    state.copyAttemptCount == (failure.failsCopy ? 2U : 1U),
                    context + ": transfer did not stop at the failing boundary");
            require(state.copiedSegmentByteCounts == std::vector<std::size_t>({kFullSegmentBytes}) &&
                    state.copiedBytes == expectedPrefix, context + ": expected only the exact first copied segment");
            fixture.requireIntactResultGuards(context);
            requireCleanLocalsAndJniUse(state, context);
        }
    }

    // Verification: ENC-04
    void testCompressorRejectionAndCallbackOverflowDoNotCopy() {
        {
            CompressionFixture fixture;
            fixture.harness.state.compressorResult = ANDROID_BITMAP_RESULT_ALLOCATION_FAILED;
            fixture.invoke();

            require(fixture.harness.state.writerAcceptedAllCompressorWrites,
                    "clean rejecting compressor did not write its partial bytes");
            require(fixture.producedByteCount() ==
                    static_cast<std::int64_t>(fixture.harness.state.compressorBytes.size()) &&
                    fixture.status() == kSafeCompressorRejectionStatus,
                    "clean compressor rejection did not preserve status and byte evidence");
            require(fixture.harness.state.copyAttemptCount == 0 &&
                    fixture.harness.state.copiedBytes.empty(),
                    "clean compressor rejection copied a native segment");
            require(fixture.harness.state.pendingThrowable == nullptr,
                    "clean compressor rejection left a Throwable");
            requireCleanLocalsAndJniUse(fixture.harness.state, "clean compressor rejection");
        }
        {
            CompressionFixture fixture;
            fixture.harness.state.compressorRequestsOversizedWrite = true;
            fixture.harness.state.compressorBytes.clear();
            fixture.harness.state.compressorResult = ANDROID_BITMAP_RESULT_ALLOCATION_FAILED;
            fixture.invoke();

            require(!fixture.harness.state.writerAcceptedAllCompressorWrites,
                    "oversized compressor callback was accepted");
            require(fixture.producedByteCount() == 0 && fixture.status() == kNativeOutOfMemoryStatus,
                    "oversized callback did not fail before accepting bytes");
            require(fixture.harness.state.copyAttemptCount == 0 &&
                    fixture.harness.state.copiedBytes.empty(),
                    "oversized callback copied a native segment");
            require(fixture.harness.state.pendingThrowable == nullptr,
                    "oversized callback left a Throwable");
            requireCleanLocalsAndJniUse(fixture.harness.state, "oversized callback");
        }
    }

    // Verification: ENC-04
    void testIncoherentCloseOverridesWriterOutOfMemoryStatus() {
        for (const bool failClose: {false, true}) {
            CompressionFixture fixture;
            FakeJniState &state = fixture.harness.state;
            const std::string context = failClose ? "failed close after writer OOM" : "clean close after writer OOM";
            state.compressorRequestsOversizedWrite = true;
            state.compressorResult = ANDROID_BITMAP_RESULT_ALLOCATION_FAILED;
            state.failWriterClose = failClose;
            fixture.invoke();

            require(!state.writerAcceptedAllCompressorWrites, context + ": oversized compressor callback was accepted");
            require(state.invalidatedFrozenSegment == failClose, context + ": close fault injection did not match setup");
            require(fixture.producedByteCount() == 7, context + ": wire did not preserve the seven-byte prefix");
            const auto expectedStatus = failClose ? kInternalFailureStatus : kNativeOutOfMemoryStatus;
            require(fixture.status() == expectedStatus,
                    context + ": unexpected final wire status " + std::to_string(fixture.status()));
            require(state.directViewCapacities.empty() && state.copyAttemptCount == 0 && state.copiedBytes.empty(),
                    context + ": writer OOM entered segment transfer");
            require(state.pendingThrowable == nullptr, context + ": compression left a Throwable");
            requireCleanLocalsAndJniUse(state, context);
        }
    }

    // Verification: ENC-04
    void testCompressorExceptionPreservesWirePrecedenceWithoutCopying() {
        struct ExceptionCase final {
            const char *name;
            CompressorException compressorException;
            bool overflowsWriterByteCount;
            bool pendingThrowable;
            std::int64_t expectedStatus;
        };
        const std::array<ExceptionCase, 4> cases = {{
                                                            {"bad_alloc with no writer fault", CompressorException::BadAlloc, false, false,
                                                             kInternalFailureStatus},
                                                            {"ordinary exception with pending Throwable and no writer OOM", CompressorException::Ordinary,
                                                             false, true, kInternalFailureStatus},
                                                            {"ordinary exception after writer OOM", CompressorException::Ordinary, true, false,
                                                             kNativeOutOfMemoryStatus},
                                                            {"bad_alloc after writer OOM with pending Throwable", CompressorException::BadAlloc, true, true,
                                                             kJavaThrowableStatus},
                                                    }};
        // Here the native callback's checked-size OOM drives the registered JNI path. Allocation denial is injected
        // independently through the real writer's tracked allocator in native_jpeg_runtime_test.
        for (const ExceptionCase &exceptionCase: cases) {
            CompressionFixture fixture;
            FakeJniState &state = fixture.harness.state;
            const std::string context = std::string(exceptionCase.name) + ": ";
            const jthrowable original = exceptionCase.pendingThrowable ?
                                        state.makeThrowable("java/lang/RuntimeException") : nullptr;
            state.compressorRequestsOversizedWrite = exceptionCase.overflowsWriterByteCount;
            state.compressorException = exceptionCase.compressorException;
            state.compressorThrowable = original;
            fixture.invoke();

            require(state.compressorReachedException, context + "compressor did not reach the arranged throw");
            require(fixture.status() == exceptionCase.expectedStatus, context + "unexpected final wire status");
            require(fixture.producedByteCount() == static_cast<std::int64_t>(state.compressorBytes.size()),
                    context + "wire did not preserve accepted bytes");
            require(state.writerAcceptedAllCompressorWrites == !exceptionCase.overflowsWriterByteCount,
                    context + "writer callback did not return the arranged outcome");
            require(sameReference(state.pendingThrowable, original), context + "pending Throwable identity changed");
            require(state.directViewCapacities.empty() && state.copyAttemptCount == 0 && state.copiedBytes.empty(),
                    context + "failed compression entered segment transfer");
            requireCleanLocalsAndJniUse(state, exceptionCase.name);
        }
    }

    using TestFunction = void (*)();

    const std::array<std::pair<const char *, TestFunction>, 10> tests = {{
                                                                                 {"JNI_OnLoad packet/failures",
                                                                                  &testOnLoadRegistersExactMethodsAndReturnsJniErrOnFailure},
                                                                                 {"exact live carrier ownership", &testCarrierRequiresExactLiveView},
                                                                                 {"carrier bounds and setup rollback",
                                                                                  &testCarrierAllocationRejectsBoundsAndRollsBackFailedSetup},
                                                                                 {"preexisting Throwable entries", &testEntriesPreservePreexistingThrowable},
                                                                                 {"malformed compression inputs fail before compressor entry",
                                                                                  &testMalformedCompressionInputsFailBeforeCompressorEntry},
                                                                                 {"compress exact transfer", &testCompressTransfersExactBytesAndCompletesWire},
                                                                                 {"second-segment transfer cutoff", &testSecondSegmentFailureStopsTransfer},
                                                                                 {"compress rejection/overflow",
                                                                                  &testCompressorRejectionAndCallbackOverflowDoNotCopy},
                                                                                 {"incoherent close overrides writer OOM status",
                                                                                  &testIncoherentCloseOverridesWriterOutOfMemoryStatus},
                                                                                 {"compressor exception wire precedence",
                                                                                  &testCompressorExceptionPreservesWirePrecedenceWithoutCopying},
                                                                         }};

}

extern "C" int AndroidBitmap_compress(
        const AndroidBitmapInfo *info,
        int32_t dataspace,
        const void *pixels,
        int32_t format,
        int32_t quality,
        void *userContext,
        AndroidBitmap_CompressWriteFunc function
) {
    if (activeCompressorState == nullptr) return ANDROID_BITMAP_RESULT_BAD_PARAMETER;
    FakeJniState &state = *activeCompressorState;
    // Count every entry, even with a mismatched descriptor, so tests can prove JNI validation stopped malformed calls
    // before the compressor.
    ++state.compressorEntryCalls;
    state.compressorDescriptorMatched =
            info != nullptr &&
            info->width == state.expectedWidth &&
            info->height == state.expectedHeight &&
            info->stride == state.expectedStride &&
            info->format == state.expectedFormat &&
            info->flags == state.expectedFlags &&
            dataspace == state.expectedDataspace &&
            pixels == state.expectedPixels &&
            format == state.expectedCompressFormat &&
            quality == state.expectedQuality &&
            userContext != nullptr &&
            function != nullptr;
    if (!state.compressorDescriptorMatched) return ANDROID_BITMAP_RESULT_BAD_PARAMETER;

    if (state.compressorRequestsOversizedWrite) {
        require(function(userContext, state.compressorBytes.data(), state.compressorBytes.size()),
                "pre-OOM prefix was not accepted");
        const std::uint8_t byte = 0;
        state.writerAcceptedAllCompressorWrites = function(
                userContext,
                &byte,
                static_cast<std::size_t>(INT_MAX) + 1U
        );
    } else {
        const std::size_t midpoint = state.compressorBytes.size() / 2;
        const bool firstAccepted = function(userContext, state.compressorBytes.data(), midpoint);
        const bool secondAccepted = function(
                userContext,
                state.compressorBytes.data() + midpoint,
                state.compressorBytes.size() - midpoint
        );
        state.writerAcceptedAllCompressorWrites = firstAccepted && secondAccepted;
    }

    if (state.compressorThrowable != nullptr) state.pendingThrowable = state.compressorThrowable;
    if (state.compressorException != CompressorException::None) {
        state.compressorReachedException = true;
        if (state.compressorException == CompressorException::BadAlloc) throw std::bad_alloc();
        throw std::runtime_error("injected compressor failure");
    }
    if (state.failWriterClose) {
        state.writerToInvalidate = static_cast<screenstream::jpeg::NativeSegmentWriter *>(userContext);
    }
    return state.compressorResult;
}

int main() {
    std::size_t failures = 0;
    for (const auto &test: tests) {
        try {
            test.second();
            std::cout << "PASS: " << test.first << '\n';
        } catch (const std::exception &failure) {
            ++failures;
            std::cerr << "FAIL: " << test.first << ": " << failure.what() << '\n';
        }
    }
    return failures == 0 ? 0 : 1;
}
