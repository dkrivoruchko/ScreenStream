package info.dvkr.screenstream.tile

import android.os.Looper
import android.service.quicksettings.Tile
import androidx.compose.runtime.Composable
import info.dvkr.screenstream.R
import info.dvkr.screenstream.ScreenStreamTestApplication
import io.screenstream.core.StreamingModuleManager
import io.screenstream.core.StreamingModuleManager.State
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.module.StreamingModule.CaptureAttemptId
import io.screenstream.core.module.StreamingModule.InstanceId
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.mp.KoinPlatformTools
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

@RunWith(RobolectricTestRunner::class)
@Config(application = ScreenStreamTestApplication::class, sdk = [35])
internal class TileActionServiceTest {
    private val manager = RecordingTileManager()
    private val instanceId = InstanceId(StreamingModule.Id("mjpeg"))
    private val idleStatus = StreamingModule.Status(isStreaming = false, hasConsumer = false, captureAttempt = null, error = null)
    private val streamingStatus = idleStatus.copy(isStreaming = true, captureAttempt = CaptureAttemptId(instanceId))
    private lateinit var service: TileActionService

    @Before
    fun setUp() {
        // Use KoinContext so the compiler plugin keeps this fixture separate from the app graph.
        KoinPlatformTools.defaultContext().startKoin {
            modules(module { single<StreamingModuleManager> { manager } })
        }
        service = Robolectric.setupService(TileActionService::class.java)
        service.onStartListening()
    }

    @After
    fun tearDown() {
        try {
            // Robolectric 4.18.1 casts ShadowTileService to ShadowService in onDestroy.
            if (::service.isInitialized) service.onStopListening()
        } finally {
            stopKoin()
        }
    }

    @Test
    fun onStartListeningMarksTheTileActiveOnlyWhileStreaming() {
        publishRunningStatus(idleStatus)
        assertTile(Tile.STATE_INACTIVE, R.string.app_tile_open)

        publishRunningStatus(streamingStatus)
        assertTile(Tile.STATE_ACTIVE, R.string.app_tile_stop)

        val cleanupStatus = streamingStatus.copy(isStreaming = false)
        publishRunningStatus(cleanupStatus)
        assertTile(Tile.STATE_INACTIVE, R.string.app_tile_open)
    }

    @Test
    fun onClickStopsTheLatestAttemptEvenWhenTheLabelIsUnchanged() {
        publishRunningStatus(streamingStatus)
        val latestAttempt = CaptureAttemptId(instanceId)
        publishRunningStatus(streamingStatus.copy(captureAttempt = latestAttempt))

        service.onClick()

        assertEquals(listOf(StopRequest(latestAttempt, fromNotification = false)), manager.stopRequests)
    }

    private fun publishRunningStatus(status: StreamingModule.Status) {
        manager.state.value = State.Running(instanceId, status)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun assertTile(expectedState: Int, expectedLabelRes: Int) {
        val tile = service.qsTile
        val expectedLabel = service.getString(expectedLabelRes)
        assertEquals(expectedState, tile.state)
        assertEquals(expectedLabel, tile.label)
        assertEquals(expectedLabel, tile.contentDescription)
    }

    private data class StopRequest(val attempt: CaptureAttemptId, val fromNotification: Boolean)

    private class RecordingTileManager : StreamingModuleManager {
        val stopRequests = mutableListOf<StopRequest>()
        override val modules = emptyList<StreamingModule>()
        override val state = MutableStateFlow<State>(State.NoModule)

        @Composable
        override fun InstanceContent(
            instanceId: InstanceId,
            fallback: @Composable () -> Unit,
            layout: @Composable (StreamingModule.Ui) -> Unit,
        ) = error("Unexpected InstanceContent")

        override fun enterApp() = error("Unexpected enterApp")
        override suspend fun openInitialModule(): Boolean = error("Unexpected openInitialModule")
        override fun selectModule(moduleId: StreamingModule.Id) = error("Unexpected selectModule")
        override fun restartModule(expectedInstanceId: InstanceId) = error("Unexpected restartModule")
        override fun exit(): Boolean = error("Unexpected exit")

        override fun requestStreamStop(attempt: CaptureAttemptId, fromNotification: Boolean) {
            stopRequests.add(StopRequest(attempt, fromNotification))
        }

        override fun requestRecovery(instanceId: InstanceId, errorToken: Uuid) = error("Unexpected requestRecovery")
    }
}
