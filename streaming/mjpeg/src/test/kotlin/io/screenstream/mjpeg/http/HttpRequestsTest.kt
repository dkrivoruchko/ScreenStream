package io.screenstream.mjpeg.http

import io.ktor.utils.io.asByteWriteChannel
import io.screenstream.mjpeg.MjpegTestFailures
import io.screenstream.mjpeg.http.HttpDelivery.ClientInfo
import io.screenstream.mjpeg.http.HttpDelivery.ClientInfo.State.Active
import io.screenstream.mjpeg.http.HttpDelivery.ClientInfo.State.Disconnected
import io.screenstream.mjpeg.http.HttpDelivery.MediaFormat
import io.screenstream.mjpeg.http.media.JpegResponse
import io.screenstream.mjpeg.http.media.JpegStore
import io.screenstream.mjpeg.http.media.writeJpegResponse
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
internal class HttpRequestsTest {
    @Test
    fun onlyLastCurrentResponseStartsGrace() {
        for (lastFormat in MediaFormat.entries) withRequests {
            registerWebSocket(primary)
            assertTrue(sample(0).clients.isEmpty())
            val jpeg = register(1)
            val stream = register(2, format = MediaFormat.Mjpeg)
            val initial = row(2)
            assertEquals(MediaFormat.Mjpeg, initial.format)

            val (first, last) = if (lastFormat == MediaFormat.Jpeg) stream to jpeg else jpeg to stream
            retire(first, 100)
            assertEquals(initial, row(20_000))
            retire(last, 20_000)
            assertNull(last.reader.acquireFrame())
            retire(last, 21_000)
            assertEquals(initial, row(21_999))
            val disconnected = initial.copy(state = Disconnected)
            assertEquals(disconnected, row(22_000))
            assertEquals(disconnected, row(26_999))
            assertTrue(sample(27_000).clients.isEmpty())
        }
    }

    @Test
    fun admissionDuringGraceReplacesTheDeadline() = withRequests {
        val first = register(0)
        val id = row(0).id
        retire(first, 100)
        val next = register(2_099, format = MediaFormat.Mjpeg)
        val active = row(7_100)
        assertEquals(id, active.id)
        assertEquals(Active, active.state)
        assertEquals(MediaFormat.Mjpeg, active.format)
        retire(next, 8_000)
        assertEquals(Active, row(9_999).state)
        assertEquals(Disconnected, row(10_000).state)
        assertTrue(sample(15_000).clients.isEmpty())
    }

    @Test
    fun reconnectKeepsBytesOnlyUntilExpiry() {
        // The last response completed at 100. Admission must expire history even without a sampler.
        for (sampleFirst in listOf(false, true)) {
            for (now in listOf(7_099L, 7_100L, 7_101L)) withRequests {
                val first = register(0)
                val originalId = row(0).id
                writeImage(first)
                retire(first, 100)
                val expired = now >= 7_100
                if (sampleFirst) assertEquals(expired, sample(now).clients.isEmpty())
                register(now)
                val reconnected = sample(now)
                val client = reconnected.clients.single()
                assertEquals(Active, client.state)
                if (expired) assertNotEquals(originalId, client.id) else assertEquals(originalId, client.id)
                assertEquals(if (expired) 0L else image.size.toLong(), client.completedJpegBytes)
                assertEquals(1L, reconnected.completedJpegs)
                assertEquals(image.size.toLong(), reconnected.completedJpegBytes)
                assertEquals(client, row(8_000))
            }
        }
    }

    @Test
    fun serverIpAndRemotePortEachDistinguishClients() = withRequests {
        val otherServer = Uuid.random()
        val other = addListener()
        register(0)
        register(0, port = 6001)
        register(0, ip = "192.0.2.2")
        register(0, listener = other, server = otherServer)
        val clients = sample(0).clients
        assertEquals(4, clients.size)
        assertEquals(4, clients.map { it.id }.distinct().size)
        assertEquals(
            setOf(
                Triple(serverId, "192.0.2.1", 6000),
                Triple(serverId, "192.0.2.1", 6001),
                Triple(serverId, "192.0.2.2", 6000),
                Triple(otherServer, "192.0.2.1", 6000),
            ),
            clients.map { Triple(it.serverId, it.ip, it.remotePort) }.toSet(),
        )
    }

    @Test
    fun cutoffSkipsGraceAndLateRetirementCannotExtendRetention() = withRequests {
        val late = register(0)
        assertEquals(setOf(late.job), cutoff(100))
        assertNull(late.reader.acquireFrame())
        val disconnected = row(100)
        assertEquals(Disconnected, disconnected.state)
        addListener()
        retire(late, 4_000)
        assertEquals(disconnected, row(5_099))
        assertTrue(sample(5_100).clients.isEmpty())
    }

    @Test
    fun cutoffEndsGraceWithoutExtendingAnEarlierDisconnect() {
        for ((cutoffAt, expiresAt) in listOf(1_100L to 6_100L, 3_000L to 7_100L)) withRequests {
            retire(register(0), 100)
            assertEquals(if (cutoffAt < 2_100) Active else Disconnected, row(cutoffAt - 1).state)
            cutoff(cutoffAt)
            assertEquals(Disconnected, row(cutoffAt).state)
            assertEquals(Disconnected, row(expiresAt - 1).state)
            assertTrue(sample(expiresAt).clients.isEmpty())
        }
    }

    @Test
    fun obsoleteListenerCannotRestartGraceOnTheReplacement() {
        for (reconnectAt in listOf(5_099L, 5_100L)) withRequests {
            val late = register(0)
            writeImage(late)
            val priorId = row(0).id
            cutoff(100)
            val replacement = register(reconnectAt, listener = addListener())
            val client = row(reconnectAt)
            if (reconnectAt < 5_100) {
                assertEquals(priorId, client.id)
                assertEquals(image.size.toLong(), client.completedJpegBytes)
            } else {
                assertNotEquals(priorId, client.id)
                assertEquals(0L, client.completedJpegBytes)
            }
            retire(replacement, 6_000)
            assertEquals(Disconnected, row(8_000).state)
            retire(late, 9_000)
            val after = sample(9_000)
            assertEquals(client.copy(state = Disconnected), after.clients.single())
            assertEquals(1L, after.completedJpegs)
            assertEquals(image.size.toLong(), after.completedJpegBytes)
            assertTrue(sample(13_000).clients.isEmpty())
        }
    }

    @Test
    fun lastReplacementResponseStartsGraceWhileAnObsoleteResponseIsStillOpen() = withRequests {
        val obsolete = register(0)
        val id = row(0).id
        cutoff(100)
        val replacement = addListener()
        val first = register(200, listener = replacement)
        val last = register(300, listener = replacement)
        retire(first, 400)
        assertEquals(id, row(8_000).id)
        retire(last, 8_000)
        assertEquals(Active, row(9_999).state)
        retire(obsolete, 10_000)
        assertEquals(Disconnected, row(10_000).state)
        assertTrue(sample(15_000).clients.isEmpty())
    }

    @Test
    fun cutoffReturnsOnlyJobsOwnedByTheRemovedListener() = withRequests {
        val other = addListener()
        val removed = register(0)
        val kept = register(0, listener = other, server = Uuid.random())
        val removedWeb = registerWebSocket(primary)
        val keptWeb = registerWebSocket(other)
        val completedWeb = registerWebSocket(primary)
        finishWebSocket(completedWeb)
        assertEquals(setOf(removed.job, removedWeb), cutoff(100))
        assertTrue(removed.reader.isClosed)
        assertFalse(kept.reader.isClosed)
        assertEquals(Active, sample(100).clients.single { it.serverId != serverId }.state)
        assertEquals(setOf(removedWeb, keptWeb), requests.clearEndpointsAndGetWebSocketJobs().toSet())
    }

    @Test
    fun rotationDetachesHistoryAndShutdownReturnsOnlyOutstandingCalls() = withRequests {
        val pending = register(0)
        val web = registerWebSocket(primary)
        requests.closeMediaReaders()
        assertNull(pending.reader.acquireFrame())
        assertEquals(listOf(web), requests.clearEndpointsAndGetWebSocketJobs())
        assertTrue(sample(100).clients.isEmpty())

        val fresh = register(200)
        val current = row(200)
        retire(pending, 300)
        assertEquals(current, row(300))
        assertEquals(setOf(fresh.job, web), requests.closeAll().toSet())
        assertTrue(fresh.reader.isClosed)
        assertTrue(sample(300).clients.isEmpty())
        finishWebSocket(web)
        retire(fresh, 400)
        retire(fresh, 500)
        assertTrue(sample(500).clients.isEmpty())
        assertTrue(requests.closeAll().isEmpty())
    }

    private fun withRequests(block: suspend RequestFixture.() -> Unit): Unit = runBlocking {
        val fixture = RequestFixture()
        val failures = MjpegTestFailures()
        try {
            failures.attempt { fixture.block() }
        } finally {
            withContext(NonCancellable) { failures.attempt { fixture.close() } }
        }
        failures.rethrow()
    }

    private class MediaCall(val writer: JpegResponse, val reader: JpegStore.Reader, val job: CompletableJob, val listener: HttpListener)

    private class RequestFixture {
        val requests = HttpRequests()
        val serverId: Uuid = Uuid.random()
        val image = byteArrayOf(1, 0, 3)
        private val store = JpegStore().apply { installLogo(image) }
        private val jobs = mutableListOf<Job>()
        private val owners = mutableListOf<UnstartedHttpListenerFixture>()
        private val current = mutableSetOf<HttpListener>()
        val primary = addListener()

        fun addListener(): HttpListener {
            val owner = UnstartedHttpListenerFixture()
            owners += owner
            current += owner.listener
            return owner.listener
        }

        fun register(
            now: Long,
            listener: HttpListener = primary,
            server: Uuid = serverId,
            ip: String = "192.0.2.1",
            port: Int = 6000,
            format: MediaFormat = MediaFormat.Jpeg,
        ): MediaCall {
            val reader = checkNotNull(store.openReader())
            val writer = JpegResponse(reader, format)
            val job = Job().also(jobs::add)
            requests.registerMedia(writer, listener, server, ip, port, job, now)
            return MediaCall(writer, reader, job, listener)
        }

        suspend fun writeImage(call: MediaCall) {
            val buffer = Buffer()
            writeJpegResponse(call.writer, buffer.asByteWriteChannel())
            assertContentEquals(image, buffer.readByteArray())
        }

        fun registerWebSocket(listener: HttpListener): CompletableJob {
            val job = Job().also(jobs::add)
            requests.registerWebSocket(listener, job)
            return job
        }

        fun finishWebSocket(job: CompletableJob) {
            job.complete()
            requests.removeWebSocket(job)
        }

        fun retire(call: MediaCall, now: Long) {
            call.job.complete()
            requests.retireMedia(call.writer, now, isListenerCurrent = call.listener in current)
        }

        fun cutoff(now: Long): Set<Job> {
            current.remove(primary)
            return requests.cutoff(primary, serverId, now).toSet()
        }

        fun sample(now: Long): HttpRequests.Sample = requests.sample(now, null, current)

        fun row(now: Long): ClientInfo = sample(now).clients.single()

        suspend fun close() {
            requests.closeAll()
            store.dispose()
            jobs.forEach(Job::cancel)
            jobs.joinAll()
            val failures = MjpegTestFailures()
            owners.forEach { owner -> failures.attempt { owner.close() } }
            failures.rethrow()
        }
    }
}
