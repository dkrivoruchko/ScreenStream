package io.screenstream.mjpeg.http

import android.os.SystemClock
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.call
import io.ktor.server.engine.connector
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.server.routing.RoutingRoot
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.asByteWriteChannel
import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.networkaddress.NetworkAddress
import io.screenstream.mjpeg.MjpegCaptureSession.State.Status
import io.screenstream.mjpeg.MjpegKoinTestRule
import io.screenstream.mjpeg.http.HttpDelivery.ServerFailure
import io.screenstream.mjpeg.http.HttpDelivery.ServerState
import io.screenstream.mjpeg.http.web.WebRoutes
import io.screenstream.mjpeg.http.web.WebRoutes.WebSocketAdmission
import io.screenstream.mjpeg.network.AddressGroup
import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.settings.StreamBehaviorSettings.PostStopImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock
import java.io.IOException
import java.net.BindException
import java.net.Inet6Address
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private data class ListenerAttempt(
    val listener: ControlledHttpListener,
    val createdAtMillis: Long,
    val previousReleased: Boolean,
) {
    val cleanupFinished get() = listener.cleanupFinished
}

private class DeliveryFixture {
    val attempts = CopyOnWriteArrayList<ListenerAttempt>()
    private val created = Channel<ListenerAttempt>(Channel.UNLIMITED)
    private val requests = mutableListOf<Job>()

    @Volatile
    var onCreate: (ControlledHttpListener) -> Unit = {}

    val delivery = KtorHttpDelivery(httpTestContext()) { parent, host, port, _ ->
        val createdAt = SystemClock.elapsedRealtime()
        val previous = attempts.lastOrNull { it.listener.host == host && it.listener.port == port }
        val released = previous == null || previous.cleanupFinished.isCompleted
        ControlledHttpListener(parent, host, port).also { listener ->
            onCreate(listener)
            val attempt = ListenerAttempt(listener, createdAt, released)
            attempts += attempt
            created.trySend(attempt)
        }
    }

    fun newRequestJob(): Job = Job().also(requests::add)

    suspend fun start(access: AccessSettings = AccessSettings()): Boolean =
        delivery.start(access, PostStopImage.Placeholder, httpTestPageSettings(), byteArrayOf(1))

    suspend fun startProtected(addresses: List<AddressGroup>): Map<String, ControlledHttpListener> {
        assertTrue(start(httpTestProtectedAccessSettings()))
        delivery.configureServers(addresses, 8080)
        val listeners = List(addresses.size) { nextAttempt().listener }
        awaitListening()
        return listeners.associateBy { it.host }
    }

    suspend fun awaitListening(): List<HttpDelivery.ServerInfo> = delivery.awaitHttpInfo { info ->
        info.servers.isNotEmpty() && info.servers.all { it.state == ServerState.Listening }
    }.servers

    suspend fun nextAttempt(): ListenerAttempt = withTimeout(5.seconds) { created.receive() }

    // The owner uses IO for its timer but Android elapsed time for its retry deadline.
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    suspend fun nextRetry(after: ListenerAttempt, deadlineRequired: Boolean = true): ListenerAttempt = withTimeout(5.seconds) {
        after.cleanupFinished.await()
        var next: ListenerAttempt? = null
        while (next == null) {
            next = select {
                created.onReceive { it }
                onTimeout(25.milliseconds) {
                    ShadowSystemClock.advanceBy(25, TimeUnit.MILLISECONDS)
                    null
                }
            }
        }
        assertTrue(next.previousReleased)
        if (deadlineRequired) {
            assertTrue(next.createdAtMillis - after.listener.cleanupFinishedAtElapsedRealtimeMillis >= 250)
        }
        next
    }

    suspend fun close(expectFailure: Throwable? = null) = withContext(NonCancellable) {
        attempts.forEach {
            it.listener.startGate?.complete(Unit)
            it.listener.cleanupGate?.complete(Unit)
        }
        try {
            val result = runCatching { delivery.stopHttpTestDelivery() }
            if (expectFailure == null) result.getOrThrow() else assertHttpFailure(expectFailure, result.exceptionOrNull())
        } finally {
            requests.forEach { it.cancelAndJoin() }
        }
    }
}

private suspend fun HttpDelivery.assertNoClientsOnNextSample() {
    // The sampler runs on IO, but the sample timestamp comes from the paused Android clock.
    ShadowSystemClock.advanceBy(1, TimeUnit.MILLISECONDS)
    val afterAdmission = SystemClock.elapsedRealtime()
    val sample = awaitHttpInfo { it.sampledAtElapsedRealtimeMillis >= afterAdmission }
    assertTrue(sample.clients.isEmpty())
}

private fun twoAddresses() = listOf(httpTestAddress(), httpTestAddress("127.0.0.2"))

private suspend fun assertInvalidPlansRejected(delivery: KtorHttpDelivery, port: Int) {
    val before = delivery.info.value.servers
    for (invalidPort in listOf(0, 65_536)) {
        assertFailsWith<IllegalArgumentException> { delivery.configureServers(twoAddresses(), invalidPort) }
    }
    val duplicate = listOf(httpTestAddress(interfaceName = "edited"), httpTestAddress())
    assertFailsWith<IllegalArgumentException> { delivery.configureServers(duplicate, port) }
    assertEquals(before, delivery.info.value.servers)
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
@LooperMode(LooperMode.Mode.PAUSED)
internal class KtorHttpDeliveryTest {
    @get:Rule
    val koin = MjpegKoinTestRule()

    @Test
    fun protectedActivationSamplesOnceAndTerminalStopRejectsFurtherWork(): Unit = runBlocking {
        val delivery = KtorHttpDelivery(httpTestContext())
        try {
            assertFalse(delivery.registerCapture(newCaptureAttemptId(), Any()))
            assertFalse(delivery.updateConfiguration(AccessSettings(), PostStopImage.Placeholder, httpTestPageSettings()))
            ShadowSystemClock.advanceBy(10, TimeUnit.MILLISECONDS)
            val activatedAt = SystemClock.elapsedRealtime()
            assertTrue(delivery.start(httpTestProtectedAccessSettings(), PostStopImage.Placeholder, httpTestPageSettings(), byteArrayOf(1, 2, 3)))
            assertEquals(activatedAt, delivery.info.value.sampledAtElapsedRealtimeMillis)
            val token = checkNotNull(delivery.appliedToken)
            assertFalse(delivery.start(AccessSettings(), PostStopImage.Placeholder, httpTestPageSettings(), byteArrayOf(4)))
            assertEquals(token, delivery.appliedToken)
            assertEquals(io.screenstream.mjpeg.http.media.JpegStore.ImageKind.Logo, assertNotNull(delivery.webState.value).imageKind)
            assertTrue(delivery.info.value.servers.isEmpty())
            delivery.requestStop()
            delivery.requestStop()
            delivery.stopHttpTestDelivery()
            assertFalse(delivery.start(AccessSettings(), PostStopImage.Placeholder, httpTestPageSettings(), byteArrayOf(5)))
            assertFalse(delivery.updateConfiguration(AccessSettings(), PostStopImage.Placeholder, httpTestPageSettings()))
            assertNull(delivery.webState.value)
            assertTrue(delivery.info.value.clients.isEmpty())
            assertFalse(delivery.registerCapture(newCaptureAttemptId(), Any()))
        } finally {
            delivery.stopHttpTestDelivery()
        }
    }

    @Test
    fun plansBeforeActivationStayPendingAndCannotReopenStoppedDelivery(): Unit = runBlocking {
        val fixture = DeliveryFixture()
        val delivery = fixture.delivery
        try {
            for (port in listOf(1, 65_535)) {
                delivery.configureServers(twoAddresses(), port)
                assertTrue(delivery.info.value.servers.all { it.port == port && it.state == ServerState.Pending })
                assertInvalidPlansRejected(delivery, port)
            }
            delivery.stopHttpTestDelivery()
            delivery.configureServers(twoAddresses(), -1)
            assertTrue(delivery.info.value.servers.isEmpty())
            assertFalse(fixture.start())
            assertTrue(fixture.attempts.isEmpty())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun rejectedPlansLeaveTheCurrentListenersAvailable(): Unit = runBlocking {
        val fixture = DeliveryFixture()
        try {
            assertTrue(fixture.start())
            for (port in listOf(1, 65_535)) {
                fixture.delivery.configureServers(twoAddresses(), port)
                val before = fixture.awaitListening()
                val current = List(2) { fixture.nextAttempt().listener }
                assertInvalidPlansRejected(fixture.delivery, port)
                current.forEach { assertTrue(fixture.delivery.isListenerActive(it)) }
                // Force a new snapshot from the retained entries after the rejected metadata change.
                current.single { it.host == "127.0.0.2" }.ended.complete(Unit)
                val republished = fixture.delivery.awaitHttpInfo { it.servers.last().state is ServerState.Failed }
                assertEquals(before.first(), republished.servers.first())
                assertEquals(before.last().copy(state = ServerState.Failed(ServerFailure.IoFailure, 1)), republished.servers.last())
            }
            fixture.delivery.stopHttpTestDelivery()
            fixture.delivery.configureServers(listOf(httpTestAddress(), httpTestAddress()), -1)
            assertTrue(fixture.delivery.info.value.servers.isEmpty())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun onlyRetainedAddressesOnTheSamePortKeepTheirServerId(): Unit = runBlocking {
        val delivery = KtorHttpDelivery(httpTestContext())
        try {
            val addresses = twoAddresses()
            delivery.configureServers(addresses, 8080)
            val original = delivery.info.value.servers
            delivery.configureServers(addresses.reversed(), 8080)
            assertEquals(original.reversed(), delivery.info.value.servers)
            delivery.configureServers(listOf(addresses.first()), 8080)
            delivery.configureServers(addresses, 8080)
            assertEquals(original.first().id, delivery.info.value.servers.first().id)
            assertNotEquals(original.last().id, delivery.info.value.servers.last().id)
            val beforePort = delivery.info.value.servers.map { it.id }
            delivery.configureServers(addresses, 8081)
            assertTrue(delivery.info.value.servers.none { it.id in beforePort })
        } finally {
            delivery.stopHttpTestDelivery()
        }
    }

    @Test
    fun losingEvenASecondaryInterfaceReplacesOnlyTheSharedListener(): Unit = runBlocking {
        val fixture = DeliveryFixture()
        try {
            val addresses = twoAddresses()
            val listeners = fixture.startProtected(addresses)
            val original = fixture.delivery.info.value.servers
            val shared = listeners.getValue("127.0.0.1")
            val other = listeners.getValue("127.0.0.2")
            val cookie = checkNotNull(fixture.delivery.exchangeToken(shared, checkNotNull(fixture.delivery.appliedToken).value)).value
            val viewer = fixture.newRequestJob()
            val neighbor = fixture.newRequestJob()
            assertIs<WebSocketAdmission.Accepted>(fixture.delivery.admitWebSocket(shared, cookie, "peer", viewer))
            assertIs<WebSocketAdmission.Accepted>(fixture.delivery.admitWebSocket(other, cookie, "peer", neighbor))

            val owners = addresses.map { it.representative } + httpTestAddress(interfaceName = "lo2").representative
            fixture.delivery.configureServers(AddressGroup.groupByIp(owners, emptyMap()).values.toList(), 8080)
            assertEquals(original, fixture.delivery.info.value.servers)
            assertTrue(viewer.isActive)
            assertTrue(neighbor.isActive)

            fixture.delivery.configureServers(addresses, 8080)
            val replacement = fixture.awaitListening()
            assertNotEquals(original.first().id, replacement.first().id)
            assertEquals(original.last(), replacement.last())
            assertTrue(viewer.isCancelled)
            assertTrue(neighbor.isActive)
            assertFalse(fixture.delivery.isListenerActive(shared))
            assertTrue(fixture.delivery.isListenerActive(other))
            assertEquals(3, fixture.attempts.size)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun identicalIpv6BytesInDifferentScopesStartIndependentListeners(): Unit = runBlocking {
        val fixture = DeliveryFixture()
        try {
            val ipv6 = ByteArray(16).apply {
                this[0] = 0x20
                this[1] = 0x01
                this[15] = 1
            }
            val scoped = listOf(3, 4).map { scope ->
                NetworkAddress(Inet6Address.getByAddress(null, ipv6, scope), "scope$scope", InterfaceType.Other)
            }
            fixture.delivery.configureServers(AddressGroup.groupByIp(scoped, emptyMap()).values.toList(), 8080)
            assertTrue(fixture.start())
            val listeners = List(2) { fixture.nextAttempt().listener }
            assertEquals(scoped.map { it.ip.hostAddress }.toSet(), listeners.map { it.host }.toSet())
            assertTrue(listeners.all { it.port == 8080 })
            val servers = fixture.awaitListening()
            assertEquals(scoped.map { it.ipKey }, servers.map { it.ip })
            assertEquals(2, servers.map { it.id }.distinct().size)
        } finally {
            fixture.close()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
@LooperMode(LooperMode.Mode.PAUSED)
internal class KtorHttpAccessTest {
    @get:Rule
    val koin = MjpegKoinTestRule()

    @Test(timeout = 30_000)
    fun listenersSharePinLimitsWithoutRevokingAnAuthorizedViewer(): Unit = runBlocking {
        val fixture = DeliveryFixture()
        try {
            val listeners = fixture.startProtected(twoAddresses())
            val first = listeners.getValue("127.0.0.1")
            val second = listeners.getValue("127.0.0.2")
            val token = checkNotNull(fixture.delivery.appliedToken).value
            val cookie = checkNotNull(fixture.delivery.exchangeToken(first, token)).value
            repeat(1_024) { peer -> assertEquals(HttpAccess.PinResult.Wrong, fixture.delivery.verifyPin(first, "wrong", "peer$peer")) }
            assertEquals(HttpAccess.PinResult.Blocked(900_000), fixture.delivery.verifyPin(second, "123456", "unknown"))
            val denied = fixture.delivery.admitWebSocket(second, null, "unknown", fixture.newRequestJob())
            assertEquals(WebSocketAdmission.Denied(900_000), denied)
            repeat(3) { assertEquals(HttpAccess.PinResult.Wrong, fixture.delivery.verifyPin(second, "wrong", "peer1")) }
            assertEquals(HttpAccess.PinResult.Blocked(60_000), fixture.delivery.verifyPin(first, "wrong", "peer1"))
            assertEquals(HttpAccess.PinResult.Blocked(60_000), fixture.delivery.verifyPin(second, "123456", "peer1"))
            assertEquals(WebSocketAdmission.Denied(60_000), fixture.delivery.admitWebSocket(second, null, "unknown", fixture.newRequestJob()))
            ShadowSystemClock.advanceBy(999, TimeUnit.MILLISECONDS)
            val remaining = fixture.delivery.admitWebSocket(second, null, "peer1", fixture.newRequestJob())
            assertEquals(WebSocketAdmission.Denied(59_001), remaining)
            val authorized = assertIs<WebSocketAdmission.Accepted>(
                fixture.delivery.admitWebSocket(second, cookie, "peer1", fixture.newRequestJob()),
            )
            fixture.delivery.assertNoClientsOnNextSample()
            val known = fixture.delivery.verifyPin(second, "123456", "peer0")
            assertIs<HttpAccess.PinResult.Authorized>(known)
            assertIs<HttpAccess.PinResult.Authorized>(fixture.delivery.verifyPin(first, "123456", "unknown"))
            fixture.delivery.updateConfiguration(httpTestProtectedAccessSettings("654321"), PostStopImage.Placeholder, httpTestPageSettings())
            assertFalse(fixture.delivery.isWebSocketCurrent(second, authorized.credentialGeneration))
            assertEquals(HttpAccess.PinResult.Blocked(59_000), fixture.delivery.verifyPin(second, "654321", "peer1"))
        } finally {
            fixture.close()
        }
    }

    @Test(timeout = 30_000)
    fun inactiveWebSocketCallsAreCancelledAndRetiredListenersCannotChargePinAttempts(): Unit = runBlocking {
        val fixture = DeliveryFixture()
        try {
            val listeners = fixture.startProtected(listOf(httpTestAddress()))
            val old = listeners.getValue("127.0.0.1")
            fixture.delivery.configureServers(emptyList(), 8080)
            repeat(5) { assertNull(fixture.delivery.verifyPin(old, "wrong", "peer")) }
            assertNull(fixture.delivery.exchangeToken(old, checkNotNull(fixture.delivery.appliedToken).value))
            assertFailsWith<CancellationException> {
                fixture.delivery.admitWebSocket(old, null, "peer", fixture.newRequestJob())
            }
            fixture.delivery.configureServers(listOf(httpTestAddress(interfaceName = "lo2")), 8080)
            val current = fixture.nextAttempt().listener
            fixture.delivery.awaitHttpInfo { it.servers.single().state == ServerState.Listening }
            repeat(4) { assertEquals(HttpAccess.PinResult.Wrong, fixture.delivery.verifyPin(current, "wrong", "peer")) }
            val cookie = checkNotNull(fixture.delivery.exchangeToken(current, checkNotNull(fixture.delivery.appliedToken).value)).value
            val denied = fixture.delivery.admitWebSocket(current, "incorrect", "peer", fixture.newRequestJob())
            assertEquals(WebSocketAdmission.Denied(null), denied)
            for (ended in listOf(Job().apply { complete() }, Job().apply { cancel() })) {
                assertFailsWith<CancellationException> { fixture.delivery.admitWebSocket(current, cookie, "peer", ended) }
            }
            assertEquals(HttpAccess.PinResult.Blocked(60_000), fixture.delivery.verifyPin(current, "wrong", "peer"))
        } finally {
            fixture.close()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
@LooperMode(LooperMode.Mode.PAUSED)
internal class KtorHttpListenerLifecycleTest {
    @get:Rule
    val koin = MjpegKoinTestRule()

    @Test(timeout = 30_000)
    fun directListenerFailureMapsToItsServerState(): Unit = runBlocking {
        val failures = listOf(
            BindException("occupied") to ServerFailure.AddressUnavailable,
            CancellationException("engine bind failed", BindException("occupied")) to ServerFailure.Unknown,
            CancellationException("engine cancelled", SocketException("unavailable")) to ServerFailure.Unknown,
            SecurityException("denied") to ServerFailure.PermissionDenied,
            SocketException("unavailable") to ServerFailure.IoFailure,
            IOException("io") to ServerFailure.IoFailure,
            IllegalStateException("unknown") to ServerFailure.Unknown,
        )
        for ((cause, expected) in failures) {
            val fixture = DeliveryFixture()
            fixture.onCreate = { if (it.host == "127.0.0.1") it.startFailure = cause }
            try {
                fixture.delivery.configureServers(twoAddresses(), 8080)
                assertTrue(fixture.attempts.isEmpty())
                assertTrue(fixture.start())
                val failed = fixture.delivery.awaitHttpInfo {
                    it.servers.first().state is ServerState.Failed && it.servers.last().state == ServerState.Listening
                }
                assertEquals(expected, assertIs<ServerState.Failed>(failed.servers.first().state).reason, "Failed listener threw $cause")
                assertNull(failed.fatalCause)
            } finally {
                fixture.close()
            }
        }
    }

    @Test(timeout = 30_000)
    fun factoryFailureLeavesTheOtherAddressUsable(): Unit = runBlocking {
        val delivery = KtorHttpDelivery(httpTestContext()) { parent, host, port, _ ->
            if (host == "127.0.0.1") throw IOException("listener construction failed")
            ControlledHttpListener(parent, host, port)
        }
        try {
            delivery.configureServers(twoAddresses(), 8080)
            assertTrue(delivery.start(AccessSettings(), PostStopImage.Placeholder, httpTestPageSettings(), byteArrayOf(1)))
            val result = delivery.awaitHttpInfo {
                it.servers.first().state is ServerState.Failed && it.servers.last().state == ServerState.Listening
            }
            assertEquals(ServerState.Failed(ServerFailure.IoFailure, 1), result.servers.first().state)
            assertNull(result.fatalCause)
        } finally {
            delivery.stopHttpTestDelivery()
        }
    }

    @Test(timeout = 30_000)
    fun retryOfCurrentFailureResetsTheBudgetWithoutBypassingItsDeadline() = withExhaustedRetry { third, exhausted ->
        assertNull(withTimeoutOrNull(750.milliseconds) { nextRetry(third, deadlineRequired = false) })
        assertEquals(4, attempts.size)
        assertEquals(exhausted, delivery.info.value.servers.single())
    }

    @Test(timeout = 30_000)
    fun staleRetryAndUnchangedPlanKeepTheExhaustedFailure() = withExhaustedRetry { third, exhausted ->
        delivery.retryServer(Uuid.random())
        assertEquals(exhausted, delivery.info.value.servers.single())
        // Wake the owner without changing the plan, then advance both clock domains past another retry.
        delivery.configureServers(listOf(httpTestAddress()), 8080)
        assertNull(withTimeoutOrNull(750.milliseconds) { nextRetry(third, deadlineRequired = false) })
        assertEquals(4, attempts.size)
        assertEquals(exhausted, delivery.info.value.servers.single())
    }

    @Test(timeout = 30_000)
    fun manualRetryKeepsTheServerIdAndRestartsTheBudget() = withExhaustedRetry { third, exhausted ->
        val start = CompletableDeferred<Unit>()
        onCreate = { it.startGate = start }
        try {
            delivery.retryServer(exhausted.id)
            val pending = exhausted.copy(state = ServerState.Pending)
            assertEquals(pending, delivery.info.value.servers.single())
            // If the owner is still retiring attempt three, a new deadline can still apply.
            val recovery = nextRetry(third, deadlineRequired = false)
            withTimeout(5.seconds) { recovery.listener.startEntered.await() }
            assertEquals(pending, delivery.info.value.servers.single())
            start.complete(Unit)
            assertEquals(exhausted.id, awaitListening().single().id)
            assertEquals(5, attempts.size)
            delivery.retryServer(exhausted.id)
            recovery.listener.ended.complete(Unit)
            val ended = delivery.awaitHttpInfo { it.servers.single().state is ServerState.Failed }
            assertEquals(exhausted.copy(state = ServerState.Failed(ServerFailure.IoFailure, 1)), ended.servers.single())
        } finally {
            start.complete(Unit)
        }
    }

    private fun withExhaustedRetry(
        check: suspend DeliveryFixture.(ListenerAttempt, HttpDelivery.ServerInfo) -> Unit,
    ): Unit = runBlocking {
        val fixture = DeliveryFixture()
        try {
            val initial = fixture.startFailingServer()
            val failed = fixture.awaitFailedBind(initial, 1)
            fixture.delivery.retryServer(failed.id)
            val first = fixture.nextRetry(initial)
            assertEquals(failed, fixture.awaitFailedBind(first, 1))
            val second = fixture.nextRetry(first)
            assertEquals(failed.id, fixture.awaitFailedBind(second, 2).id)
            val third = fixture.nextRetry(second)
            val exhausted = fixture.awaitFailedBind(third, 3)
            assertEquals(failed.id, exhausted.id)
            fixture.check(third, exhausted)
        } finally {
            fixture.close()
        }
    }

    private suspend fun DeliveryFixture.startFailingServer(): ListenerAttempt {
        onCreate = { it.startFailure = BindException("occupied") }
        delivery.configureServers(listOf(httpTestAddress()), 8080)
        assertTrue(start())
        return nextAttempt()
    }

    private suspend fun DeliveryFixture.awaitFailedBind(attempt: ListenerAttempt, count: Int): HttpDelivery.ServerInfo {
        withTimeout(5.seconds) { attempt.cleanupFinished.await() }
        val server = delivery.info.value.servers.single()
        assertEquals(ServerState.Failed(ServerFailure.AddressUnavailable, count), server.state)
        return server
    }

    @Test(timeout = 30_000)
    fun losingAnOwnerDuringBackoffStartsANewServerImmediately() = assertFreshBudgetAfterOwnerLoss(1)

    @Test(timeout = 30_000)
    fun losingAnOwnerAfterExhaustionStartsANewServerImmediately() = assertFreshBudgetAfterOwnerLoss(3)

    private fun assertFreshBudgetAfterOwnerLoss(failures: Int): Unit = runBlocking {
        val fixture = DeliveryFixture()
        try {
            var attempt = fixture.startFailingServer()
            repeat(failures - 1) { attempt = fixture.nextRetry(attempt) }
            val failed = fixture.awaitFailedBind(attempt, failures)
            val original = httpTestAddress()
            val owners = listOf(original.representative, httpTestAddress(interfaceName = "lo2").representative)
            val shared = AddressGroup.groupByIp(owners, emptyMap()).values.single()
            fixture.delivery.configureServers(listOf(shared), 8080)
            assertEquals(failed, fixture.delivery.info.value.servers.single())

            val withdrawnAt = SystemClock.elapsedRealtime()
            fixture.delivery.configureServers(listOf(original), 8080)
            val replacementId = fixture.delivery.info.value.servers.single().id
            assertNotEquals(failed.id, replacementId)
            // No Android clock advancement. The new incarnation must not inherit the retry deadline.
            val first = fixture.nextAttempt()
            assertTrue(first.previousReleased)
            assertEquals(withdrawnAt, first.createdAtMillis)
            assertEquals(replacementId, fixture.awaitFailedBind(first, 1).id)
            val second = fixture.nextRetry(first)
            assertEquals(replacementId, fixture.awaitFailedBind(second, 2).id)
            val third = fixture.nextRetry(second)
            assertEquals(replacementId, fixture.awaitFailedBind(third, 3).id)
            assertEquals(failures + 3, fixture.attempts.size)
        } finally {
            fixture.close()
        }
    }

    @Test(timeout = 30_000)
    fun listenerTerminationCancelsOnlyItsSocketsAndRetryKeepsTheGeneration(): Unit = runBlocking {
        val fixture = DeliveryFixture()
        val delivery = fixture.delivery
        try {
            val listeners = fixture.startProtected(twoAddresses())
            val old = listeners.getValue("127.0.0.1")
            val other = listeners.getValue("127.0.0.2")
            val initial = fixture.attempts.single { it.listener === old }
            val ip = httpTestAddress().ip
            val serverId = delivery.info.value.servers.single { it.ip == ip }.id
            val cookie = checkNotNull(delivery.exchangeToken(old, checkNotNull(delivery.appliedToken).value)).value
            val socket = fixture.newRequestJob()
            val neighbor = fixture.newRequestJob()
            val admission = assertIs<WebSocketAdmission.Accepted>(delivery.admitWebSocket(old, cookie, "peer", socket))
            assertEquals(admission, delivery.admitWebSocket(other, cookie, "peer", neighbor))

            old.ended.complete(Unit)
            withTimeout(5.seconds) { old.cleanupEntered.await() }
            assertTrue(socket.isCancelled)
            assertFalse(delivery.isWebSocketCurrent(old, admission.credentialGeneration))
            assertTrue(neighbor.isActive)

            val replacement = fixture.nextRetry(initial).listener
            assertEquals(serverId, fixture.awaitListening().single { it.ip == ip }.id)
            assertFailsWith<CancellationException> { delivery.admitWebSocket(old, cookie, "peer", fixture.newRequestJob()) }
            assertEquals(admission, delivery.admitWebSocket(replacement, cookie, "peer", fixture.newRequestJob()))
            assertTrue(delivery.isWebSocketCurrent(replacement, admission.credentialGeneration))
            assertTrue(neighbor.isActive)
        } finally {
            fixture.close()
        }
    }

    @Test(timeout = 30_000)
    fun sameSocketBindsOnlyTheLatestPlanAfterThePreviousOwnerReleasesIt(): Unit = runBlocking {
        val fixture = DeliveryFixture()
        val cleanup = CompletableDeferred<Unit>()
        fixture.onCreate = { if (fixture.attempts.isEmpty()) it.cleanupGate = cleanup }
        try {
            fixture.delivery.configureServers(listOf(httpTestAddress()), 8080)
            assertTrue(fixture.start())
            val old = fixture.nextAttempt()
            fixture.delivery.awaitHttpInfo { it.servers.single().state == ServerState.Listening }
            fixture.delivery.configureServers(emptyList(), 8080)
            old.listener.cleanupEntered.await()
            fixture.delivery.configureServers(listOf(httpTestAddress(interfaceName = "lo2")), 8080)
            val skipped = fixture.delivery.info.value.servers.single().id
            fixture.delivery.configureServers(emptyList(), 8080)
            fixture.delivery.configureServers(listOf(httpTestAddress(interfaceName = "lo3")), 8080)
            val latest = fixture.delivery.info.value.servers.single().id
            fixture.delivery.retryServer(skipped)
            cleanup.complete(Unit)
            val successor = fixture.nextAttempt()
            assertTrue(successor.previousReleased)
            val listening = fixture.awaitListening().single()
            assertEquals(latest, listening.id)
            assertNotEquals(skipped, listening.id)
            assertTrue(fixture.delivery.isListenerActive(successor.listener))
            assertFalse(fixture.delivery.isListenerActive(old.listener))
            assertTrue(successor.listener !== old.listener)
            fixture.delivery.stopHttpTestDelivery()
            assertTrue(successor.cleanupFinished.isCompleted)
            assertEquals(2, fixture.attempts.size)
        } finally {
            cleanup.complete(Unit)
            fixture.close()
        }
    }

    @Test(timeout = 30_000)
    fun replacingABindingListenerRevokesItsAccessBeforeALateSuccessOrFailure(): Unit = runBlocking {
        for (lateFailure in listOf(null, IOException("obsolete start"))) {
            val fixture = DeliveryFixture()
            val delivery = fixture.delivery
            val start = CompletableDeferred<Unit>()
            fixture.onCreate = {
                if (it.port == 8080) {
                    it.startGate = start
                    it.startFailure = lateFailure
                }
            }
            try {
                delivery.configureServers(listOf(httpTestAddress()), 8080)
                assertTrue(fixture.start(httpTestProtectedAccessSettings()))
                val old = fixture.nextAttempt().listener
                old.startEntered.await()
                assertEquals(ServerState.Pending, delivery.info.value.servers.single().state)
                val token = assertNotNull(delivery.appliedToken).value
                val cookie = assertNotNull(delivery.exchangeToken(old, token)).value
                val socket = fixture.newRequestJob()
                val accepted = assertIs<WebSocketAdmission.Accepted>(delivery.admitWebSocket(old, cookie, "peer", socket))
                assertTrue(delivery.isWebSocketCurrent(old, accepted.credentialGeneration))
                delivery.configureServers(listOf(httpTestAddress()), 8081)
                assertEquals(8081, delivery.info.value.servers.single().port)
                assertTrue(socket.isCancelled)
                assertFalse(delivery.isWebSocketCurrent(old, accepted.credentialGeneration))
                assertNull(delivery.exchangeToken(old, token))
                val next = fixture.nextAttempt().listener
                val current = fixture.awaitListening().single()
                assertEquals(cookie, delivery.exchangeToken(next, token)?.value)
                start.complete(Unit)
                old.cleanupFinished.await()
                assertEquals(current, delivery.info.value.servers.single())
                assertTrue(delivery.isListenerActive(next))
            } finally {
                start.complete(Unit)
                fixture.close()
            }
        }
    }

    @Test(timeout = 30_000)
    fun cancellingTheCallerAfterPlanAcceptanceDoesNotCancelItsListener(): Unit = runBlocking {
        val fixture = DeliveryFixture()
        val start = CompletableDeferred<Unit>()
        fixture.onCreate = { it.startGate = start }
        try {
            assertTrue(fixture.start())
            val caller = launch {
                fixture.delivery.configureServers(listOf(httpTestAddress()), 8080)
                kotlinx.coroutines.awaitCancellation()
            }
            try {
                val listener = fixture.nextAttempt().listener
                listener.startEntered.await()
                caller.cancelAndJoin()
                start.complete(Unit)
                assertEquals(8080, fixture.awaitListening().single().port)
                assertTrue(fixture.delivery.isListenerActive(listener))
            } finally {
                caller.cancel()
            }
        } finally {
            start.complete(Unit)
            fixture.close()
        }
    }

    @Test(timeout = 30_000)
    fun oneCancelledWaiterCannotAbandonTerminalCleanupOrReopenAdmission(): Unit = runBlocking {
        val fixture = DeliveryFixture()
        val cleanup = CompletableDeferred<Unit>()
        fixture.onCreate = { it.cleanupGate = cleanup }
        try {
            fixture.delivery.configureServers(listOf(httpTestAddress()), 8080)
            assertTrue(fixture.start())
            val physical = fixture.nextAttempt()
            fixture.delivery.awaitHttpInfo { it.servers.single().state == ServerState.Listening }
            val id = fixture.delivery.info.value.servers.single().id
            val socket = fixture.newRequestJob()
            assertIs<WebSocketAdmission.Accepted>(fixture.delivery.admitWebSocket(physical.listener, null, "peer", socket))
            val before = fixture.delivery.info.value.sampledAtElapsedRealtimeMillis
            fixture.delivery.requestStop()
            fixture.delivery.requestStop()
            assertTrue(socket.isCancelled)
            assertFalse(fixture.delivery.isListenerActive(physical.listener))
            fixture.delivery.retryServer(id)
            physical.listener.cleanupEntered.await()
            val first = async(start = CoroutineStart.UNDISPATCHED) { fixture.delivery.stop() }
            val second = async(start = CoroutineStart.UNDISPATCHED) { fixture.delivery.stop() }
            first.cancelAndJoin()
            assertTrue(fixture.delivery.info.value.servers.isEmpty())
            assertTrue(fixture.delivery.info.value.clients.isEmpty())
            assertNull(fixture.delivery.webState.value)
            assertFalse(second.isCompleted)
            fixture.delivery.configureServers(listOf(httpTestAddress()), -1)
            assertFalse(fixture.start())
            ShadowSystemClock.advanceBy(100, TimeUnit.MILLISECONDS)
            cleanup.complete(Unit)
            withTimeout(5.seconds) { second.await() }
            assertTrue(physical.listener.cleanupFinished.isCompleted)
            assertTrue(fixture.delivery.info.value.sampledAtElapsedRealtimeMillis >= physical.listener.cleanupFinishedAtElapsedRealtimeMillis)
            assertTrue(fixture.delivery.info.value.sampledAtElapsedRealtimeMillis > before)
        } finally {
            cleanup.complete(Unit)
            fixture.close()
        }
    }

    @Test(timeout = 30_000)
    fun failedCleanupPreventsRebindAndStillWaitsForTheOtherAddress(): Unit = runBlocking {
        val fixture = DeliveryFixture()
        val failure = IOException("cleanup failed")
        val held = CompletableDeferred<Unit>()
        fixture.onCreate = {
            if (it.host == "127.0.0.1") it.cleanupFailure = failure else it.cleanupGate = held
        }
        try {
            fixture.delivery.configureServers(twoAddresses(), 8080)
            assertTrue(fixture.start())
            val first = fixture.nextAttempt()
            val second = fixture.nextAttempt()
            fixture.awaitListening()
            fixture.delivery.configureServers(listOf(httpTestAddress(interfaceName = "lo3"), httpTestAddress("127.0.0.2")), 8080)
            fixture.delivery.awaitHttpInfo { it.fatalCause != null && it.servers.isEmpty() }
            assertSame(failure, fixture.delivery.info.value.fatalCause)
            assertTrue(fixture.delivery.info.value.servers.isEmpty())
            val other = if (first.listener.host == "127.0.0.1") second else first
            other.listener.cleanupEntered.await()
            val waiter = async(start = CoroutineStart.UNDISPATCHED) { runCatching { fixture.delivery.stop() } }
            assertFalse(waiter.isCompleted)
            assertEquals(2, fixture.attempts.size)
            held.complete(Unit)
            assertHttpFailure(failure, withTimeout(5.seconds) { waiter.await() }.exceptionOrNull())
            assertTrue(other.listener.cleanupFinished.isCompleted)
        } finally {
            held.complete(Unit)
            fixture.close(expectFailure = failure)
        }
    }

    @Test(timeout = 30_000)
    fun stopReportsCleanupOutcomeWithoutOverwritingTheOriginalWorkerFailure(): Unit = runBlocking {
        for (failCleanup in listOf(false, true)) {
            val fixture = DeliveryFixture()
            val fatal = AssertionError("operational failure")
            val cleanupFailure = IOException("cleanup failed later")
            val releaseCleanup = CompletableDeferred<Unit>()
            fixture.onCreate = {
                if (it.host == "127.0.0.2") {
                    it.cleanupGate = releaseCleanup
                    if (failCleanup) it.cleanupFailure = cleanupFailure
                }
            }
            try {
                fixture.delivery.configureServers(twoAddresses(), 8080)
                assertTrue(fixture.start())
                val listenerAttempts = listOf(fixture.nextAttempt(), fixture.nextAttempt())
                fixture.awaitListening()
                val failing = listenerAttempts.single { it.listener.host == "127.0.0.1" }.listener
                failing.terminationFailure = fatal
                failing.ended.complete(Unit)
                fixture.delivery.awaitHttpInfo { it.fatalCause != null }
                assertSame(fatal, fixture.delivery.info.value.fatalCause)
                listenerAttempts.single { it.listener.host == "127.0.0.2" }.listener.cleanupEntered.await()
                releaseCleanup.complete(Unit)
                val outcome = runCatching { withTimeout(5.seconds) { fixture.delivery.stop() } }
                if (failCleanup) assertHttpFailure(cleanupFailure, outcome.exceptionOrNull()) else assertTrue(outcome.isSuccess)
                assertSame(fatal, fixture.delivery.info.value.fatalCause)
            } finally {
                releaseCleanup.complete(Unit)
                fixture.close(if (failCleanup) cleanupFailure else null)
            }
        }
    }

    @Test(timeout = 30_000)
    fun listenerFailureClosesAdmissionBeforeItsOwnCleanupAndSurvivesCleanupFailure(): Unit = runBlocking {
        val fixture = DeliveryFixture()
        val fatal = AssertionError("listener failed")
        val cleanupFailure = IOException("same listener cleanup failed")
        val release = CompletableDeferred<Unit>()
        fixture.onCreate = {
            if (it.host == "127.0.0.1") {
                it.terminationFailure = fatal
                it.cleanupGate = release
                it.cleanupFailure = cleanupFailure
            }
        }
        try {
            val listeners = fixture.startProtected(twoAddresses())
            val failing = listeners.getValue("127.0.0.1")
            val other = listeners.getValue("127.0.0.2")
            failing.ended.complete(Unit)
            withTimeout(5.seconds) { failing.cleanupEntered.await() }
            val held = fixture.delivery.info.value
            val accepting = fixture.delivery.isListenerActive(other)
            val stop = async(start = CoroutineStart.UNDISPATCHED) { runCatching { fixture.delivery.stop() } }
            assertFalse(stop.isCompleted)
            release.complete(Unit)
            assertHttpFailure(cleanupFailure, withTimeout(5.seconds) { stop.await() }.exceptionOrNull())
            assertSame(fatal, fixture.delivery.info.value.fatalCause)
            assertSame(fatal, held.fatalCause)
            assertTrue(held.servers.isEmpty())
            assertFalse(accepting)
        } finally {
            release.complete(Unit)
            fixture.close(expectFailure = cleanupFailure)
        }
    }

    @Test(timeout = 30_000)
    fun retryDuringCleanupWaitsForReleaseAndTheNextRetryDeadline(): Unit = runBlocking {
        val fixture = DeliveryFixture()
        val release = CompletableDeferred<Unit>()
        fixture.onCreate = {
            if (fixture.attempts.isEmpty()) {
                it.startFailure = BindException("occupied")
                it.cleanupGate = release
            }
        }
        try {
            fixture.delivery.configureServers(listOf(httpTestAddress()), 8080)
            assertTrue(fixture.start())
            val first = fixture.nextAttempt()
            first.listener.cleanupEntered.await()
            val id = fixture.delivery.info.value.servers.single().id
            fixture.delivery.retryServer(id)
            fixture.delivery.retryServer(id)
            assertEquals(ServerState.Pending, fixture.delivery.info.value.servers.single().state)
            release.complete(Unit)
            fixture.nextRetry(first)
            val ready = fixture.delivery.awaitHttpInfo { it.servers.single().state == ServerState.Listening }
            assertEquals(id, ready.servers.single().id)
        } finally {
            release.complete(Unit)
            fixture.close()
        }
    }

    @Test(timeout = 30_000)
    fun replacementAndStopBothDiscardAListenerStillUnderConstruction(): Unit = runBlocking {
        for (stop in listOf(false, true)) {
            val fixture = DeliveryFixture()
            val entered = CompletableDeferred<ControlledHttpListener>()
            val release = CountDownLatch(1)
            fixture.onCreate = {
                if (it.port == 8080) {
                    entered.complete(it)
                    check(release.await(5, TimeUnit.SECONDS))
                }
            }
            try {
                fixture.delivery.configureServers(listOf(httpTestAddress()), 8080)
                assertTrue(fixture.start())
                val constructing = withTimeout(5.seconds) { entered.await() }
                assertFalse(fixture.delivery.isListenerActive(constructing))
                if (stop) fixture.delivery.requestStop() else fixture.delivery.configureServers(listOf(httpTestAddress()), 8081)
                val successor = if (stop) null else fixture.nextAttempt()
                val ready = if (stop) null else fixture.delivery.awaitHttpInfo { it.servers.single().state == ServerState.Listening }.servers.single()
                release.countDown()
                withTimeout(5.seconds) { constructing.cleanupFinished.await() }
                assertFalse(fixture.delivery.isListenerActive(constructing))
                if (stop) assertTrue(fixture.delivery.info.value.servers.isEmpty()) else {
                    assertEquals(ready, fixture.delivery.info.value.servers.single())
                    assertTrue(fixture.delivery.isListenerActive(checkNotNull(successor).listener))
                }
            } finally {
                release.countDown()
                fixture.close()
            }
        }
    }

    @Test(timeout = 30_000)
    fun failedStopRequestDoesNotAbandonTheRemainingListeners(): Unit = runBlocking {
        val failure = IOException("stop request failed")
        val fixture = DeliveryFixture()
        fixture.onCreate = { if (it.host == "127.0.0.1") it.stopFailure = failure }
        try {
            fixture.delivery.configureServers(twoAddresses(), 8080)
            assertTrue(fixture.start())
            fixture.awaitListening()
            val other = fixture.attempts.single { it.listener.host == "127.0.0.2" }.listener
            val socketJob = fixture.newRequestJob()
            assertIs<WebSocketAdmission.Accepted>(fixture.delivery.admitWebSocket(other, null, "peer", socketJob))
            fixture.delivery.requestStop()
            assertTrue(socketJob.isCancelled)
            val result = runCatching { fixture.delivery.stopHttpTestDelivery() }
            assertHttpFailure(failure, result.exceptionOrNull())
            assertSame(failure, fixture.delivery.info.value.fatalCause)
            assertEquals(2, fixture.attempts.count { it.cleanupFinished.isCompleted })
        } finally {
            fixture.close(expectFailure = failure)
        }
    }

    @Test(timeout = 30_000)
    fun failedPlanCutoffStopsDeliveryAndPropagatesTheCleanupFailure(): Unit = runBlocking {
        val failure = IOException("listener cutoff failed")
        val fixture = DeliveryFixture()
        fixture.onCreate = { if (it.host == "127.0.0.1") it.stopFailure = failure }
        try {
            val addresses = twoAddresses()
            fixture.delivery.configureServers(addresses, 8080)
            assertTrue(fixture.start())
            fixture.awaitListening()
            val other = fixture.attempts.single { it.listener.host == "127.0.0.2" }
            val cutoff = assertFailsWith<IOException> {
                fixture.delivery.configureServers(listOf(addresses.last()), 8080)
            }
            assertHttpFailure(failure, cutoff)
            assertSame(failure, fixture.delivery.info.value.fatalCause)
            assertTrue(fixture.delivery.info.value.servers.isEmpty())
            // The failed plan change itself must retire the remaining listener.
            withTimeout(5.seconds) { other.cleanupFinished.await() }
            val stopped = runCatching { fixture.delivery.stopHttpTestDelivery() }
            assertHttpFailure(failure, stopped.exceptionOrNull())
            assertEquals(2, fixture.attempts.count { it.cleanupFinished.isCompleted })
        } finally {
            fixture.close(expectFailure = failure)
        }
    }

    @Test(timeout = 30_000)
    fun completedResponseStaysActiveUntilItsCallEnds(): Unit = runBlocking {
        val fixture = DeliveryFixture()
        try {
            val sample = fixture.completeOneJpeg { job, active ->
                assertTrue(job.isActive)
                assertEquals(HttpDelivery.ClientInfo.State.Active, active.clients.single().state)
                assertEquals(1L, active.completedJpegs)
                assertEquals(1L, active.completedJpegBytes)
            }
            assertEquals(1L, sample.completedJpegBytes)
            assertTrue(sample.hasConsumer)
            ShadowSystemClock.advanceBy(2_000, TimeUnit.MILLISECONDS)
            fixture.delivery.awaitHttpInfo { it.clients.singleOrNull()?.state == HttpDelivery.ClientInfo.State.Disconnected }
        } finally {
            fixture.close()
        }
    }

    @Test(timeout = 30_000)
    fun serverEditsKeepTheSampleAndCredentialRotationClearsClients(): Unit = runBlocking {
        val fixture = DeliveryFixture()
        try {
            val sample = fixture.completeOneJpeg()
            // Subscribe before advancing Android time. Capture both synchronous edits on the publishing
            // sampler's turn, so a delayed test thread cannot accidentally observe the next IO tick.
            val edits = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                val disconnected = fixture.delivery.awaitHttpInfo {
                    it.clients.singleOrNull()?.state == HttpDelivery.ClientInfo.State.Disconnected
                }
                ShadowSystemClock.advanceBy(1, TimeUnit.MILLISECONDS)
                fixture.delivery.configureServers(twoAddresses().reversed(), 8080)
                val control = fixture.delivery.info.value
                fixture.delivery.updateConfiguration(httpTestProtectedAccessSettings(), PostStopImage.Placeholder, httpTestPageSettings())
                Triple(disconnected, control, fixture.delivery.info.value)
            }
            ShadowSystemClock.advanceBy(2_000, TimeUnit.MILLISECONDS)
            val (disconnected, control, rotation) = edits.await()
            assertEquals(disconnected.servers.reversed(), control.servers)
            assertEquals(disconnected.clients, control.clients)
            assertEquals(sample.completedJpegs, control.completedJpegs)
            assertEquals(sample.completedJpegBytes, control.completedJpegBytes)
            assertEquals(disconnected.sampledAtElapsedRealtimeMillis, control.sampledAtElapsedRealtimeMillis)
            assertTrue(rotation.clients.isEmpty())
            assertEquals(1L, rotation.completedJpegs)
            assertEquals(1L, rotation.completedJpegBytes)
            assertEquals(disconnected.sampledAtElapsedRealtimeMillis, rotation.sampledAtElapsedRealtimeMillis)
        } finally {
            fixture.close()
        }
    }

    @Test(timeout = 30_000)
    fun fatalCutoffKeepsTheLastSampleUntilCleanup(): Unit = runBlocking {
        val fixture = DeliveryFixture()
        val cleanup = CompletableDeferred<Unit>()
        fixture.onCreate = { if (it.host == "127.0.0.2") it.cleanupGate = cleanup }
        try {
            fixture.completeOneJpeg()
            val physical = fixture.attempts
            val first = physical.single { it.listener.host == "127.0.0.1" }
            // Shutdown clears web state under the control monitor before publishing cutoff. Advance
            // time there, when the periodic sampler can no longer race a failure-specific resample.
            assertNotNull(fixture.delivery.webState.value)
            val beforeCutoff = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                fixture.delivery.webState.first { it == null }
                val previous = fixture.delivery.info.value
                check(previous.fatalCause == null && previous.servers.isNotEmpty()) { "Missed the pre-cutoff sample" }
                ShadowSystemClock.advanceBy(1, TimeUnit.MILLISECONDS)
                previous.sampledAtElapsedRealtimeMillis
            }
            val fatal = AssertionError("terminal operational failure")
            first.listener.terminationFailure = fatal
            first.listener.ended.complete(Unit)
            val lastSampleAt = withTimeout(5.seconds) { beforeCutoff.await() }
            val cutoff = fixture.delivery.awaitHttpInfo { it.fatalCause != null && it.servers.isEmpty() }
            assertSame(fatal, cutoff.fatalCause)
            assertTrue(lastSampleAt < SystemClock.elapsedRealtime())
            assertEquals(lastSampleAt, cutoff.sampledAtElapsedRealtimeMillis)
            assertEquals(1L, cutoff.completedJpegBytes)
            withTimeout(5.seconds) { physical.single { it.listener.host == "127.0.0.2" }.listener.cleanupEntered.await() }
            ShadowSystemClock.advanceBy(100, TimeUnit.MILLISECONDS)
            cleanup.complete(Unit)
            fixture.delivery.stopHttpTestDelivery()
            assertEquals(1L, fixture.delivery.info.value.completedJpegs)
            assertTrue(fixture.delivery.info.value.sampledAtElapsedRealtimeMillis > cutoff.sampledAtElapsedRealtimeMillis)
        } finally {
            cleanup.complete(Unit)
            fixture.close()
        }
    }

    private suspend fun DeliveryFixture.completeOneJpeg(
        whileActive: (Job, HttpDelivery.Info) -> Unit = { _, _ -> },
    ): HttpDelivery.Info {
        delivery.configureServers(twoAddresses(), 8080)
        assertTrue(start())
        val physical = listOf(nextAttempt(), nextAttempt())
        awaitListening()
        val first = physical.single { it.listener.host == "127.0.0.1" }
        testApplication {
            val bodyWritten = CompletableDeferred<Job>()
            val releaseCall = CompletableDeferred<Unit>()
            application {
                sendPipeline.intercept(ApplicationSendPipeline.After) {
                    val content = subject
                    if (content is OutgoingContent.WriteChannelContent) {
                        val bytes = Buffer()
                        content.writeTo(bytes.asByteWriteChannel())
                        val body = bytes.readByteArray()
                        assertEquals(1L, content.contentLength)
                        assertEquals(1, body.size)
                        proceedWith(io.ktor.http.content.ByteArrayContent(body, content.contentType, content.status))
                    }
                }
                routing {
                    get("/") {
                        delivery.respondMedia(call, first.listener, HttpDelivery.MediaFormat.Jpeg, null, null)
                        bodyWritten.complete(call.coroutineContext.job)
                        releaseCall.await()
                    }
                }
            }
            coroutineScope {
                val response = async { client.get("/").body<ByteArray>() }
                val callJob = try {
                    val job = withTimeout(5.seconds) { bodyWritten.await() }
                    // Early retirement at writer return would already have expired this row.
                    ShadowSystemClock.advanceBy(7_001, TimeUnit.MILLISECONDS)
                    val observedAt = SystemClock.elapsedRealtime()
                    val active = delivery.awaitHttpInfo { it.sampledAtElapsedRealtimeMillis >= observedAt }
                    whileActive(job, active)
                    job
                } finally {
                    releaseCall.complete(Unit)
                }
                withTimeout(5.seconds) {
                    assertContentEquals(byteArrayOf(1), response.await())
                    callJob.join()
                }
            }
        }
        return delivery.awaitHttpInfo { it.completedJpegs == 1L && it.clients.isNotEmpty() }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
@LooperMode(LooperMode.Mode.PAUSED)
internal class KtorHttpCredentialRotationTest {
    @get:Rule
    val koin = MjpegKoinTestRule()

    @Test(timeout = 45_000)
    fun rotationRetiresReadersButAllowsAnAcquiredFrameToFinishOnce() {
        val protectedAccess = httpTestProtectedAccessSettings()
        for ((before, after) in listOf(
            protectedAccess to httpTestProtectedAccessSettings("654321"),
            protectedAccess to AccessSettings(),
            AccessSettings() to protectedAccess,
        )) testApplication {
            engine {
                connector {
                    host = "127.0.0.1"
                    port = 8080
                }
            }
            val fixture = DeliveryFixture()
            val delivery = fixture.delivery
            val acquiredDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
            val waitingDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
            val releaseAcquiredPayload = CompletableDeferred<Unit>()
            val initialHandoffEntered = CompletableDeferred<Unit>()
            val releaseInitialHandoff = CompletableDeferred<Unit>()
            val initialWriteCancelled = CompletableDeferred<Unit>()
            val acquiredOutput = RecordingMediaOutput(releaseAcquiredPayload)
            val waitingOutput = RecordingMediaOutput()
            val initialOutput = RecordingMediaOutput()
            val freshOutput = RecordingMediaOutput()
            val socketJob = fixture.newRequestJob()
            val outputs = mapOf(
                "acquired" to acquiredOutput,
                "waiting" to waitingOutput,
                "initial" to initialOutput,
                "fresh" to freshOutput,
            )
            val completed = (outputs.keys + "socket").associateWith { CompletableDeferred<Unit>() }
            val image = ByteArray(16_384) { (it % 251).toByte() }
            var initialContentLength: Long? = null
            try {
                assertTrue(fixture.start(before))
                delivery.configureServers(listOf(httpTestAddress()), 8080)
                val listener = fixture.nextAttempt().listener
                fixture.awaitListening()
                val attempt = newCaptureAttemptId()
                val generation = Any()
                assertTrue(delivery.registerCapture(attempt, generation))
                delivery.updateCaptureStatus(attempt, Status.Active, generation)
                lateinit var original: ByteArray
                delivery.offerJpeg(generation, image.size) {
                    original = it
                    image.copyInto(it)
                }
                val token = delivery.appliedToken?.value
                val initialQuery = token?.let { "&token=$it" }.orEmpty()
                val cookie = token?.let { checkNotNull(delivery.exchangeToken(listener, it)).value }
                application {
                    monitor.subscribe(RoutingRoot.RoutingCallStarted) { routingCall: io.ktor.server.routing.RoutingCall ->
                        val key = routingCall.request.queryParameters["case"]
                        if (key != null) checkNotNull(routingCall.coroutineContext[Job]).invokeOnCompletion {
                            completed.getValue(key).complete(Unit)
                        }
                    }
                    sendPipeline.intercept(ApplicationSendPipeline.After) {
                        val content = subject
                        val key = call.request.queryParameters["case"]
                        val output = key?.let(outputs::get)
                        if (content is OutgoingContent.WriteChannelContent && output != null) {
                            if (key == "initial") {
                                initialContentLength = content.contentLength
                                initialHandoffEntered.complete(Unit)
                                releaseInitialHandoff.await()
                            }
                            val dispatcher = if (key == "waiting") waitingDispatcher else acquiredDispatcher
                            try {
                                withContext(dispatcher) { content.writeTo(output.channel) }
                            } catch (cause: CancellationException) {
                                if (key != "initial") throw cause
                                initialWriteCancelled.complete(Unit)
                            }
                            proceedWith(object : OutgoingContent.NoContent() {
                                override val status = HttpStatusCode.NoContent
                            })
                        }
                    }
                    WebRoutes(httpTestContext(), delivery).installRoutes(this, listener)
                }
                socketJob.invokeOnCompletion { completed.getValue("socket").complete(Unit) }
                val socketAdmission = assertIs<WebSocketAdmission.Accepted>(
                    delivery.admitWebSocket(listener, cookie, "127.0.0.1", socketJob),
                )
                val admittedGeneration = socketAdmission.credentialGeneration
                assertTrue(delivery.isWebSocketCurrent(listener, admittedGeneration))
                coroutineScope {
                    try {
                        val acquiredCall = async(Dispatchers.IO) {
                            client.get("http://127.0.0.1:8080/mjpeg?case=acquired$initialQuery") { header(HttpHeaders.Host, "127.0.0.1:8080") }
                        }
                        withTimeout(5.seconds) { acquiredOutput.held.await() }
                        assertEquals(
                            "--screenstream-jpeg\r\nContent-Type: image/jpeg\r\nContent-Length: ${image.size}\r\n\r\n",
                            acquiredOutput.bytes().decodeToString(),
                        )
                        val initialCall = async(Dispatchers.IO) {
                            client.get("http://127.0.0.1:8080/jpeg?case=initial$initialQuery") { header(HttpHeaders.Host, "127.0.0.1:8080") }
                        }
                        withTimeout(5.seconds) { initialHandoffEntered.await() }
                        val waitingCall = async(Dispatchers.IO) {
                            client.get("http://127.0.0.1:8080/mjpeg?case=waiting$initialQuery") { header(HttpHeaders.Host, "127.0.0.1:8080") }
                        }
                        withTimeout(5.seconds) { waitingOutput.firstFlushed.await() }
                        withContext(waitingDispatcher) { assertFalse(waitingCall.isCompleted) }
                        assertEquals(image.size.toLong(), initialContentLength)
                        val nextFrame = ByteArray(image.size) { 30 }
                        assertTrue(delivery.updateConfiguration(after, PostStopImage.Placeholder, httpTestPageSettings("Successor state")))
                        // Replace the selected image, then give the pool a chance to reuse its storage.
                        delivery.offerJpeg(generation, image.size) { it.fill(10) }
                        delivery.offerJpeg(generation, nextFrame.size) {
                            assertNotSame(original, it)
                            nextFrame.copyInto(it)
                        }
                        assertTrue(delivery.info.value.clients.isEmpty())
                        withTimeout(5.seconds) { completed.getValue("socket").await() }
                        assertTrue(socketJob.isCancelled)
                        assertFalse(delivery.isWebSocketCurrent(listener, admittedGeneration))
                        assertFalse(acquiredCall.isCompleted)
                        releaseInitialHandoff.complete(Unit)
                        releaseAcquiredPayload.complete(Unit)
                        withTimeout(5.seconds) {
                            acquiredCall.await()
                            initialCall.await()
                            waitingCall.await()
                            for (key in listOf("acquired", "initial", "waiting")) completed.getValue(key).await()
                        }
                        assertContentEquals(byteArrayOf(), initialOutput.bytes())
                        withTimeout(5.seconds) { initialWriteCancelled.await() }
                        for (output in listOf(acquiredOutput, waitingOutput)) {
                            val stream = output.bytes().inputStream()
                            assertContentEquals(image, MultipartReader(stream).nextPart())
                            assertEquals(-1, stream.read())
                        }
                        // Require a sample after the old calls retire, before a new request can create a row.
                        ShadowSystemClock.advanceBy(1, TimeUnit.MILLISECONDS)
                        val settledAt = SystemClock.elapsedRealtime()
                        val settled = delivery.awaitHttpInfo { it.sampledAtElapsedRealtimeMillis >= settledAt }
                        assertEquals(2L, settled.completedJpegs)
                        assertEquals(2L * image.size, settled.completedJpegBytes)
                        assertTrue(settled.clients.isEmpty())

                        val query = delivery.appliedToken?.value?.let { "&token=$it" }.orEmpty()
                        client.get("http://127.0.0.1:8080/jpeg?case=fresh$query") { header(HttpHeaders.Host, "127.0.0.1:8080") }
                        withTimeout(5.seconds) { completed.getValue("fresh").await() }
                        assertContentEquals(nextFrame, freshOutput.bytes())
                        delivery.stopHttpTestDelivery()
                        assertEquals(3L, delivery.info.value.completedJpegs)
                        assertEquals(image.size * 2L + nextFrame.size, delivery.info.value.completedJpegBytes)
                    } finally {
                        // Release blocked writers before coroutineScope waits for the children.
                        releaseInitialHandoff.complete(Unit)
                        releaseAcquiredPayload.complete(Unit)
                    }
                }
            } finally {
                releaseInitialHandoff.complete(Unit)
                releaseAcquiredPayload.complete(Unit)
                try {
                    fixture.close()
                } finally {
                    acquiredDispatcher.close()
                    waitingDispatcher.close()
                }
            }
        }
    }

    private class RecordingMediaOutput(private val releasePayload: CompletableDeferred<Unit>? = null) {
        val held = CompletableDeferred<Unit>()
        val firstFlushed = CompletableDeferred<Unit>()
        private val recorded = Buffer()
        private val buffered = recorded.asByteWriteChannel()
        val channel = object : ByteWriteChannel by buffered {
            // The first automatic flush writes the delimiter, the second the headers while the lease is held.
            override val autoFlush = releasePayload != null

            override suspend fun flush() {
                buffered.flush()
                if (releasePayload != null && firstFlushed.isCompleted && held.complete(Unit)) {
                    withTimeout(10.seconds) { releasePayload.await() }
                }
                firstFlushed.complete(Unit)
            }
        }

        fun bytes(): ByteArray = recorded.copy().readByteArray()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
@LooperMode(LooperMode.Mode.PAUSED)
internal class KtorHttpCioTest {
    @get:Rule
    val koin = MjpegKoinTestRule()

    @Test
    fun reopeningWithTheSamePinReplacesCredentialsAndStartsWithEmptyHistory(): Unit = runBlocking {
        fun submitPin(port: Int, pin: String) = RawHttpConnection(
            port,
            "/pin",
            listOf("Origin: http://127.0.0.1:$port", "Content-Type: application/x-www-form-urlencoded"),
            requestBody = "pin=$pin",
        )

        val calls = Channel<ObservedMediaCall>(Channel.UNLIMITED)
        val delivery = mediaObservingDelivery(calls)
        val port = unusedLoopbackPort()
        val logo = byteArrayOf(11, 12, 13, 14)
        try {
            delivery.configureServers(listOf(httpTestAddress()), port)
            assertEquals(ServerState.Pending, delivery.info.value.servers.single().state)
            assertTrue(delivery.start(httpTestProtectedAccessSettings(), PostStopImage.Placeholder, httpTestPageSettings(), logo))
            val listening = delivery.awaitHttpInfo { it.servers.single().state == ServerState.Listening }.servers.single()
            val token = checkNotNull(delivery.appliedToken).value
            for (path in listOf("/jpeg", "/mjpeg")) {
                RawHttpConnection(port, path).use { assertEquals(403, it.status, path) }
            }
            val cookie = submitPin(port, "123456").use {
                assertEquals(204, it.status)
                assertNull(it.headers["content-length"])
                assertNotNull(it.headers["set-cookie"]).substringBefore(';')
            }
            val logoResponse = RawHttpConnection(port, "/jpeg?retirement=logo", listOf("Cookie: $cookie")).use {
                HttpJpegResponse(it.status, it.headers, it.readBody())
            }
            assertEquals(200, logoResponse.status)
            assertEquals("image/jpeg", logoResponse.headers["content-type"])
            assertEquals(logo.size.toString(), logoResponse.headers["content-length"])
            assertContentEquals(logo, logoResponse.bytes)
            val logoCall = withTimeout(5.seconds) { calls.receive() }
            assertEquals("logo", logoCall.marker)
            val attempt = newCaptureAttemptId()
            assertTrue(delivery.registerCapture(attempt, attempt))
            delivery.updateCaptureStatus(attempt, Status.Active, attempt)
            val capture = byteArrayOf(21, 22, 23)
            delivery.offerJpeg(attempt, capture.size) { capture.copyInto(it) }
            val captureResponse = requestHttpJpeg(port, "/jpeg?token=$token&retirement=capture")
            assertEquals(200, captureResponse.status)
            assertContentEquals(capture, captureResponse.bytes)
            val captureCall = withTimeout(5.seconds) { calls.receive() }
            assertEquals("capture", captureCall.marker)
            withTimeout(5.seconds) {
                logoCall.job.join()
                captureCall.job.join()
            }

            val sample = delivery.awaitHttpInfo { it.completedJpegs == 2L }
            for (call in listOf(logoCall, captureCall)) {
                assertTrue(sample.clients.any {
                    it.serverId == listening.id && it.ip == call.remoteAddress && it.remotePort == call.remotePort
                })
            }
            assertEquals(listOf(listening), sample.servers)
            assertContentEquals(capture, requestHttpJpeg(port, "/jpeg?token=$token").bytes)
            // The peer's PIN wait belongs to the first delivery, even with the same PIN on reopen.
            repeat(5) { index ->
                submitPin(port, "000000").use { assertEquals(if (index == 4) 429 else 403, it.status) }
            }
            delivery.stopHttpTestDelivery()
            val totals = delivery.info.value
            assertEquals(3L, totals.completedJpegs)
            assertEquals(logo.size + 2L * capture.size, totals.completedJpegBytes)
            assertTrue(totals.clients.isEmpty())
            assertPortCanBind(port)

            val fresh = KtorHttpDelivery(httpTestContext())
            val replacementLogo = byteArrayOf(80, 81)
            try {
                assertTrue(fresh.start(httpTestProtectedAccessSettings(), PostStopImage.Placeholder, httpTestPageSettings(), replacementLogo))
                assertEquals(0L, fresh.info.value.completedJpegs)
                assertEquals(0L, fresh.info.value.completedJpegBytes)
                assertTrue(fresh.info.value.clients.isEmpty())
                val freshPort = unusedLoopbackPort()
                fresh.configureServers(listOf(httpTestAddress()), freshPort)
                fresh.awaitHttpInfo { it.servers.single().state == ServerState.Listening }
                val freshToken = assertNotNull(fresh.appliedToken).value
                assertTrue(freshToken != token, "Reopening reused the previous viewing token")
                val freshCookie = RawHttpConnection(freshPort, "/?token=$freshToken").use {
                    assertEquals(303, it.status)
                    assertEquals("/", it.headers["location"])
                    assertNotNull(it.headers["set-cookie"]).substringBefore(';')
                }
                assertTrue(freshCookie.isNotEmpty() && freshCookie != cookie, "Expected a new viewing cookie")
                submitPin(freshPort, "123456").use {
                    assertEquals(204, it.status)
                    assertTrue(assertNotNull(it.headers["set-cookie"]).substringBefore(';') == freshCookie)
                }
                RawHttpConnection(freshPort, "/jpeg", listOf("Cookie: $freshCookie")).use {
                    assertEquals(200, it.status)
                    assertContentEquals(replacementLogo, it.readBody())
                }
                assertContentEquals(replacementLogo, requestHttpJpeg(freshPort, "/jpeg?token=$freshToken").bytes)
            } finally {
                fresh.stopHttpTestDelivery()
            }
        } finally {
            try {
                delivery.stopHttpTestDelivery()
            } finally {
                calls.cancel()
            }
        }
    }

    @Test
    fun peerResetEndsOnlyItsMultipartCallAndTheSameListenerStillServesJpeg(): Unit = runBlocking {
        val calls = Channel<ObservedMediaCall>(Channel.UNLIMITED)
        val delivery = mediaObservingDelivery(calls)
        val port = unusedLoopbackPort()
        val logo = byteArrayOf(71, 72, 73)
        val latest = byteArrayOf(81, 82, 83, 84)
        try {
            assertTrue(delivery.start(AccessSettings(), PostStopImage.Placeholder, httpTestPageSettings(), logo))
            delivery.configureServers(listOf(httpTestAddress()), port)
            val listening = delivery.awaitHttpInfo { it.servers.single().state == ServerState.Listening }.servers.single()
            val reset = RawHttpConnection(port, "/mjpeg?retirement=survivor", closeConnection = false).use { survivor ->
                val parts = MultipartReader(survivor.body)
                assertEquals(200, survivor.status)
                assertContentEquals(logo, parts.nextPart())
                val existing = withTimeout(5.seconds) { calls.receive() }
                assertEquals("survivor", existing.marker)
                val call = RawHttpConnection(port, "/mjpeg?retirement=peer-reset", closeConnection = false).use { peer ->
                    assertEquals(200, peer.status)
                    assertContentEquals(logo, MultipartReader(peer.body).nextPart())
                    val observed = withTimeout(5.seconds) { calls.receive() }
                    assertEquals("peer-reset", observed.marker)
                    assertTrue(observed.job.isActive)
                    peer.abort()
                    withTimeout(5.seconds) { observed.job.join() }
                    observed
                }
                assertTrue(existing.job.isActive)
                val attempt = newCaptureAttemptId()
                assertTrue(delivery.registerCapture(attempt, attempt))
                delivery.updateCaptureStatus(attempt, Status.Active, attempt)
                delivery.offerJpeg(attempt, latest.size) { latest.copyInto(it) }
                assertContentEquals(latest, parts.nextPart())
                // Finish the other stream before advancing the repeat clock.
                survivor.abort()
                withTimeout(5.seconds) { existing.job.join() }
                call
            }

            // join() can return before retirement starts the two-second grace. Check each fresh
            // sample before advancing again so an expired or missing row cannot count as retirement.
            withTimeout(5.seconds) {
                do {
                    ShadowSystemClock.advanceBy(2_000, TimeUnit.MILLISECONDS)
                    val observedAt = SystemClock.elapsedRealtime()
                    val sample = delivery.awaitHttpInfo { it.sampledAtElapsedRealtimeMillis >= observedAt }
                    val row = sample.clients.single {
                        it.serverId == listening.id && it.ip == reset.remoteAddress && it.remotePort == reset.remotePort
                    }
                    assertEquals(logo.size.toLong(), row.completedJpegBytes)
                    assertEquals(listOf(listening), sample.servers)
                    assertNull(sample.fatalCause)
                } while (row.state != HttpDelivery.ClientInfo.State.Disconnected)
            }

            val healthy = requestHttpJpeg(port)
            assertEquals(200, healthy.status)
            assertContentEquals(latest, healthy.bytes)
            delivery.stopHttpTestDelivery()
            assertEquals(4L, delivery.info.value.completedJpegs)
            assertEquals(2L * (logo.size + latest.size), delivery.info.value.completedJpegBytes)
        } finally {
            try {
                delivery.stopHttpTestDelivery()
            } finally {
                calls.cancel()
            }
        }
    }

    private fun mediaObservingDelivery(calls: Channel<ObservedMediaCall>): KtorHttpDelivery =
        KtorHttpDelivery(httpTestContext()) { parentJob, host, listenerPort, configureApplication ->
            CioHttpListener(parentJob, host, listenerPort) { listener ->
                monitor.subscribe(RoutingRoot.RoutingCallStarted) { call ->
                    call.request.queryParameters["retirement"]?.let { marker ->
                        calls.trySend(ObservedMediaCall(marker, call.request.local.remoteAddress, call.request.local.remotePort, call.coroutineContext.job))
                    }
                }
                configureApplication(this, listener)
            }
        }

    private data class ObservedMediaCall(val marker: String, val remoteAddress: String, val remotePort: Int, val job: Job)

    @Test
    fun metadataEditKeepsTheSameMultipartStreamUntilStopReleasesThePort(): Unit = runBlocking {
        val delivery = KtorHttpDelivery(httpTestContext())
        val port = unusedLoopbackPort()
        val logo = byteArrayOf(31, 32, 33)
        var connection: RawHttpConnection? = null
        try {
            assertTrue(delivery.start(AccessSettings(), PostStopImage.Placeholder, httpTestPageSettings(), logo))
            delivery.configureServers(listOf(httpTestAddress()), port)
            val listening = delivery.awaitHttpInfo { it.servers.single().state == ServerState.Listening }.servers.single()
            val live = RawHttpConnection(port, "/mjpeg")
            connection = live
            assertEquals(200, live.status)
            assertEquals("multipart/x-mixed-replace; boundary=screenstream-jpeg", live.headers["content-type"])
            assertNull(live.headers["content-length"])
            val parts = MultipartReader(live.body)
            assertContentEquals(logo, parts.nextPart())
            val updatedAddress = httpTestAddress(type = InterfaceType.Ethernet)
            delivery.configureServers(listOf(updatedAddress), port)
            val updatedServer = delivery.info.value.servers.single()
            assertEquals(listening, updatedServer)
            assertEquals(updatedAddress.ip, updatedServer.ip)
            val attempt = newCaptureAttemptId()
            assertTrue(delivery.registerCapture(attempt, attempt))
            delivery.updateCaptureStatus(attempt, Status.Active, attempt)
            val latest = byteArrayOf(41, 0, 43, 44, 45)
            delivery.offerJpeg(attempt, latest.size) { latest.copyInto(it) }
            // The first part is a completed publication checkpoint, not a timing delay.
            var next = parts.nextPart()
            while (next.contentEquals(logo)) next = parts.nextPart()
            assertContentEquals(latest, next)
            delivery.requestStop()
            live.awaitExternalEnd()
            delivery.stopHttpTestDelivery()
            assertTrue(delivery.info.value.completedJpegs >= 2L)
            assertTrue(delivery.info.value.completedJpegBytes >= logo.size + latest.size)
            assertTrue(delivery.info.value.clients.isEmpty())
            live.close()
            connection = null
            assertPortCanBind(port)
        } finally {
            connection?.close()
            delivery.stopHttpTestDelivery()
        }
    }

    @Test
    fun replacementBindsTheSameCioEndpointAndServesTheNewIncarnation(): Unit = runBlocking {
        val listeners = CopyOnWriteArrayList<HttpListener>()
        val delivery = KtorHttpDelivery(httpTestContext()) { parent, host, port, configure ->
            CioHttpListener(parent, host, port, configure).also { listeners += it }
        }
        val port = unusedLoopbackPort()
        val logo = byteArrayOf(21, 22)
        try {
            assertTrue(delivery.start(AccessSettings(), PostStopImage.Placeholder, httpTestPageSettings(), logo))
            delivery.configureServers(listOf(httpTestAddress()), port)
            val first = delivery.awaitHttpInfo { it.servers.single().state == ServerState.Listening }.servers.single()
            val previous = listeners.single()
            // Close from the client first so the server does not need to rebind through its own TIME_WAIT.
            RawHttpConnection(port, "/jpeg", closeConnection = false).use {
                assertEquals(200, it.status)
                assertContentEquals(logo, it.readBody())
            }
            delivery.configureServers(listOf(httpTestAddress(interfaceName = "lo2")), port)
            val successor = delivery.advanceUntilServer { it.state == ServerState.Listening }
            assertNotEquals(first.id, successor.id)
            assertEquals(first.ip, successor.ip)
            assertFalse(delivery.isListenerActive(previous))
            assertTrue(delivery.isListenerActive(listeners.last()))
            val attempt = newCaptureAttemptId()
            assertTrue(delivery.registerCapture(attempt, attempt))
            delivery.updateCaptureStatus(attempt, Status.Active, attempt)
            val image = byteArrayOf(23, 24, 25)
            delivery.offerJpeg(attempt, image.size) { image.copyInto(it) }
            val response = requestHttpJpeg(port)
            assertEquals(200, response.status)
            assertContentEquals(image, response.bytes)
            assertEquals(listOf(successor), delivery.info.value.servers)
        } finally {
            delivery.stopHttpTestDelivery()
        }
    }

    @Test
    fun retryAfterReleasingAnOccupiedPortServesTheSameServerId(): Unit = runBlocking {
        val occupied = loopbackSocket(0)
        val port = occupied.localPort
        val delivery = KtorHttpDelivery(httpTestContext())
        try {
            delivery.configureServers(listOf(httpTestAddress()), port)
            assertTrue(delivery.start(AccessSettings(), PostStopImage.Placeholder, httpTestPageSettings(), byteArrayOf(1)))
            delivery.awaitHttpInfo { (it.servers.single().state as? ServerState.Failed)?.attempts == 1 }
            val failure = delivery.advanceUntilServer {
                (it.state as? ServerState.Failed)?.attempts == 3
            }
            assertEquals(ServerState.Failed(ServerFailure.AddressUnavailable, 3), failure.state)
            delivery.retryServer(Uuid.random())
            assertEquals(failure, delivery.info.value.servers.single())
            occupied.close()
            delivery.retryServer(failure.id)
            val recovered = delivery.advanceUntilServer { it.state == ServerState.Listening }
            assertEquals(failure.id, recovered.id)
            RawHttpConnection(port, "/").use { assertEquals(200, it.status) }
            delivery.stopHttpTestDelivery()
            assertPortCanBind(port)
        } finally {
            occupied.close()
            delivery.stopHttpTestDelivery()
        }
    }

    // The deadline uses paused Android time while CIO and the owner's timers run on real IO.
    private suspend fun HttpDelivery.advanceUntilServer(
        serverId: Uuid = info.value.servers.single().id,
        ready: (HttpDelivery.ServerInfo) -> Boolean,
    ): HttpDelivery.ServerInfo = withTimeout(15.seconds) {
        fun selected(snapshot: HttpDelivery.Info) = snapshot.servers.single { it.id == serverId }
        var server = selected(info.value)
        while (!ready(server)) {
            ShadowSystemClock.advanceBy(250, TimeUnit.MILLISECONDS)
            withTimeoutOrNull(50.milliseconds) { info.first { ready(selected(it)) } }
            server = selected(info.value)
        }
        server
    }

    @Test
    fun occupiedIpv6AddressDoesNotPreventIpv4FromServingTheSamePort(): Unit = runBlocking {
        // This host fixture uses configured IPv6 and IPv4 loopbacks on the same port.
        val occupiedHost = "::1"
        val occupied = loopbackSocket(0, host = occupiedHost)
        val port = occupied.localPort
        val delivery = KtorHttpDelivery(httpTestContext())
        val logo = byteArrayOf(51, 52, 53)
        try {
            delivery.configureServers(listOf(httpTestAddress(occupiedHost), httpTestAddress()), port)
            assertTrue(delivery.start(AccessSettings(), PostStopImage.Placeholder, httpTestPageSettings(), logo))
            val ready = delivery.awaitHttpInfo {
                it.servers.first().state is ServerState.Failed && it.servers.last().state == ServerState.Listening
            }
            assertEquals(ServerFailure.AddressUnavailable, assertIs<ServerState.Failed>(ready.servers.first().state).reason)
            RawHttpConnection(port, "/jpeg").use {
                assertEquals(200, it.status)
                assertContentEquals(logo, it.readBody())
            }
            assertIs<ServerState.Failed>(delivery.info.value.servers.first().state)
            assertEquals(ServerState.Listening, delivery.info.value.servers.last().state)
            occupied.close()
            delivery.retryServer(ready.servers.first().id)
            val recovered = delivery.advanceUntilServer(ready.servers.first().id) { it.state == ServerState.Listening }
            assertEquals(ready.servers.first().id, recovered.id)
            RawHttpConnection(port, "/jpeg", hostHeader = "[::1]:$port", connectHost = occupiedHost).use {
                assertEquals(200, it.status)
                assertContentEquals(logo, it.readBody())
            }
            assertEquals(ready.servers.last(), delivery.info.value.servers.last())
            assertContentEquals(logo, requestHttpJpeg(port).bytes)
            delivery.stopHttpTestDelivery()
            assertPortCanBind(port)
            loopbackSocket(port, host = occupiedHost).use { assertEquals(port, it.localPort) }
        } finally {
            occupied.close()
            delivery.stopHttpTestDelivery()
        }
    }

    @Test
    fun policyEditKeepsTheStreamWhilePinChangeClearsClientsAndRevokesBothCredentials(): Unit = runBlocking {
        val delivery = KtorHttpDelivery(httpTestContext())
        val port = unusedLoopbackPort()
        val logo = byteArrayOf(61, 62, 63, 64)
        var connection: RawHttpConnection? = null
        try {
            assertTrue(delivery.start(httpTestProtectedAccessSettings(), PostStopImage.Placeholder, httpTestPageSettings(), logo))
            delivery.configureServers(listOf(httpTestAddress()), port)
            delivery.awaitHttpInfo { it.servers.single().state == ServerState.Listening }
            val oldToken = checkNotNull(delivery.appliedToken).value
            val oldCookie = RawHttpConnection(port, "/?token=$oldToken").use {
                checkNotNull(it.headers["set-cookie"]).substringBefore(';')
            }
            val live = RawHttpConnection(port, "/mjpeg?token=$oldToken")
            connection = live
            assertEquals(200, live.status)
            val parts = MultipartReader(live.body)
            assertContentEquals(logo, parts.nextPart())

            val policyEdit = httpTestProtectedAccessSettings().copy(blockMinutes = 3)
            assertTrue(delivery.updateConfiguration(policyEdit, PostStopImage.Placeholder, httpTestPageSettings()))
            val attempt = newCaptureAttemptId()
            assertTrue(delivery.registerCapture(attempt, attempt))
            delivery.updateCaptureStatus(attempt, Status.Active, attempt)
            val frame = byteArrayOf(81, 82, 83)
            delivery.offerJpeg(attempt, frame.size) { frame.copyInto(it) }
            assertContentEquals(frame, parts.nextPart())

            val sample = delivery.awaitHttpInfo { it.hasConsumer && it.completedJpegs >= 2L }
            assertTrue(sample.completedJpegBytes >= logo.size + frame.size)
            assertTrue(delivery.updateConfiguration(httpTestProtectedAccessSettings("654321"), PostStopImage.Placeholder, httpTestPageSettings()))
            val rotated = delivery.info.value
            assertTrue(rotated.clients.isEmpty())
            assertEquals(sample.copy(clients = emptyList()), rotated)
            live.awaitExternalEnd()
            RawHttpConnection(port, "/jpeg?token=$oldToken").use { assertEquals(403, it.status) }
            RawHttpConnection(port, "/jpeg", listOf("Cookie: $oldCookie")).use { assertEquals(403, it.status) }
            val currentToken = checkNotNull(delivery.appliedToken).value
            RawHttpConnection(port, "/jpeg?token=$currentToken").use {
                assertEquals(200, it.status)
                assertContentEquals(frame, it.readBody())
            }
            delivery.stopHttpTestDelivery()
            val completed = delivery.info.value
            assertTrue(completed.completedJpegs >= rotated.completedJpegs + 1)
            assertTrue(completed.completedJpegBytes >= rotated.completedJpegBytes + frame.size)
            assertTrue(completed.clients.isEmpty())
            assertTrue(completed.servers.isEmpty())
            live.close()
            connection = null
            assertPortCanBind(port)
        } finally {
            connection?.close()
            delivery.stopHttpTestDelivery()
        }
    }

    @Test
    fun webSocketSurvivesPolicyAndCaptureChangesButNeverReceivesTheNextGeneration(): Unit = runBlocking {
        val delivery = KtorHttpDelivery(httpTestContext())
        val port = unusedLoopbackPort()
        val httpClient = webSocketClient()
        val sockets = mutableListOf<WebSocketObserver>()
        try {
            delivery.start(httpTestProtectedAccessSettings(), PostStopImage.Placeholder, httpTestPageSettings(), byteArrayOf(1))
            delivery.configureServers(listOf(httpTestAddress()), port)
            delivery.awaitHttpInfo { it.servers.single().state == ServerState.Listening }
            val token = checkNotNull(delivery.appliedToken).value
            val cookie = RawHttpConnection(port, "/?token=$token").use { checkNotNull(it.headers["set-cookie"]).substringBefore(';') }
            val current = httpClient.observeWebSocket("ws://127.0.0.1:$port/ws", "Origin" to "http://127.0.0.1:$port", "Cookie" to cookie)
            sockets += current
            assertTrue(current.nextJson().getValue("hasImage").jsonPrimitive.boolean)
            delivery.assertNoClientsOnNextSample()
            // Independently constructed same-PIN settings preserve this exact authorized session.
            val sameAccess = httpTestProtectedAccessSettings().copy(blockMinutes = 3)
            val page = httpTestPageSettings("Edited")
            assertTrue(delivery.updateConfiguration(sameAccess, PostStopImage.LastAvailableFrame, page))
            val edited = current.awaitJson { it.getValue("display").jsonObject.getValue("title").jsonPrimitive.content == "Edited" }
            assertTrue(edited.getValue("hasImage").jsonPrimitive.boolean)
            assertEquals(token, checkNotNull(delivery.appliedToken).value)
            assertFalse(current.peerCloseCode.isDone)
            val attempt = newCaptureAttemptId()
            assertTrue(delivery.registerCapture(attempt, attempt))
            delivery.updateCaptureStatus(attempt, Status.Suspended, null)
            val suspended = current.awaitJson { it.getValue("notice").jsonPrimitive.content == "paused" }
            assertTrue(suspended.getValue("hasImage").jsonPrimitive.boolean)
            val recoveredGeneration = Any()
            delivery.updateCaptureStatus(attempt, Status.Active, recoveredGeneration)
            delivery.offerJpeg(recoveredGeneration, 2) { byteArrayOf(11, 12).copyInto(it) }
            fun awaitImage(notice: String?, kind: String) {
                val snapshot = current.awaitJson {
                    it.getValue("notice") == JsonPrimitive(notice) &&
                            it.getValue("imageKind") == JsonPrimitive(kind)
                }
                assertEquals(JsonPrimitive(true), snapshot.getValue("hasImage"))
                assertEquals(JsonPrimitive("authorized"), snapshot.getValue("access"))
            }
            awaitImage(null, "live")
            delivery.updateCaptureStatus(attempt, Status.Stopped, null)
            awaitImage("stopped", "retained")
            assertTrue(delivery.updateConfiguration(sameAccess, PostStopImage.Placeholder, page))
            awaitImage("stopped", "logo")

            val nextAttempt = newCaptureAttemptId()
            val nextGeneration = Any()
            assertTrue(delivery.registerCapture(nextAttempt, nextGeneration))
            awaitImage(null, "logo")
            delivery.updateCaptureStatus(nextAttempt, Status.Active, nextGeneration)
            delivery.offerJpeg(nextGeneration, 1) { it[0] = 13 }
            awaitImage(null, "live")
            val live = assertNotNull(delivery.webState.value)
            delivery.updateCaptureStatus(attempt, Status.Failed, null)
            delivery.offerJpeg(recoveredGeneration, 1) { error("Retired capture offered an image") }
            assertEquals(live, delivery.webState.value)

            delivery.updateConfiguration(httpTestProtectedAccessSettings("654321"), PostStopImage.Placeholder, httpTestPageSettings("New generation"))
            current.awaitTermination()
            assertTrue(current.remainingSnapshots().none {
                it.getValue("display").jsonObject.getValue("title").jsonPrimitive.content == "New generation"
            })
            val newToken = checkNotNull(delivery.appliedToken).value
            val newCookie = RawHttpConnection(port, "/?token=$newToken").use { checkNotNull(it.headers["set-cookie"]).substringBefore(';') }
            val successor = httpClient.observeWebSocket("ws://127.0.0.1:$port/ws", "Origin" to "http://127.0.0.1:$port", "Cookie" to newCookie)
            sockets += successor
            assertEquals("New generation", successor.nextJson().getValue("display").jsonObject.getValue("title").jsonPrimitive.content)
            delivery.stopHttpTestDelivery()
            successor.awaitTermination()
            assertTrue(delivery.info.value.clients.isEmpty())
            assertPortCanBind(port)
        } finally {
            try {
                httpClient.closeSockets(sockets)
            } finally {
                delivery.stopHttpTestDelivery()
            }
        }
    }

    @Test
    fun failedPinPostsSetTheRemainingWaitReportedByTheNextWebSocket(): Unit = runBlocking {
        val delivery = KtorHttpDelivery(httpTestContext())
        val port = unusedLoopbackPort()
        val httpClient = webSocketClient()
        var socket: WebSocketObserver? = null
        try {
            delivery.start(httpTestProtectedAccessSettings(), PostStopImage.Placeholder, httpTestPageSettings(), byteArrayOf(1))
            delivery.configureServers(listOf(httpTestAddress()), port)
            delivery.awaitHttpInfo { it.servers.single().state == ServerState.Listening }
            val block = "pin=000000"
            repeat(5) { index ->
                RawHttpConnection(port, "/pin", listOf("Origin: http://127.0.0.1:$port", "Content-Type: application/x-www-form-urlencoded"), block).use {
                    assertEquals(if (index == 4) 429 else 403, it.status)
                }
            }
            ShadowSystemClock.advanceBy(1_234, TimeUnit.MILLISECONDS)
            val observer = httpClient.observeWebSocket("ws://127.0.0.1:$port/ws", "Origin" to "http://127.0.0.1:$port")
            socket = observer
            val denied = observer.nextJson()
            assertEquals(setOf("access", "retryAfterMs"), denied.keys)
            assertEquals("blocked", denied.getValue("access").jsonPrimitive.content)
            assertEquals(58_766L, denied.getValue("retryAfterMs").jsonPrimitive.content.toLong())
            assertEquals(1000, observer.peerCloseCode.get(15, TimeUnit.SECONDS))
            delivery.stopHttpTestDelivery()
            assertPortCanBind(port)
        } finally {
            try {
                httpClient.closeSockets(listOfNotNull(socket))
            } finally {
                delivery.stopHttpTestDelivery()
            }
        }
    }
}
