#include "native_jpeg_runtime.h"

#include <algorithm>
#include <array>
#include <climits>
#include <cstdio>
#include <cstdlib>
#include <new>
#include <stdexcept>
#include <vector>

namespace {

    using screenstream::jpeg::CompressionInput;
    using screenstream::jpeg::NativeSegment;
    using screenstream::jpeg::NativeSegmentWriter;
    using screenstream::jpeg::WriterFault;
    using screenstream::jpeg::kSegmentCapacityBytes;

    // The production callbacks contain exceptions. A failed assertion must escape even a catch-all.
    void check(bool condition, const char *message) noexcept {
        if (!condition) {
            std::fprintf(stderr, "FAIL: %s\n", message);
            std::exit(EXIT_FAILURE);
        }
    }

    enum class AllocationFailure {
        Null, BadAlloc, OtherException
    };

    // The writer takes plain function pointers without a context. Keep the ledger alive through destruction.
    struct AllocationLedger final {
        inline static AllocationLedger *active = nullptr;

        std::size_t attempts = 0;
        std::size_t failAt = 0;
        AllocationFailure failure = AllocationFailure::Null;
        std::size_t allocations = 0;
        std::size_t frees = 0;
        std::array<void *, 4> live{};

        AllocationLedger() {
            check(active == nullptr, "nested allocation ledger");
            active = this;
        }

        AllocationLedger(const AllocationLedger &) = delete;

        AllocationLedger &operator=(const AllocationLedger &) = delete;

        ~AllocationLedger() {
            check(allocations == frees, "leaked native segment");
            active = nullptr;
        }

        static void *allocate(std::size_t size) {
            check(active != nullptr && size == sizeof(NativeSegment), "invalid segment allocation");
            if (++active->attempts == active->failAt) {
                switch (active->failure) {
                    case AllocationFailure::Null:
                        return nullptr;
                    case AllocationFailure::BadAlloc:
                        throw std::bad_alloc();
                    case AllocationFailure::OtherException:
                        throw std::runtime_error("allocator failure");
                }
            }
            auto slot = std::find(active->live.begin(), active->live.end(), nullptr);
            check(slot != active->live.end(), "unexpected segment allocation");
            *slot = std::malloc(size);
            check(*slot != nullptr, "host allocation failed");
            ++active->allocations;
            return *slot;
        }

        static void release(void *allocation) noexcept {
            check(active != nullptr && allocation != nullptr, "invalid free");
            auto slot = std::find(active->live.begin(), active->live.end(), allocation);
            check(slot != active->live.end(), "foreign or double free");
            *slot = nullptr;
            ++active->frees;
            std::free(allocation);
        }
    };

    std::vector<std::uint8_t> bytes(std::size_t size, std::uint8_t seed = 0) {
        std::vector<std::uint8_t> result(size);
        for (std::size_t index = 0; index < size; ++index) {
            // Distinguish adjacent full segments even when their lengths are equal.
            result[index] = static_cast<std::uint8_t>(seed + index * 31U + index / kSegmentCapacityBytes);
        }
        return result;
    }

    void verifyAndDrain(NativeSegmentWriter &writer, const std::vector<std::uint8_t> &expected) {
        check(writer.producedByteCount() == static_cast<std::int64_t>(expected.size()), "wrong produced count");
        std::size_t offset = 0;
        while (offset < expected.size()) {
            NativeSegment *segment = writer.firstSegment();
            const std::size_t count = std::min(kSegmentCapacityBytes, expected.size() - offset);
            check(segment && segment->byteCount == static_cast<std::int32_t>(count), "wrong frozen segment length");
            check(std::equal(segment->payload(), segment->payload() + count, expected.data() + offset), "wrong segment bytes");
            check(writer.freeFirstSegment(segment), "front release failed");
            offset += count;
        }
        check(writer.firstSegment() == nullptr, "extra segment");
        check(writer.producedByteCount() == static_cast<std::int64_t>(expected.size()), "drain changed produced count");
    }

    void testSegmentBoundariesAndOrder() {
        for (const auto size: {kSegmentCapacityBytes - 1, kSegmentCapacityBytes, kSegmentCapacityBytes + 1,
                               2 * kSegmentCapacityBytes + 17}) {
            AllocationLedger ledger;
            NativeSegmentWriter writer(ledger.allocate, ledger.release);
            check(NativeSegmentWriter::write(&writer, nullptr, 0) && ledger.attempts == 0, "empty write changed writer");
            const auto expected = bytes(size);
            const auto split = kSegmentCapacityBytes - 3;
            check(NativeSegmentWriter::write(&writer, expected.data(), split), "first append failed");
            check(NativeSegmentWriter::write(&writer, expected.data() + split, size - split), "second append failed");
            check(writer.firstSegment() == nullptr, "open writer exposed segment");
            check(writer.freezeAfterCompression() && writer.fault() == WriterFault::None, "freeze failed");
            verifyAndDrain(writer, expected);
            check(ledger.frees == (size + kSegmentCapacityBytes - 1) / kSegmentCapacityBytes, "wrong release count");
        }

        // A callback can begin exactly where the previous one filled the tail.
        AllocationLedger ledger;
        NativeSegmentWriter writer(ledger.allocate, ledger.release);
        const auto expected = bytes(2 * kSegmentCapacityBytes + 1);
        check(NativeSegmentWriter::write(&writer, expected.data(), kSegmentCapacityBytes), "first full segment failed");
        check(NativeSegmentWriter::write(&writer, expected.data() + kSegmentCapacityBytes, kSegmentCapacityBytes), "second full segment failed");
        check(NativeSegmentWriter::write(&writer, expected.data() + 2 * kSegmentCapacityBytes, 1), "one-byte tail failed");
        check(writer.freezeAfterCompression() && writer.fault() == WriterFault::None, "freeze failed");
        check(ledger.allocations == 3, "wrong allocation count at full segment boundaries");
        verifyAndDrain(writer, expected);
        check(ledger.frees == 3, "wrong release count at full segment boundaries");
    }

    void testOverflowBeforeAllocation() {
        {
            // Exactly INT_MAX reaches reservation. Fail before any payload can be read or allocated.
            AllocationLedger ledger;
            ledger.failAt = 1;
            NativeSegmentWriter writer(ledger.allocate, ledger.release);
            const std::uint8_t byte = 0;
            check(!NativeSegmentWriter::write(&writer, &byte, INT_MAX), "forced allocation failure ignored");
            check(ledger.attempts == 1 && ledger.allocations == 0, "exact limit did not reach first reservation");
            check(writer.fault() == WriterFault::ResourceExhausted && writer.producedByteCount() == 0, "incorrect limit failure");
        }
        for (const std::size_t prefix: {0U, 1U}) {
            AllocationLedger ledger;
            NativeSegmentWriter writer(ledger.allocate, ledger.release);
            const auto expected = bytes(prefix);
            check(NativeSegmentWriter::write(&writer, expected.data(), prefix), "prefix failed");
            ledger.failAt = ledger.attempts + 1;
            const std::size_t overflow = static_cast<std::size_t>(INT_MAX) + 1 - prefix;
            const std::uint8_t byte = 0;
            check(!NativeSegmentWriter::write(&writer, &byte, overflow), "overflow accepted");
            check(ledger.attempts == prefix && writer.fault() == WriterFault::ResourceExhausted, "overflow reached allocation");
            check(writer.freezeAfterCompression(), "overflow damaged chain");
            verifyAndDrain(writer, expected);
        }
    }

    void testFailedAppendRollsBackAndPreservesFirstFault() {
        const auto accepted = bytes(13);
        const auto rejected = bytes(2 * kSegmentCapacityBytes, 77);
        for (const auto failure: {AllocationFailure::Null, AllocationFailure::BadAlloc, AllocationFailure::OtherException}) {
            AllocationLedger ledger;
            NativeSegmentWriter writer(ledger.allocate, ledger.release);
            check(NativeSegmentWriter::write(&writer, accepted.data(), accepted.size()), "prefix failed");
            const auto original = ledger.live;
            // A partial tail and one new node are available when the second reservation fails.
            ledger.failAt = 3;
            ledger.failure = failure;
            check(!NativeSegmentWriter::write(&writer, rejected.data(), rejected.size()), "failed append succeeded");
            check(ledger.attempts == 3 && ledger.frees == 1 && ledger.live == original, "rollback changed ownership");
            const auto fault = failure == AllocationFailure::OtherException ? WriterFault::InternalFailure : WriterFault::ResourceExhausted;
            check(writer.fault() == fault, "wrong allocation fault");
            writer.recordInternalFailure();
            check(!NativeSegmentWriter::write(&writer, accepted.data(), accepted.size()), "write after fault succeeded");
            check(NativeSegmentWriter::write(&writer, nullptr, 0) && writer.fault() == fault, "first fault overwritten");
            check(writer.freezeAfterCompression(), "rollback damaged chain");
            verifyAndDrain(writer, accepted);
        }
    }

    void testFreezeAndCleanup() {
        const auto input = bytes(2 * kSegmentCapacityBytes + 1);
        for (const bool explicitClose: {false, true}) {
            AllocationLedger ledger;
            NativeSegmentWriter writer(ledger.allocate, ledger.release);
            check(NativeSegmentWriter::write(&writer, input.data(), input.size()), "multi-segment write failed");
            check(writer.freezeAfterCompression(), "freeze failed");
            check(NativeSegmentWriter::write(&writer, nullptr, 0), "empty frozen write failed");
            NativeSegment *first = writer.firstSegment();
            check(first && writer.fault() == WriterFault::None, "expected a clean frozen writer");
            if (explicitClose) {
                NativeSegment foreign;
                check(!writer.freeFirstSegment(&foreign) && writer.firstSegment() == first, "foreign release changed head");
                check(writer.fault() == WriterFault::InternalFailure, "foreign release not reported");
            } else {
                check(!NativeSegmentWriter::write(&writer, input.data(), 1), "frozen append succeeded");
                check(writer.fault() == WriterFault::InternalFailure && !writer.freezeAfterCompression(), "invalid freeze allowed");
            }
            check(writer.freeFirstSegment(first) && ledger.frees == 1, "front release did not free one node");
            if (explicitClose) {
                check(writer.close() && writer.isClosed() && ledger.frees == 3, "close did not release tail");
                check(writer.close() && writer.firstSegment() == nullptr, "repeated close failed");
            }
        }
    }

    void testInvalidChainStillReleasesTail() {
        {
            AllocationLedger ledger;
            NativeSegmentWriter writer(ledger.allocate, ledger.release);
            const auto input = bytes(kSegmentCapacityBytes + 1);
            check(NativeSegmentWriter::write(&writer, input.data(), input.size()), "setup failed");
            // A plausible tail length can still disagree with the writer's accepted byte count.
            auto *tail = static_cast<NativeSegment *>(ledger.live[1]);
            check(tail && tail->byteCount == 1, "missing one-byte tail");
            tail->byteCount = 2;
            check(!writer.freezeAfterCompression() && writer.fault() == WriterFault::InternalFailure, "wrong tail length accepted");
            check(writer.close() && writer.isClosed() && ledger.frees == 2, "failed freeze leaked segments");
        }

        AllocationLedger ledger;
        NativeSegmentWriter writer(ledger.allocate, ledger.release);
        const auto input = bytes(kSegmentCapacityBytes + 1);
        check(NativeSegmentWriter::write(&writer, input.data(), input.size()) && writer.freezeAfterCompression(), "setup failed");
        auto *first = writer.firstSegment();
        check(first != nullptr, "missing frozen head");
        first->byteCount = 0;
        check(!writer.close() && writer.isClosed() && ledger.frees == 2, "invalid chain not released");
        check(writer.fault() == WriterFault::InternalFailure, "invalid chain not reported");
    }

    enum class Behavior {
        Write, Empty, NullData, ThrowBeforeWrite, ThrowAfterWrite
    };

    struct CompressionCase {
        Behavior behavior;
        int androidBitmapResult;
        bool failAllocation;
        WriterFault expectedFault;
        int expectedNativeResult;
    };

    int fakeCompressor(
            const AndroidBitmapInfo *, int32_t, const void *pixels, int32_t, int32_t,
            void *context, AndroidBitmap_CompressWriteFunc write
    ) {
        const auto &test = *static_cast<const CompressionCase *>(pixels);
        if (test.behavior == Behavior::ThrowBeforeWrite) throw std::bad_alloc();
        if (test.behavior == Behavior::Empty) return test.androidBitmapResult;
        const std::uint8_t data[] = {3, 5, 7};
        const bool accepted = write(context, test.behavior == Behavior::NullData ? nullptr : data, sizeof(data));
        check(accepted == (!test.failAllocation && test.behavior != Behavior::NullData), "unexpected write result");
        if (test.behavior == Behavior::ThrowAfterWrite) throw std::runtime_error("compressor failure");
        return test.androidBitmapResult;
    }

    void testCompressionResultsAndFaultPrecedence() {
        const CompressionCase cases[] = {
                {Behavior::Write,            ANDROID_BITMAP_RESULT_SUCCESS,           false, WriterFault::None,              3},
                {Behavior::Empty,            ANDROID_BITMAP_RESULT_SUCCESS,           false, WriterFault::None,              -3},
                {Behavior::Empty,            ANDROID_BITMAP_RESULT_JNI_EXCEPTION,     false, WriterFault::None,              -1},
                {Behavior::Empty,            ANDROID_BITMAP_RESULT_ALLOCATION_FAILED, false, WriterFault::None,              -1},
                {Behavior::Write,            ANDROID_BITMAP_RESULT_BAD_PARAMETER,     false, WriterFault::None,              -3},
                {Behavior::Write,            91,                                      false, WriterFault::None,              -3},
                {Behavior::Write,            ANDROID_BITMAP_RESULT_JNI_EXCEPTION,     false, WriterFault::None,              -1},
                {Behavior::Write,            ANDROID_BITMAP_RESULT_ALLOCATION_FAILED, false, WriterFault::None,              -1},
                {Behavior::Write,            ANDROID_BITMAP_RESULT_JNI_EXCEPTION,     true,  WriterFault::ResourceExhausted, -2},
                {Behavior::NullData,         ANDROID_BITMAP_RESULT_ALLOCATION_FAILED, false, WriterFault::InternalFailure,   -3},
                {Behavior::ThrowBeforeWrite, 0,                                       false, WriterFault::InternalFailure,   -3},
                {Behavior::ThrowAfterWrite,  0,                                       false, WriterFault::InternalFailure,   -3},
                {Behavior::ThrowAfterWrite,  0,                                       true,  WriterFault::ResourceExhausted, -2},
        };
        for (const auto &test: cases) {
            AllocationLedger ledger;
            if (test.failAllocation) ledger.failAt = 1;
            NativeSegmentWriter writer(ledger.allocate, ledger.release);
            CompressionInput input{};
            input.pixels = &test;
            const int result = compressFrame(input, fakeCompressor, writer);
            check(result == test.expectedNativeResult && writer.fault() == test.expectedFault, "incorrect compression classification");
            const bool hasBytes = !test.failAllocation && (test.behavior == Behavior::Write || test.behavior == Behavior::ThrowAfterWrite);
            if (hasBytes) verifyAndDrain(writer, {3, 5, 7});
            else check(writer.producedByteCount() == 0 && writer.firstSegment() == nullptr, "unexpected output");
            check(writer.close() && writer.isClosed(), "compression cleanup failed");
        }
    }
}

int main() {
    testSegmentBoundariesAndOrder();
    testOverflowBeforeAllocation();
    testFailedAppendRollsBackAndPreservesFirstFault();
    testFreezeAndCleanup();
    testInvalidChainStillReleasesTail();
    testCompressionResultsAndFaultPrecedence();
    return 0;
}
