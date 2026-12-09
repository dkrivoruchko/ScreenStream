package io.screenstream.capture.internal.capture

import android.graphics.SurfaceTexture
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.sink.Rgba8888Layout
import java.nio.ByteBuffer
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

internal const val CARRIER_SENTINEL: Byte = 0x5A

internal fun carrierBytes(carrier: ByteBuffer): ByteArray {
    val wholeCarrier = carrier.duplicate().also { it.clear() }
    return ByteArray(wholeCarrier.remaining()).also { wholeCarrier.get(it) }
}

internal fun sentinelCarrier(size: Int): ByteBuffer = ByteBuffer.allocateDirect(size).apply {
    repeat(capacity()) { index -> put(index, CARRIER_SENTINEL) }
}

/** The simulated transfer starts each row 16 values after the previous row's first byte, regardless of width. */
internal fun assertReadback(plan: CapturePlan, carrier: ByteBuffer, seed: Int = 0) {
    val layout = plan.rgbaLayout
    val expected = ByteArray(layout.byteCount) { index ->
        val row = index / layout.rowByteCount
        val columnByte = index % layout.rowByteCount
        (seed + row * 16 + columnByte).toByte()
    }
    assertEquals(0, carrier.position())
    assertEquals(layout.byteCount, carrier.limit())
    assertContentEquals(expected, carrierBytes(carrier))
}

internal fun assertUnusedCarrier(carrier: ByteBuffer) {
    assertContentEquals(ByteArray(carrier.capacity()) { CARRIER_SENTINEL }, carrierBytes(carrier))
    assertEquals(0, carrier.position())
    assertEquals(carrier.capacity(), carrier.limit())
}

internal fun assertPostAccepted(result: CapturePostResult) {
    when (result) {
        CapturePostResult.Accepted -> Unit
        is CapturePostResult.Rejected -> {
            result.acknowledgeSettlement()
            fail("Capture command was rejected", result.cause)
        }
    }
}

internal suspend fun assertRejectedStop(fixture: CaptureOwnerFixture, cause: Exception?) {
    val failure = assertFailsWith<ScreenCaptureException> { fixture.projectionStopCompletion.await() }
    assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
    if (cause == null) assertIs<CapturePhysicalException>(failure.cause) else assertSame(cause, failure.cause)
}

internal fun assertInvalidatingFailure(result: CaptureApplyResult, cause: Exception) {
    val failed = assertIs<CaptureApplyResult.Failed>(result)
    assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
    assertSame(cause, failed.cause)
    assertSame(CaptureFailureScope.OwnerInvalidated, failed.scope)
}

internal fun assertHealthyEglRetirementBlocked(fixture: CaptureOwnerFixture) {
    assertTrue(fixture.retirementEvents.none { it.isEgl }, "EGL teardown proceeded with a retained external target")
}

internal fun assertFirstFrameFencedDuringApplyPublication(fixture: CaptureOwnerFixture, texture: SurfaceTexture) {
    assertTrue(fixture.factPort.sourceIdentities.isEmpty())
    fixture.factPort.onApplyResult = {
        // Enter the first frame callback on the Capture lane while the invalidating result is published.
        fixture.targetPlatform.listenerFor(texture).onFrameAvailable(texture)
        assertEquals(emptyList(), fixture.factPort.sourceIdentities, "Invalidated Target published a source opportunity")
    }
}

internal fun assertInvalidatedRead(fixture: CaptureOwnerFixture, plan: CapturePlan, sourceIdentity: CaptureSourceIdentity) {
    val initialBytes = ByteArray(plan.rgbaLayout.byteCount) { (it + 1).toByte() }
    val carrier = carrierContaining(initialBytes)
    val rejected = assertIs<CaptureReadResult.Failed>(fixture.read(plan, sourceIdentity, carrier))
    assertSame(ScreenCaptureProblem.InternalFailure, rejected.problem)
    assertSame(CaptureFailureScope.OwnerInvalidated, rejected.scope)
    assertFalse(rejected.sourceMayHaveBeenConsumed)
    assertFalse(rejected.sourceOpportunityAvailable)
    assertCarrierUnchanged(initialBytes, carrier)
    assertTrue(fixture.targetPlatform.frameAccesses.isEmpty())
    assertEquals(0, fixture.gles.readbackAttempts)
}

internal fun assertInvalidatedApply(fixture: CaptureOwnerFixture, plan: CapturePlan) {
    val resizeCount = fixture.projectionPlatform.resizeCount
    val replacementCount = fixture.projectionPlatform.replacementSurfaceCount
    val bufferSizes = fixture.targetPlatform.configuredBufferSizes.toList()
    val rejected = assertIs<CaptureApplyResult.Failed>(fixture.applyPlan(plan))
    assertSame(ScreenCaptureProblem.InternalFailure, rejected.problem)
    assertSame(CaptureFailureScope.OwnerInvalidated, rejected.scope)
    assertEquals(resizeCount, fixture.projectionPlatform.resizeCount)
    assertEquals(replacementCount, fixture.projectionPlatform.replacementSurfaceCount)
    assertEquals(bufferSizes, fixture.targetPlatform.configuredBufferSizes)
}

internal fun assertClosedAdmission(result: CapturePostResult) {
    val rejection = assertIs<CapturePostResult.Rejected>(result)
    try {
        assertNull(rejection.cause)
    } finally {
        rejection.acknowledgeSettlement()
    }
}

internal fun carrierContaining(bytes: ByteArray): ByteBuffer =
    ByteBuffer.allocateDirect(bytes.size).apply {
        put(bytes)
        rewind()
    }

internal fun assertCarrierUnchanged(bytes: ByteArray, carrier: ByteBuffer) {
    assertEquals(0, carrier.position())
    assertEquals(bytes.size, carrier.limit())
    assertContentEquals(bytes, carrierBytes(carrier))
}

internal fun planWithUnsupportedOutput(plan: CapturePlan): CapturePlan = CapturePlan(
    appliedSourceRect = plan.appliedSourceRect,
    rotation = plan.rotation,
    mirror = plan.mirror,
    colorMode = plan.colorMode,
    sourceWidthPx = plan.sourceWidthPx,
    sourceHeightPx = plan.sourceHeightPx,
    densityDpi = plan.densityDpi,
    targetMode = CaptureTargetMode.Full,
    minimumTargetWidthPx = plan.sourceWidthPx,
    minimumTargetHeightPx = plan.sourceHeightPx,
    rgbaLayout = Rgba8888Layout.create(widthPx = 4_097, heightPx = 1),
)
