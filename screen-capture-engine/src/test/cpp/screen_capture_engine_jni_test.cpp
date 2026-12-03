#include <android/bitmap.h>
#include <android/data_space.h>
#include <jni.h>

#include "native_jpeg_runtime.h"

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
            "io/screenstream/capture/internal/encoding/NativeJpegProcess";
    constexpr const char *kSinkMethodName = "copyNativeSegment";
    constexpr const char *kSinkMethodDescriptor = "(Ljava/nio/ByteBuffer;I)V";
    constexpr std::size_t kResultBlockByteCount = 16;
    constexpr std::size_t kProducedByteCountOffset = 0;
    constexpr std::size_t kWireStatusOffset = 8;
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

        std::string lastFoundClassName;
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
        jthrowable failNextDirectViewWith = nullptr;
        jthrowable failNextWeakRefWith = nullptr;
        jthrowable sinkThrowable = nullptr;
        jthrowable compressorThrowable = nullptr;
        bool compressorRequestsOversizedWrite = false;
        bool failWriterClose = false;
        screenstream::jpeg::NativeSegmentWriter *writerToInvalidate = nullptr;
        bool invalidatedFrozenSegment = false;
        bool forbiddenCallWhilePending = false;
        std::size_t copyCalls = 0;
        std::size_t failCopyCall = 0;
        std::size_t directViewCalls = 0;
        std::size_t liveWeakReferences = 0;

        std::vector<std::uint8_t> compressorBytes = {0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77};
        std::int32_t compressorResult = ANDROID_BITMAP_RESULT_SUCCESS;
        CompressorException compressorException = CompressorException::None;
        bool compressorDescriptorMatched = false;
        bool compressorWriteSucceeded = false;
        bool compressorReachedException = false;
        std::size_t compressorEntryCalls = 0;

        const void *expectedPixels = nullptr;
        std::uint32_t expectedWidth = 2;
        std::uint32_t expectedHeight = 2;
        std::uint32_t expectedStride = 8;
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
        state.forbiddenCallWhilePending = true;
        return true;
    }

    jclass fakeFindClass(JNIEnv *environment, const char *name) {
        FakeJniState &state = stateOf(environment);
        if (rejectForbiddenPendingCall(state)) return nullptr;
        state.lastFoundClassName = name == nullptr ? "" : name;
        if (state.failFacadeLookup && state.lastFoundClassName == kFacadeClassName) {
            state.pendingThrowable = state.failureThrowable;
            return nullptr;
        }
        return state.makeReference(
                ReferenceKind::Class,
                true,
                nullptr,
                -1,
                state.lastFoundClassName
        );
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
            state.forbiddenCallWhilePending = true;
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
        if (rejectForbiddenPendingCall(state) || state.findReference(clazz) == nullptr) return nullptr;
        state.lastMethodName = name == nullptr ? "" : name;
        state.lastMethodDescriptor = descriptor == nullptr ? "" : descriptor;
        if (state.lastMethodName != kSinkMethodName || state.lastMethodDescriptor != kSinkMethodDescriptor) {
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
            state.forbiddenCallWhilePending = true;
            return;
        }
        ++state.copyCalls;
        if (state.copyCalls == state.failCopyCall) {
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
        if (rejectForbiddenPendingCall(state) || state.findReference(clazz) == nullptr ||
            methods == nullptr || methodCount <= 0) {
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
            // The first check after the compressor returns follows freeze. Leave the chain linked for real cleanup.
            auto *segment = writer->firstSegment();
            if (writer->fault() == screenstream::jpeg::WriterFault::NativeOutOfMemory &&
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
        ++state.directViewCalls;
        if (state.failNextDirectViewWith != nullptr) {
            state.pendingThrowable = state.failNextDirectViewWith;
            state.failNextDirectViewWith = nullptr;
            return nullptr;
        }
        if (address == nullptr || capacity <= 0) return nullptr;
        return state.makeReference(ReferenceKind::Buffer, true, address, capacity);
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
            state.forbiddenCallWhilePending = true;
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

    std::int64_t readWord(const std::array<std::uint8_t, kResultBlockByteCount> &block, std::size_t offset) {
        std::int64_t result = 0;
        std::memcpy(&result, block.data() + offset, sizeof(result));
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

    struct NativePacket final {
        AllocateFunction allocate = nullptr;
        FreeFunction free = nullptr;
        CapabilityFunction hasCompressor = nullptr;
        CompressFunction compress = nullptr;
    };

    NativePacket loadPacket(Harness &harness) {
        require(JNI_OnLoad(&harness.vm.interface, nullptr) == JNI_VERSION_1_6, "JNI_OnLoad failed");
        require(harness.state.registeredMethods.size() == 4, "registered packet size mismatch");
        NativePacket result{};
        result.allocate = reinterpret_cast<AllocateFunction>(harness.state.registeredMethods[0].function);
        result.free = reinterpret_cast<FreeFunction>(harness.state.registeredMethods[1].function);
        result.hasCompressor = reinterpret_cast<CapabilityFunction>(harness.state.registeredMethods[2].function);
        result.compress = reinterpret_cast<CompressFunction>(harness.state.registeredMethods[3].function);
        require(result.allocate != nullptr && result.free != nullptr &&
                result.hasCompressor != nullptr && result.compress != nullptr,
                "registered packet contained a null entry");
        return result;
    }

    struct CompressionFixture final {
        Harness harness;
        NativePacket packet;
        std::vector<std::uint8_t> pixels = std::vector<std::uint8_t>(16, 0x7a);
        std::array<std::uint8_t, kResultBlockByteCount> resultBlock{};
        FakeReference *carrierReference = nullptr;
        jobject carrier = nullptr;
        jobject sink = nullptr;
        jobject result = nullptr;

        explicit CompressionFixture(jlong resultCapacity = static_cast<jlong>(kResultBlockByteCount)) :
                packet(loadPacket(harness)) {
            resultBlock.fill(0xff);
            carrierReference = harness.state.makeReference(
                    ReferenceKind::Buffer,
                    false,
                    pixels.data(),
                    static_cast<jlong>(pixels.size())
            );
            carrier = carrierReference;
            sink = harness.makeSink();
            result = harness.makeBuffer(resultBlock.data(), resultCapacity);
            harness.state.expectedPixels = pixels.data();
        }

        void invoke(jint quality = 80) {
            ActiveCompressorState active(harness.state);
            packet.compress(
                    &harness.environment.interface,
                    nullptr,
                    carrier,
                    static_cast<jlong>(pixels.size()),
                    2,
                    2,
                    8,
                    ANDROID_BITMAP_FORMAT_RGBA_8888,
                    ANDROID_BITMAP_FLAGS_ALPHA_OPAQUE,
                    ADATASPACE_SRGB,
                    ANDROID_BITMAP_COMPRESS_FORMAT_JPEG,
                    quality,
                    sink,
                    result
            );
        }

        [[nodiscard]] std::int64_t producedByteCount() const {
            return readWord(resultBlock, kProducedByteCountOffset);
        }

        [[nodiscard]] std::int64_t status() const {
            return readWord(resultBlock, kWireStatusOffset);
        }
    };

    void requireCleanLocalsAndJniUse(const FakeJniState &state, const std::string &context) {
        require(state.liveLocalReferenceCount() == 0, context + ": live call-local reference remained");
        require(!state.forbiddenCallWhilePending, context + ": invalid JNI use was observed");
    }

    // Verification: ENC-04
    void testOnLoadRegistersFrozenPacketAndFailuresReturnJniErr() {
        require(JNI_OnLoad(nullptr, nullptr) == JNI_ERR, "null VM was accepted");
        {
            Harness harness;
            const NativePacket packet = loadPacket(harness);
            (void) packet;
            require(harness.state.requestedJniVersion == JNI_VERSION_1_6, "JNI version mismatch");
            require(harness.state.lastFoundClassName == kFacadeClassName, "facade class mismatch");
            const std::array<std::pair<const char *, const char *>, 4> expected = {{
                                                                                           {"nativeAllocateCarrier", "(J)Ljava/nio/ByteBuffer;"},
                                                                                           {"nativeFreeCarrier", "(Ljava/nio/ByteBuffer;)V"},
                                                                                           {"nativeHasWeakCompressor", "()Z"},
                                                                                           {
                                                                                                   "nativeCompress",
                                                                                                   "(Ljava/nio/ByteBuffer;JIIIIJIIILio/screenstream/capture/internal/"
                                                                                                   "encoding/NativeSegmentSink;Ljava/nio/ByteBuffer;)V"
                                                                                           },
                                                                                   }};
            for (std::size_t index = 0; index < expected.size(); ++index) {
                require(harness.state.registeredMethods[index].name == expected[index].first,
                        "registered method name/order mismatch");
                require(harness.state.registeredMethods[index].descriptor == expected[index].second,
                        "registered method descriptor/order mismatch");
                require(harness.state.registeredMethods[index].function != nullptr,
                        "registered method function was null");
            }
            requireCleanLocalsAndJniUse(harness.state, "successful registration");
        }
        {
            Harness harness;
            harness.state.getEnvResult = JNI_EVERSION;
            require(JNI_OnLoad(&harness.vm.interface, nullptr) == JNI_ERR, "GetEnv failure was accepted");
            require(harness.state.requestedJniVersion == JNI_VERSION_1_6, "failed GetEnv version mismatch");
            requireCleanLocalsAndJniUse(harness.state, "GetEnv failure");
        }
        {
            Harness harness;
            harness.state.getEnvReturnsNull = true;
            require(JNI_OnLoad(&harness.vm.interface, nullptr) == JNI_ERR, "null environment was accepted");
            requireCleanLocalsAndJniUse(harness.state, "null environment");
        }
        {
            Harness harness;
            const jthrowable original = harness.state.makeThrowable("java/lang/NoClassDefFoundError");
            harness.state.failureThrowable = original;
            harness.state.failFacadeLookup = true;
            require(JNI_OnLoad(&harness.vm.interface, nullptr) == JNI_ERR, "class lookup failure was accepted");
            require(sameReference(harness.state.pendingThrowable, original),
                    "class lookup Throwable was replaced or cleared");
            requireCleanLocalsAndJniUse(harness.state, "class lookup failure");
        }
        {
            Harness harness;
            const jthrowable original = harness.state.makeThrowable("java/lang/NoSuchMethodError");
            harness.state.failureThrowable = original;
            harness.state.registerResult = JNI_ERR;
            require(JNI_OnLoad(&harness.vm.interface, nullptr) == JNI_ERR, "registration failure was accepted");
            require(sameReference(harness.state.pendingThrowable, original),
                    "registration Throwable was replaced or cleared");
            requireCleanLocalsAndJniUse(harness.state, "registration failure");
        }
    }

    // Verification: ENC-04
    void testCarrierCapabilityAndPreexistingThrowableEntries() {
        Harness harness;
        const NativePacket packet = loadPacket(harness);
        JNIEnv *environment = &harness.environment.interface;

        require(packet.hasCompressor(environment, nullptr) == JNI_TRUE,
                "linked host compressor capability was not visible");
        jobject carrier = packet.allocate(environment, nullptr, 64);
        require(carrier != nullptr && harness.state.pendingThrowable == nullptr,
                "positive native carrier allocation failed");
        FakeReference *carrierReference = harness.state.findReference(carrier);
        require(carrierReference != nullptr && carrierReference->kind == ReferenceKind::Buffer &&
                carrierReference->address != nullptr && carrierReference->capacity == 64,
                "native carrier was not the exact positive direct range");
        require(harness.state.liveWeakReferences == 1, "carrier identity was not retained");
        jobject alias = harness.makeBuffer(carrierReference->address, carrierReference->capacity);
        packet.free(environment, nullptr, alias);
        require(harness.state.pendingThrowable != nullptr &&
                harness.state.thrownClassName == "java/lang/IllegalArgumentException" &&
                harness.state.liveWeakReferences == 1,
                "a different direct view consumed the carrier owner");
        harness.state.pendingThrowable = nullptr;
        packet.free(environment, nullptr, carrier);
        require(harness.state.pendingThrowable == nullptr && harness.state.liveWeakReferences == 0,
                "free did not consume the exact carrier owner");
        packet.free(environment, nullptr, carrier);
        require(harness.state.pendingThrowable != nullptr &&
                harness.state.thrownClassName == "java/lang/IllegalArgumentException",
                "free accepted an already released carrier");
        harness.state.pendingThrowable = nullptr;
        environment->DeleteLocalRef(carrier);
        requireCleanLocalsAndJniUse(harness.state, "carrier lifecycle");

        const std::size_t directViewCalls = harness.state.directViewCalls;
        for (const jlong invalidSize: {jlong{0}, static_cast<jlong>(INT_MAX) + 1}) {
            require(packet.allocate(environment, nullptr, invalidSize) == nullptr, "invalid carrier size was accepted");
            require(harness.state.pendingThrowable != nullptr &&
                    harness.state.thrownClassName == "java/lang/IllegalArgumentException" &&
                    harness.state.directViewCalls == directViewCalls,
                    "invalid carrier size was not rejected before direct-view creation");
            harness.state.pendingThrowable = nullptr;
            requireCleanLocalsAndJniUse(harness.state, "invalid carrier size");
        }

        const jthrowable directViewThrowable = harness.state.makeThrowable("java/lang/OutOfMemoryError");
        harness.state.failNextDirectViewWith = directViewThrowable;
        require(packet.allocate(environment, nullptr, 48) == nullptr,
                "failed carrier direct view returned a buffer");
        require(sameReference(harness.state.pendingThrowable, directViewThrowable),
                "carrier direct-view Throwable was replaced or cleared");
        harness.state.pendingThrowable = nullptr;
        requireCleanLocalsAndJniUse(harness.state, "carrier direct-view failure");

        const jthrowable ownerThrowable = harness.state.makeThrowable("java/lang/OutOfMemoryError");
        harness.state.failNextWeakRefWith = ownerThrowable;
        require(packet.allocate(environment, nullptr, 48) == nullptr &&
                sameReference(harness.state.pendingThrowable, ownerThrowable) &&
                harness.state.liveWeakReferences == 0,
                "carrier owner registration did not preserve its Throwable and roll back");
        harness.state.pendingThrowable = nullptr;
        requireCleanLocalsAndJniUse(harness.state, "carrier owner registration failure");

        jobject pendingCarrier = packet.allocate(environment, nullptr, 32);
        require(pendingCarrier != nullptr, "pending-entry cleanup carrier allocation failed");
        std::vector<std::uint8_t> pixels(16, 0x31);
        std::array<std::uint8_t, kResultBlockByteCount> resultBlock{};
        resultBlock.fill(0xff);
        jobject input = harness.makeBuffer(pixels.data(), static_cast<jlong>(pixels.size()));
        jobject sink = harness.makeSink();
        jobject result = harness.makeBuffer(resultBlock.data(), static_cast<jlong>(resultBlock.size()));
        const jthrowable original = harness.state.makeThrowable("java/lang/RuntimeException");
        harness.state.pendingThrowable = original;

        require(packet.allocate(environment, nullptr, 16) == nullptr,
                "allocation replaced a preexisting Throwable");
        require(packet.hasCompressor(environment, nullptr) == JNI_FALSE,
                "capability ignored a preexisting Throwable");
        {
            ActiveCompressorState active(harness.state);
            packet.compress(
                    environment,
                    nullptr,
                    input,
                    16,
                    2,
                    2,
                    8,
                    ANDROID_BITMAP_FORMAT_RGBA_8888,
                    ANDROID_BITMAP_FLAGS_ALPHA_OPAQUE,
                    ADATASPACE_SRGB,
                    ANDROID_BITMAP_COMPRESS_FORMAT_JPEG,
                    80,
                    sink,
                    result
            );
        }
        packet.free(environment, nullptr, pendingCarrier);
        require(sameReference(harness.state.pendingThrowable, original),
                "preexisting Throwable was replaced or cleared");
        require(readWord(resultBlock, kProducedByteCountOffset) == kPendingWord &&
                readWord(resultBlock, kWireStatusOffset) == kPendingWord,
                "preexisting Throwable was converted to a wire result");
        require(harness.state.copiedBytes.empty(), "preexisting Throwable published sink bytes");
        require(!harness.state.forbiddenCallWhilePending, "entry used forbidden JNI while Throwable was pending");

        harness.state.pendingThrowable = nullptr;
        packet.free(environment, nullptr, pendingCarrier);
        environment->DeleteLocalRef(pendingCarrier);
        requireCleanLocalsAndJniUse(harness.state, "preexisting Throwable entries");
    }

    // Verification: ENC-04
    void testCompressMalformedInputsDoNotPublish() {
        {
            CompressionFixture fixture(15);
            fixture.invoke();
            require(fixture.producedByteCount() == kPendingWord && fixture.status() == kPendingWord,
                    "wrong-sized result block was mutated");
            require(fixture.harness.state.compressorEntryCalls == 0,
                    "wrong-sized result block reached the compressor");
            require(fixture.harness.state.copiedBytes.empty(), "wrong-sized result block published bytes");
            requireCleanLocalsAndJniUse(fixture.harness.state, "wrong-sized result block");
        }
        {
            CompressionFixture fixture;
            fixture.invoke(101);
            require(fixture.producedByteCount() == 0 && fixture.status() == kInternalFailureStatus,
                    "invalid descriptor did not return internal wire failure");
            require(fixture.harness.state.compressorEntryCalls == 0,
                    "invalid descriptor reached the compressor");
            require(fixture.harness.state.copiedBytes.empty(), "invalid descriptor published bytes");
            requireCleanLocalsAndJniUse(fixture.harness.state, "invalid descriptor");
        }
        {
            CompressionFixture fixture;
            fixture.carrierReference->capacity -= 1;
            fixture.invoke();
            require(fixture.producedByteCount() == 0 && fixture.status() == kInternalFailureStatus,
                    "carrier capacity mismatch did not return internal wire failure");
            require(fixture.harness.state.compressorEntryCalls == 0,
                    "carrier capacity mismatch reached the compressor");
            require(fixture.harness.state.copiedBytes.empty(), "carrier capacity mismatch published bytes");
            requireCleanLocalsAndJniUse(fixture.harness.state, "carrier capacity mismatch");
        }
    }

    // Verification: ENC-04
    void testCompressTransfersExactBytesAndCompletesWire() {
        CompressionFixture fixture;
        fixture.harness.state.compressorBytes.resize(
                2 * screenstream::jpeg::kNativeSegmentPayloadCapacity + 17
        );
        for (std::size_t index = 0; index < fixture.harness.state.compressorBytes.size(); ++index) {
            fixture.harness.state.compressorBytes[index] = static_cast<std::uint8_t>(index * 31U + 7U);
        }
        const std::vector<std::uint8_t> expected = fixture.harness.state.compressorBytes;
        fixture.invoke();

        require(fixture.harness.state.compressorDescriptorMatched,
                "owner entry changed the maintained compressor descriptor");
        require(fixture.harness.state.compressorEntryCalls == 1,
                "valid compression did not enter the compressor exactly once");
        require(fixture.harness.state.compressorWriteSucceeded, "fake compressor output was rejected");
        require(fixture.harness.state.copiedBytes == expected, "sink bytes were not exact FIFO output");
        require(fixture.harness.state.copyCalls == 3 &&
                fixture.harness.state.copiedSegmentByteCounts == std::vector<std::size_t>({
                                                                                                  screenstream::jpeg::kNativeSegmentPayloadCapacity,
                                                                                                  screenstream::jpeg::kNativeSegmentPayloadCapacity,
                                                                                                  17,
                                                                                          }),
                "successful transfer did not copy the exact three-segment FIFO");
        require(fixture.producedByteCount() == static_cast<std::int64_t>(expected.size()),
                "produced byte count mismatch");
        require(fixture.status() == kCompleteStatus, "successful transfer did not complete the wire");
        require(fixture.harness.state.pendingThrowable == nullptr, "successful transfer left a Throwable");
        require(fixture.harness.state.lastMethodName == kSinkMethodName &&
                fixture.harness.state.lastMethodDescriptor == kSinkMethodDescriptor,
                "sink boundary descriptor mismatch");
        requireCleanLocalsAndJniUse(fixture.harness.state, "successful compression");
    }

    // Verification: ENC-04
    void testSecondCopyFailureStopsTransferAndPreservesThrowable() {
        CompressionFixture fixture;
        fixture.harness.state.compressorBytes.resize(
                2 * screenstream::jpeg::kNativeSegmentPayloadCapacity + 17
        );
        for (std::size_t index = 0; index < fixture.harness.state.compressorBytes.size(); ++index) {
            fixture.harness.state.compressorBytes[index] = static_cast<std::uint8_t>(index * 17U + 3U);
        }
        const jthrowable original = fixture.harness.state.makeThrowable("java/lang/RuntimeException");
        fixture.harness.state.sinkThrowable = original;
        fixture.harness.state.failCopyCall = 2;

        fixture.invoke();

        require(sameReference(fixture.harness.state.pendingThrowable, original),
                "second-copy Throwable was replaced or cleared");
        require(fixture.status() == kJavaThrowableStatus,
                "second-copy Throwable did not use JavaThrowable wire status");
        require(fixture.producedByteCount() ==
                static_cast<std::int64_t>(fixture.harness.state.compressorBytes.size()),
                "second-copy failure changed produced-byte evidence");
        require(fixture.harness.state.copyCalls == 2,
                "transfer continued after the second copy failed");
        require(fixture.harness.state.copiedSegmentByteCounts == std::vector<std::size_t>({
                                                                                                  screenstream::jpeg::kNativeSegmentPayloadCapacity,
                                                                                          }), "second-copy failure copied more than the first segment");
        require(fixture.harness.state.copiedBytes == std::vector<std::uint8_t>(
                fixture.harness.state.compressorBytes.begin(),
                fixture.harness.state.compressorBytes.begin() +
                static_cast<std::ptrdiff_t>(screenstream::jpeg::kNativeSegmentPayloadCapacity)
        ), "second-copy failure changed the first copied segment");
        requireCleanLocalsAndJniUse(fixture.harness.state, "second-copy failure");
    }

    // Verification: ENC-04
    void testCompressorRejectionAndCallbackOverflowDoNotCopy() {
        {
            CompressionFixture fixture;
            fixture.harness.state.compressorResult = ANDROID_BITMAP_RESULT_ALLOCATION_FAILED;
            fixture.invoke();

            require(fixture.harness.state.compressorWriteSucceeded,
                    "clean rejecting compressor did not write its partial bytes");
            require(fixture.producedByteCount() ==
                    static_cast<std::int64_t>(fixture.harness.state.compressorBytes.size()) &&
                    fixture.status() == kSafeCompressorRejectionStatus,
                    "clean compressor rejection did not preserve status and byte evidence");
            require(fixture.harness.state.copyCalls == 0 &&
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

            require(!fixture.harness.state.compressorWriteSucceeded,
                    "oversized compressor callback was accepted");
            require(fixture.producedByteCount() == 0 && fixture.status() == kNativeOutOfMemoryStatus,
                    "oversized callback did not fail before accepting bytes");
            require(fixture.harness.state.copyCalls == 0 &&
                    fixture.harness.state.copiedBytes.empty(),
                    "oversized callback copied a native segment");
            require(fixture.harness.state.pendingThrowable == nullptr,
                    "oversized callback left a Throwable");
            requireCleanLocalsAndJniUse(fixture.harness.state, "oversized callback");
        }
        for (const bool failClose: {false, true}) {
            CompressionFixture fixture;
            FakeJniState &state = fixture.harness.state;
            const std::string context = failClose ? "failed close after writer OOM" : "clean close after writer OOM";
            state.compressorRequestsOversizedWrite = true;
            state.compressorResult = ANDROID_BITMAP_RESULT_ALLOCATION_FAILED;
            state.failWriterClose = failClose;
            fixture.invoke();

            require(!state.compressorWriteSucceeded, context + ": oversized compressor callback was accepted");
            require(state.invalidatedFrozenSegment == failClose, context + ": close fault injection did not match setup");
            require(fixture.producedByteCount() == 7, context + ": wire did not preserve the seven-byte prefix");
            const auto expectedStatus = failClose ? kInternalFailureStatus : kNativeOutOfMemoryStatus;
            require(fixture.status() == expectedStatus,
                    context + ": unexpected final wire status " + std::to_string(fixture.status()));
            require(state.directViewCalls == 0 && state.copyCalls == 0 && state.copiedBytes.empty(),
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
            bool writerOutOfMemory;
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
            state.compressorRequestsOversizedWrite = exceptionCase.writerOutOfMemory;
            state.compressorException = exceptionCase.compressorException;
            state.compressorThrowable = original;
            fixture.invoke();

            require(state.compressorReachedException, context + "compressor did not reach the arranged throw");
            require(fixture.status() == exceptionCase.expectedStatus, context + "unexpected final wire status");
            require(fixture.producedByteCount() == static_cast<std::int64_t>(state.compressorBytes.size()),
                    context + "wire did not preserve accepted bytes");
            require(state.compressorWriteSucceeded == !exceptionCase.writerOutOfMemory,
                    context + "writer callback did not return the arranged outcome");
            require(sameReference(state.pendingThrowable, original), context + "pending Throwable identity changed");
            require(state.directViewCalls == 0 && state.copyCalls == 0 && state.copiedBytes.empty(),
                    context + "failed compression entered segment transfer");
            requireCleanLocalsAndJniUse(state, exceptionCase.name);
        }
    }

    using TestFunction = void (*)();

    const std::array<std::pair<const char *, TestFunction>, 7> tests = {{
                                                                                {"JNI_OnLoad packet/failures",
                                                                                 &testOnLoadRegistersFrozenPacketAndFailuresReturnJniErr},
                                                                                {"carrier/capability/pending entries",
                                                                                 &testCarrierCapabilityAndPreexistingThrowableEntries},
                                                                                {"compress malformed inputs", &testCompressMalformedInputsDoNotPublish},
                                                                                {"compress exact transfer", &testCompressTransfersExactBytesAndCompletesWire},
                                                                                {"second-copy Throwable cleanup",
                                                                                 &testSecondCopyFailureStopsTransferAndPreservesThrowable},
                                                                                {"compress rejection/overflow",
                                                                                 &testCompressorRejectionAndCallbackOverflowDoNotCopy},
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
        state.compressorWriteSucceeded = function(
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
        state.compressorWriteSucceeded = firstAccepted && secondAccepted;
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
