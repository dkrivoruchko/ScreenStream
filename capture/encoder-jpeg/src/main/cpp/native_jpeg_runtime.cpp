#include "native_jpeg_runtime.h"

#include <android/data_space.h>

#include <climits>
#include <cstdlib>
#include <cstring>
#include <new>

namespace screenstream::jpeg {

    void NativeSegmentWriter::defaultFree(void *allocation) noexcept {
        std::free(allocation);
    }

    NativeSegmentWriter::NativeSegmentWriter(
            SegmentAllocateFunction allocateFunction,
            SegmentFreeFunction freeFunction
    ) noexcept:
            allocateFunction_(allocateFunction == nullptr ? &std::malloc : allocateFunction),
            freeFunction_(freeFunction == nullptr ? &NativeSegmentWriter::defaultFree : freeFunction) {
        if (allocateFunction == nullptr || freeFunction == nullptr) recordInternalFailure();
    }

    NativeSegmentWriter::~NativeSegmentWriter() noexcept {
        close();
    }

    bool NativeSegmentWriter::write(void *context, const void *data, std::size_t byteCount) noexcept {
        if (context == nullptr) return false;
        return static_cast<NativeSegmentWriter *>(context)->append(data, byteCount);
    }

    bool NativeSegmentWriter::append(const void *data, std::size_t byteCount) noexcept {
        NativeSegment *preparedHead = nullptr;
        const auto freePreparedSegments = [this, &preparedHead]() noexcept {
            while (preparedHead != nullptr) {
                NativeSegment *next = preparedHead->next_;
                freeFunction_(preparedHead);
                preparedHead = next;
            }
        };

        try {
            std::lock_guard<std::mutex> lock(mutex_);
            if (byteCount == 0) return true;
            if (fault() != WriterFault::None) return false;
            if (lifecycle_ != Lifecycle::Open) {
                recordInternalFailure();
                return false;
            }
            if (data == nullptr) {
                recordInternalFailure();
                return false;
            }
            if (byteCount > static_cast<std::size_t>(INT_MAX) ||
                producedByteCount_ > static_cast<std::int64_t>(INT_MAX) - static_cast<std::int64_t>(byteCount)) {
                recordResourceExhaustion();
                return false;
            }

            std::size_t freeTailBytes = 0;
            if (tail_ != nullptr) {
                if (tail_->byteCount <= 0 ||
                    tail_->byteCount > static_cast<std::int32_t>(kSegmentCapacityBytes)) {
                    recordInternalFailure();
                    return false;
                }
                freeTailBytes = kSegmentCapacityBytes -
                                static_cast<std::size_t>(tail_->byteCount);
            }

            // Reserve the entire write before changing the tail so allocation failure preserves all accepted bytes.
            const std::size_t bytesForNewSegments = byteCount > freeTailBytes ? byteCount - freeTailBytes : 0;
            const std::size_t requiredNewSegmentCount = bytesForNewSegments == 0 ? 0 : 1 + ((bytesForNewSegments - 1) / kSegmentCapacityBytes);
            NativeSegment *preparedTail = nullptr;
            for (std::size_t index = 0; index < requiredNewSegmentCount; ++index) {
                void *allocation = allocateFunction_(sizeof(NativeSegment));
                if (allocation == nullptr) {
                    recordResourceExhaustion();
                    freePreparedSegments();
                    return false;
                }
                // Default initialization sets the metadata without zeroing the payload.
                auto *segment = ::new(allocation) NativeSegment;
                if (preparedTail == nullptr) {
                    preparedHead = segment;
                } else {
                    preparedTail->next_ = segment;
                }
                preparedTail = segment;
            }

            const auto *source = static_cast<const std::uint8_t *>(data);
            std::size_t remainingBytes = byteCount;
            if (freeTailBytes > 0) {
                const std::size_t bytesToCopy = remainingBytes < freeTailBytes ? remainingBytes : freeTailBytes;
                std::memcpy(
                        tail_->payload() + static_cast<std::size_t>(tail_->byteCount),
                        source,
                        bytesToCopy
                );
                tail_->byteCount += static_cast<std::int32_t>(bytesToCopy);
                source += bytesToCopy;
                remainingBytes -= bytesToCopy;
            }
            for (NativeSegment *segment = preparedHead; segment != nullptr; segment = segment->next_) {
                const std::size_t bytesToCopy = remainingBytes < kSegmentCapacityBytes ? remainingBytes : kSegmentCapacityBytes;
                std::memcpy(segment->payload(), source, bytesToCopy);
                segment->byteCount = static_cast<std::int32_t>(bytesToCopy);
                source += bytesToCopy;
                remainingBytes -= bytesToCopy;
            }

            if (preparedHead != nullptr) {
                if (tail_ == nullptr) {
                    head_ = preparedHead;
                } else {
                    tail_->next_ = preparedHead;
                }
                tail_ = preparedTail;
                segmentCount_ += requiredNewSegmentCount;
                preparedHead = nullptr;
            }
            producedByteCount_ += static_cast<std::int64_t>(byteCount);
            return true;
        } catch (const std::bad_alloc &) {
            recordResourceExhaustion();
            freePreparedSegments();
            return false;
        } catch (...) {
            recordInternalFailure();
            freePreparedSegments();
            return false;
        }
    }

    void NativeSegmentWriter::recordResourceExhaustion() noexcept {
        auto expected = static_cast<std::int32_t>(WriterFault::None);
        fault_.compare_exchange_strong(
                expected,
                static_cast<std::int32_t>(WriterFault::ResourceExhausted),
                std::memory_order_relaxed
        );
    }

    void NativeSegmentWriter::recordInternalFailure() noexcept {
        auto expected = static_cast<std::int32_t>(WriterFault::None);
        fault_.compare_exchange_strong(
                expected,
                static_cast<std::int32_t>(WriterFault::InternalFailure),
                std::memory_order_relaxed
        );
    }

    bool NativeSegmentWriter::validateRemainingChainLocked() const noexcept {
        if (segmentCount_ == 0) {
            return head_ == nullptr && tail_ == nullptr;
        }
        if (head_ == nullptr || tail_ == nullptr) return false;

        NativeSegment *segment = head_;
        for (std::size_t index = 0; index < segmentCount_; ++index) {
            if (segment == nullptr || segment->byteCount <= 0 ||
                segment->byteCount > static_cast<std::int32_t>(kSegmentCapacityBytes)) {
                return false;
            }
            if (index + 1 < segmentCount_ &&
                segment->byteCount != static_cast<std::int32_t>(kSegmentCapacityBytes)) {
                return false;
            }
            if (index + 1 == segmentCount_) {
                return segment == tail_ && segment->next_ == nullptr;
            }
            segment = segment->next_;
        }
        return false;
    }

    bool NativeSegmentWriter::validateUndrainedChainLocked() const noexcept {
        if (producedByteCount_ == 0) return segmentCount_ == 0 && validateRemainingChainLocked();
        if (producedByteCount_ < 0 || producedByteCount_ > INT_MAX) return false;

        const auto producedBytes = static_cast<std::size_t>(producedByteCount_);
        const std::size_t expectedSegmentCount = 1 + ((producedBytes - 1) / kSegmentCapacityBytes);
        if (segmentCount_ != expectedSegmentCount || !validateRemainingChainLocked()) return false;

        // Every non-tail segment is full. An exact multiple ends in a full tail.
        const std::size_t expectedTailBytes = 1 + (producedBytes - 1) % kSegmentCapacityBytes;
        return tail_->byteCount == static_cast<std::int32_t>(expectedTailBytes);
    }

    bool NativeSegmentWriter::freezeAfterCompression() noexcept {
        try {
            std::lock_guard<std::mutex> lock(mutex_);
            if (lifecycle_ != Lifecycle::Open) {
                recordInternalFailure();
                return false;
            }
            lifecycle_ = Lifecycle::Frozen;
            if (!validateUndrainedChainLocked()) {
                recordInternalFailure();
                return false;
            }
            return true;
        } catch (...) {
            recordInternalFailure();
            return false;
        }
    }

    NativeSegment *NativeSegmentWriter::firstSegment() const noexcept {
        try {
            std::lock_guard<std::mutex> lock(mutex_);
            return lifecycle_ == Lifecycle::Frozen ? head_ : nullptr;
        } catch (...) {
            const_cast<NativeSegmentWriter *>(this)->recordInternalFailure();
            return nullptr;
        }
    }

    bool NativeSegmentWriter::freeFirstSegment(NativeSegment *expectedFirst) noexcept {
        try {
            std::lock_guard<std::mutex> lock(mutex_);
            if (lifecycle_ != Lifecycle::Frozen || expectedFirst == nullptr || head_ != expectedFirst ||
                segmentCount_ == 0 ||
                expectedFirst->byteCount <= 0 ||
                expectedFirst->byteCount > static_cast<std::int32_t>(kSegmentCapacityBytes) ||
                ((expectedFirst->next_ == nullptr) != (tail_ == expectedFirst))) {
                recordInternalFailure();
                return false;
            }
            head_ = expectedFirst->next_;
            --segmentCount_;
            if (head_ == nullptr) {
                tail_ = nullptr;
            }
            freeFunction_(expectedFirst);
            return true;
        } catch (...) {
            recordInternalFailure();
            return false;
        }
    }

    bool NativeSegmentWriter::freeChainLocked() noexcept {
        const bool chainWasValid = validateRemainingChainLocked();
        if (!chainWasValid) recordInternalFailure();

        NativeSegment *segment = head_;
        head_ = nullptr;
        tail_ = nullptr;
        segmentCount_ = 0;
        while (segment != nullptr) {
            NativeSegment *next = segment->next_;
            freeFunction_(segment);
            segment = next;
        }
        return chainWasValid;
    }

    bool NativeSegmentWriter::close() noexcept {
        try {
            std::lock_guard<std::mutex> lock(mutex_);
            if (lifecycle_ == Lifecycle::Closed) {
                const bool chainEmpty = head_ == nullptr && tail_ == nullptr && segmentCount_ == 0;
                if (!chainEmpty) recordInternalFailure();
                return chainEmpty;
            }
            lifecycle_ = Lifecycle::Frozen;
            const bool chainWasValid = freeChainLocked();
            lifecycle_ = Lifecycle::Closed;
            const bool chainEmpty = head_ == nullptr && tail_ == nullptr && segmentCount_ == 0;
            return chainWasValid && chainEmpty;
        } catch (...) {
            recordInternalFailure();
            return false;
        }
    }

    WriterFault NativeSegmentWriter::fault() const noexcept {
        switch (static_cast<WriterFault>(fault_.load(std::memory_order_relaxed))) {
            case WriterFault::None:
                return WriterFault::None;
            case WriterFault::ResourceExhausted:
                return WriterFault::ResourceExhausted;
            case WriterFault::InternalFailure:
                return WriterFault::InternalFailure;
        }
        return WriterFault::InternalFailure;
    }

    std::int64_t NativeSegmentWriter::producedByteCount() const noexcept {
        try {
            std::lock_guard<std::mutex> lock(mutex_);
            return producedByteCount_;
        } catch (...) {
            const_cast<NativeSegmentWriter *>(this)->recordInternalFailure();
            return producedByteCount_;
        }
    }

    bool NativeSegmentWriter::isClosed() const noexcept {
        try {
            std::lock_guard<std::mutex> lock(mutex_);
            return lifecycle_ == Lifecycle::Closed && head_ == nullptr && tail_ == nullptr && segmentCount_ == 0;
        } catch (...) {
            const_cast<NativeSegmentWriter *>(this)->recordInternalFailure();
            return false;
        }
    }

    std::int32_t compressFrame(
            const CompressionInput &input,
            CompressorFunction compressor,
            NativeSegmentWriter &writer
    ) noexcept {
        if (compressor == nullptr || input.pixels == nullptr) return kInternalFailure;

        std::int32_t androidBitmapResult = ANDROID_BITMAP_RESULT_BAD_PARAMETER;
        try {
            androidBitmapResult = compressor(
                    &input.bitmapInfo,
                    ADATASPACE_SRGB,
                    input.pixels,
                    ANDROID_BITMAP_COMPRESS_FORMAT_JPEG,
                    input.quality,
                    &writer,
                    &NativeSegmentWriter::write
            );
        } catch (...) {
            // An earlier write fault takes precedence over a later compressor exception.
            writer.recordInternalFailure();
        }

        // A write failure can also cause a compressor rejection. Rule it out before allowing a retry.
        if (!writer.freezeAfterCompression()) return kInternalFailure;
        const auto producedBytes = writer.producedByteCount();
        if (writer.fault() == WriterFault::ResourceExhausted) return kResourceExhausted;
        if (writer.fault() != WriterFault::None) return kInternalFailure;
        if (androidBitmapResult == ANDROID_BITMAP_RESULT_JNI_EXCEPTION || androidBitmapResult == ANDROID_BITMAP_RESULT_ALLOCATION_FAILED) {
            return kSafeCompressorRejection;
        }
        if (androidBitmapResult != ANDROID_BITMAP_RESULT_SUCCESS || producedBytes <= 0 || producedBytes > INT_MAX) return kInternalFailure;
        return static_cast<std::int32_t>(producedBytes);
    }

}
