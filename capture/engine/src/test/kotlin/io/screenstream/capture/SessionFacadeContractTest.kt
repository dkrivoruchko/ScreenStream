package io.screenstream.capture

import android.os.Build
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.CapturePlatformFixture
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.drainAcceptedSessionWork
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.requestStopAndDrainSession
import io.screenstream.capture.testutil.SessionHarness
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionFacadeContractTest {
    // Verification: API-04
    @Test
    fun updatesBeforeTheFirstActiveReservationThrowAndChangeNothing() = runTest {
        val initial = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        val update = initial.copy(outputSize = OutputSize.ScaleFactor(0.75))
        SessionHarness().use { harness ->
            val session = harness.session
            assertFailsWith<IllegalStateException> { session.updateParameters(update) }

            session.requestStop()
            val stopped = assertIs<ScreenCaptureState.Stopped>(session.state.value)
            assertEquals(ScreenCaptureParameters.DEFAULT, stopped.requestedParameters)
            harness.drainWorkerTasks()
            withTimeout(1.seconds) { session.stop() }
        }

        val platform = CapturePlatformFixture()
        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
            metrics = CaptureMetrics(8, 6, 320),
            platformSdkInt = Build.VERSION_CODES.TIRAMISU,
            projection = platform.projection,
            projectionPlatform = platform.projectionPlatform,
            eglPlatform = platform.eglPlatform,
            glesPlatform = platform.glesPlatform,
            targetPlatform = platform.targetPlatform,
        ).use { harness ->
            val session = harness.session
            val start = async(start = CoroutineStart.UNDISPATCHED) { session.start(initial) }
            try {
                assertEquals(ScreenCaptureState.Starting, session.state.value)
                assertFailsWith<IllegalStateException> { session.updateParameters(update) }

                drainAcceptedSessionWork(harness)
                withTimeout(1.seconds) { start.await() }
                val active = assertIs<ScreenCaptureState.Active>(session.state.value)
                assertEquals(initial, active.requestedParameters)
                assertEquals(initial, active.outputInfo.parameters)
            } finally {
                requestStopAndDrainSession(harness)
                start.cancel()
            }
        }
    }
}
