package io.screenstream.capture.jpeg.internal.encoding

import io.screenstream.capture.jpeg.internal.encoding.NativeJpegCompressor.Result
import io.screenstream.capture.jpeg.internal.storage.JpegBlocks.Failure
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

internal class NativeJpegResultTest {
    @Test
    fun nativeStatusMustAgreeWithCopiedBytesAndWriteFailure() {
        data class Case(val nativeResult: Int, val byteCount: Int, val failure: Failure?, val expected: Result?)

        // Use the ABI numbers independently of the receiver's private constants.
        val cases = listOf(
            Case(42, 42, null, Result.Success),
            Case(42, 41, null, null),
            Case(42, 42, Failure.ResourceExhausted, null),
            Case(42, 42, Failure.InternalFailure, null),
            Case(-1, 0, null, Result.SafeCompressorRejection),
            Case(-1, 42, null, null),
            Case(-1, 0, Failure.ResourceExhausted, null),
            Case(-1, 0, Failure.InternalFailure, null),
            Case(-2, 0, null, Result.ResourceExhausted),
            Case(-2, 0, Failure.ResourceExhausted, Result.ResourceExhausted),
            Case(-2, 42, Failure.ResourceExhausted, Result.ResourceExhausted),
            Case(-2, 42, null, null),
            Case(-2, 0, Failure.InternalFailure, null),
            Case(-3, 0, null, null),
            Case(0, 0, null, null),
            Case(-4, 0, null, null),
        )
        for (case in cases) {
            val (nativeResult, byteCount, failure, expected) = case
            if (expected == null) {
                assertFailsWith<IllegalStateException>(case.toString()) {
                    NativeJpegCompressor.interpretResult(nativeResult, byteCount, failure)
                }
            } else {
                assertEquals(expected, NativeJpegCompressor.interpretResult(nativeResult, byteCount, failure), case.toString())
            }
        }
    }
}
