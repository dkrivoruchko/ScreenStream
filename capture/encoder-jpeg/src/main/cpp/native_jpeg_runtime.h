#ifndef SCREENSTREAM_JPEG_NATIVE_JPEG_RUNTIME_H_
#define SCREENSTREAM_JPEG_NATIVE_JPEG_RUNTIME_H_

#include <android/bitmap.h>

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <mutex>

namespace screenstream::jpeg {

    using SegmentAllocateFunction = void *(*)(std::size_t);
    using SegmentFreeFunction = void (*)(void *) noexcept;

    inline constexpr std::size_t kSegmentCapacityBytes = 65'536;

    enum class WriterFault : std::int32_t {
        None = 0,
        ResourceExhausted = 1,
        InternalFailure = 2,
    };

    struct NativeSegment final {
        std::int32_t byteCount = 0;

        std::uint8_t *payload() noexcept {
            return payload_;
        }

        [[nodiscard]] const std::uint8_t *payload() const noexcept {
            return payload_;
        }

    private:
        NativeSegment *next_ = nullptr;
        std::uint8_t payload_[kSegmentCapacityBytes];

        friend class NativeSegmentWriter;
    };

    // The writer serializes appends and retains the first fault. After freezing the chain, the caller
    // must serialize draining and close. The lock does not protect a pointer returned by firstSegment
    // once the call returns. The pointer remains valid until freeFirstSegment or close frees the segment.
    class NativeSegmentWriter final {
    public:
        NativeSegmentWriter() noexcept = default;

        NativeSegmentWriter(SegmentAllocateFunction allocateFunction, SegmentFreeFunction freeFunction) noexcept;

        ~NativeSegmentWriter() noexcept;

        NativeSegmentWriter(const NativeSegmentWriter &) = delete;

        NativeSegmentWriter &operator=(const NativeSegmentWriter &) = delete;

        static bool write(void *context, const void *data, std::size_t byteCount) noexcept;

        void recordInternalFailure() noexcept;

        bool freezeAfterCompression() noexcept;

        NativeSegment *firstSegment() const noexcept;

        bool freeFirstSegment(NativeSegment *expectedFirst) noexcept;

        bool close() noexcept;

        WriterFault fault() const noexcept;

        std::int64_t producedByteCount() const noexcept;

        bool isClosed() const noexcept;

    private:
        enum class Lifecycle {
            Open,
            Frozen,
            Closed,
        };

        bool append(const void *data, std::size_t byteCount) noexcept;

        void recordResourceExhaustion() noexcept;

        [[nodiscard]] bool validateRemainingChainLocked() const noexcept;

        [[nodiscard]] bool validateUndrainedChainLocked() const noexcept;

        [[nodiscard]] bool freeChainLocked() noexcept;

        static void defaultFree(void *allocation) noexcept;

        mutable std::mutex mutex_;
        std::atomic<std::int32_t> fault_{static_cast<std::int32_t>(WriterFault::None)};
        NativeSegment *head_ = nullptr;
        NativeSegment *tail_ = nullptr;
        std::size_t segmentCount_ = 0;
        std::int64_t producedByteCount_ = 0;
        Lifecycle lifecycle_ = Lifecycle::Open;
        SegmentAllocateFunction allocateFunction_ = &std::malloc;
        SegmentFreeFunction freeFunction_ = &NativeSegmentWriter::defaultFree;
    };

    // Keep these negative results in sync with NativeJpegCompressor. Positive values count JPEG bytes.
    // Never forward raw AndroidBitmap result codes. The same numbers have different meanings here.
    inline constexpr std::int32_t kSafeCompressorRejection = -1;
    inline constexpr std::int32_t kResourceExhausted = -2;
    inline constexpr std::int32_t kInternalFailure = -3;

    struct CompressionInput final {
        AndroidBitmapInfo bitmapInfo{};
        std::int32_t quality = 0;
        const void *pixels = nullptr;
    };

    using WriteCallback = bool (*)(void *, const void *, std::size_t);
    using CompressorFunction = int32_t (*)(
            const AndroidBitmapInfo *,
            int32_t,
            const void *,
            int32_t,
            int32_t,
            void *,
            WriteCallback
    );

    // A positive count describes the frozen chain. JNI must copy every byte before reporting success
    // and close the writer on every path.
    [[nodiscard]] std::int32_t compressFrame(
            const CompressionInput &input,
            CompressorFunction compressor,
            NativeSegmentWriter &writer
    ) noexcept;

}

#endif
