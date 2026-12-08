package io.screenstream.capture.jpeg.internal.encoding

import android.graphics.BitmapFactory
import android.os.Build
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.encoder.EncoderInputFailure
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.jpeg.internal.output.JpegOutput
import io.screenstream.capture.testutil.ControlledNonInlineDispatcher
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
internal class EncodingOwnerAutoPolicyTest {
    private val layout = Rgba8888Layout.create(widthPx = 3, heightPx = 2)

    // Verification: ENC-02
    @Test
    fun cleanNativeLibraryUnavailabilitySelectsFrameworkWithoutCapabilityCheck() {
        assertFrameworkSelection(NativeJpegProcess.LibraryLoadStatus.CleanUnavailable, expectedProbes = 0) {
            throw AssertionError("Clean-unavailable load attempted a capability probe")
        }
    }

    // Verification: ENC-02
    @Test
    fun poisonedNativeLibraryLoadFailsPreparationWithoutCapabilityCheck() {
        assertFailedSelection(NativeJpegProcess.LibraryLoadStatus.Poisoned, expectedProbes = 0, expectedCause = null) {
            throw AssertionError("Poisoned load attempted a capability probe")
        }
    }

    // Verification: ENC-02
    @Test
    fun nativeCompressorProbeExceptionFailsPreparationWithExactCause() {
        val cause = IllegalStateException("Native capability probe failed")
        assertFailedSelection(NativeJpegProcess.LibraryLoadStatus.Loaded, expectedProbes = 1, expectedCause = cause) {
            throw cause
        }
    }

    // Verification: ENC-02
    @Test
    fun missingNativeCompressorSelectsFramework() {
        assertFrameworkSelection(NativeJpegProcess.LibraryLoadStatus.Loaded, expectedProbes = 1) { false }
    }

    private fun assertFrameworkSelection(
        loadStatus: NativeJpegProcess.LibraryLoadStatus,
        expectedProbes: Int,
        probe: () -> Boolean,
    ) {
        val native = RecordingNativeJpegFacade(libraryStatus = loadStatus, probe = probe)
        ControlledNonInlineDispatcher().use { dispatcher ->
            val owner = EncodingOwner(dispatcher, { 0L }, JpegOutput(), native)
            try {
                prepareReadyJpegLayout(owner, dispatcher, layout)
                val result = owner.borrowJpegInputForTest().encodeOpaqueRgbaForTest(dispatcher)
                result.assertHostJpegDimensions(layout)
            } finally {
                owner.requestRetirement()
                dispatcher.drainJpegWorkForTest()
            }
        }
        assertEquals(listOf(loadStatus), native.loads)
        assertEquals(expectedProbes, native.capabilityChecks)
    }

    private fun assertFailedSelection(
        loadStatus: NativeJpegProcess.LibraryLoadStatus,
        expectedProbes: Int,
        expectedCause: Throwable?,
        probe: () -> Boolean,
    ) {
        val native = RecordingNativeJpegFacade(libraryStatus = loadStatus, probe = probe)
        ControlledNonInlineDispatcher().use { dispatcher ->
            val owner = EncodingOwner(dispatcher, { 0L }, JpegOutput(), native)
            try {
                val failed = checkNotNull(prepareJpegLayout(owner, dispatcher, layout))
                assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
                assertSame(expectedCause, failed.cause)
                assertIs<EncoderInputFailure>(owner.tryBorrow())
            } finally {
                owner.requestRetirement()
                dispatcher.drainJpegWorkForTest()
            }
        }
        assertEquals(listOf(loadStatus), native.loads)
        assertEquals(expectedProbes, native.capabilityChecks)
    }
}

internal fun EncodingResult.assertHostJpegDimensions(layout: Rgba8888Layout) {
    val payload = assertIs<EncodingResult.Encoded>(this).payload
    val bytes = ByteArray(payload.byteCount)
    assertEquals(bytes.size, payload.copyTo(bytes, 0))
    val bitmap = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size)) { "Host Bitmap decoder rejected JPEG payload" }
    try {
        assertEquals(layout.widthPx, bitmap.width)
        assertEquals(layout.heightPx, bitmap.height)
    } finally {
        bitmap.recycle()
    }
}
