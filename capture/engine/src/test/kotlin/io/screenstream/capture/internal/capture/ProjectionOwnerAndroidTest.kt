package io.screenstream.capture.internal.capture

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Surface
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
@LooperMode(LooperMode.Mode.PAUSED)
internal class ProjectionOwnerAndroidTest {
    @Test
    fun adapterRegistersExactCallbackThenCreatesDisplayBeforeAttachingSurface() {
        val projection = mockk<MediaProjection>()
        val surface = mockk<Surface>()
        val display = mockk<VirtualDisplay>()
        val callbackHandler = Handler(Looper.getMainLooper())
        val callback = slot<MediaProjection.Callback>()
        every { projection.registerCallback(capture(callback), refEq(callbackHandler)) } just Runs
        every {
            projection.createVirtualDisplay(
                any(), 1080, 1920, 420, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, null, null, null,
            )
        } returns display
        every { display.surface = refEq(surface) } just Runs
        every { display.resize(720, 1280, 320) } just Runs
        every { display.surface = null } just Runs
        every { display.release() } just Runs
        every { projection.stop() } just Runs
        every { projection.unregisterCallback(any()) } just Runs
        val owner = ProjectionOwner(
            projection = projection,
            projectionCallbackHandler = callbackHandler,
            callbackSink = RecordingProjectionCallbacks(),
            callbackBoundary = ProjectionCallbackFailures(),
            stopCompletion = ProjectionStopCompletion(),
        )

        assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.registerCallback())
        assertSame(ProjectionOwner.VirtualDisplayCreationResult.Created, owner.createVirtualDisplay(1080, 1920, 420))
        assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.attachInitialSurface(surface))
        assertSame(ProjectionOwner.ProjectionOperationResult.Success, owner.resizeDisplayIfNeeded(720, 1280, 320))
        assertFailsWith<IllegalStateException> { owner.createVirtualDisplay(1080, 1920, 420) }
        owner.fenceCallbacks()
        val projectionRetirement = owner.stopProjectionAndUnregisterCallback()
        val displayRetirement = owner.retireDisplay(surface)

        assertNull(projectionRetirement.cleanupFailure)
        assertNull(projectionRetirement.residue)
        assertTrue(checkNotNull(displayRetirement.detachProof).matches(surface))
        assertTrue(checkNotNull(displayRetirement.releaseProof).matches(owner.token))
        assertNull(displayRetirement.cleanupFailure)
        assertNull(displayRetirement.residue)
        verifyOrder {
            projection.registerCallback(refEq(callback.captured), refEq(callbackHandler))
            projection.createVirtualDisplay(
                any(), 1080, 1920, 420, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, null, null, null,
            )
            display.surface = refEq(surface)
            display.resize(720, 1280, 320)
            projection.stop()
            projection.unregisterCallback(refEq(callback.captured))
            display.surface = null
            display.release()
        }
        verify(exactly = 1) {
            projection.registerCallback(any(), any())
            projection.createVirtualDisplay(any(), any(), any(), any(), any(), any(), any(), any())
            projection.stop()
            projection.unregisterCallback(refEq(callback.captured))
            display.surface = refEq(surface)
            display.resize(720, 1280, 320)
            display.surface = null
            display.release()
        }
    }
}
