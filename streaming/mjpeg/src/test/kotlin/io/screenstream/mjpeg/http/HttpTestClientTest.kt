package io.screenstream.mjpeg.http

import kotlinx.coroutines.CancellationException
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CompletableFuture
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

internal class HttpTestClientTest {
    @Test
    fun clientRejectsConflictingFramingAndAmbiguousResponseFields() {
        val conflicts = listOf(
            "Content-Length: 3" to "content-length: 9",
            "Content-Length: 3" to "transfer-encoding: chunked",
            "Transfer-Encoding: chunked" to "content-length: 3",
            "Content-Type: image/jpeg" to "content-type: text/plain",
            "Content-Range: bytes 1-2/5" to "content-range: bytes 2-3/5",
            "Access-Control-Allow-Credentials: true" to "access-control-allow-credentials: false",
            "Access-Control-Allow-Origin: *" to "access-control-allow-origin: *",
            "Access-Control-Allow-Origin: https://viewer.example" to "access-control-allow-origin: https://viewer.example",
            "Access-Control-Allow-Origin: https://viewer.example" to "access-control-allow-origin: *",
        )
        for ((first, second) in conflicts) {
            assertFailsWith<IllegalStateException>(first) { headers(first, second) }
        }
    }

    @Test
    fun clientReadsEitherFramingAndKeepsRepeatedFieldsSeparate() {
        for (framing in listOf("Content-Length: 3", "Transfer-Encoding: chunked")) {
            val fields = headers(framing, "Access-Control-Allow-Origin: *", "Set-Cookie: one=1", "set-cookie: two=2")
            assertEquals(framing.substringAfter(": "), fields[framing.substringBefore(':')])
            assertEquals("*", fields["access-control-allow-origin"])
            assertEquals(listOf("one=1", "two=2"), fields.getAll("Set-Cookie"))
        }
        val repeated = headers("Content-Length: 3", "content-length: 3")
        assertEquals("3", repeated["content-length"])
        assertEquals(listOf("3", "3"), repeated.getAll("Content-Length"))
    }

    @Test
    fun clientRejectsTruncatedPayloadAndDoesNotTreatReadTimeoutAsPeerClosure() {
        assertFailsWith<EOFException> { readExact(byteArrayOf(1, 2).inputStream(), 3) }
        assertFailsWith<SocketTimeoutException> {
            awaitPeerEnd(object : InputStream() {
                override fun read(): Int = throw SocketTimeoutException()
            })
        }
        assertFailsWith<SocketTimeoutException> { remainingReadMillis(TimeSource.Monotonic.markNow()) }
    }

    @Test
    fun settingTheDrainTimeoutCannotProvePeerClosure() {
        val input = ByteArrayInputStream("HTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\nX".toByteArray())
        val failure = SocketException("Local timeout setting failed")
        val deadline = TestTimeSource().markNow() + 1.seconds
        var draining = false
        val response = HttpResponseReader(input, setReadTimeout = { if (draining) throw failure }) { deadline }
        draining = true
        val thrown = assertFailsWith<IOException> { awaitPeerEnd(response.body) }
        assertSame(failure, thrown.cause)
        assertEquals(1, input.available(), "A failed timeout setting must precede any body read")
    }

    @Test
    fun webSocketObserverRejectsTimeoutCancellationAndUnrelatedReadFailures() {
        for (failure in listOf(SocketTimeoutException(), CancellationException(), IOException("reader failed"))) {
            val observation = CompletableFuture<Int>()
            observation.completeExceptionally(failure)
            assertSame(failure, runCatching { observation.awaitPeerTermination() }.exceptionOrNull())
        }
    }

    @Test
    fun excessByteIsRejectedBeforeWaitingForEof() {
        val input = object : ByteArrayInputStream("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nXY".toByteArray()) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                if (length > 0 && available() == 0) throw AssertionError("Waited for EOF after exceeding the cap")
                return super.read(bytes, offset, length)
            }
        }
        assertFailsWith<IllegalStateException> {
            readThroughEof(input, setReadTimeout = {}, maximumBodyBytes = 1)
        }
        assertEquals(0, input.available())
    }

    @Test
    fun socketTimeoutWhileWaitingForEofIsPropagated() {
        val failure = SocketTimeoutException("Waiting for response EOF")
        val input = object : ByteArrayInputStream("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray()) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int = throw failure
        }
        val thrown = assertFailsWith<SocketTimeoutException> {
            readThroughEof(input, setReadTimeout = {}, maximumBodyBytes = 0)
        }
        assertSame(failure, thrown)
    }

    @Test
    fun progressingHeadersAndBodyShareOneReadDeadline() {
        for (duringHeaders in listOf(true, false)) {
            val clock = TestTimeSource()
            val budgets = mutableListOf<Int>()
            var headersRead = false
            var bodyReads = 0
            // The third body read returns EOF exactly at the deadline. No later read can catch an overrun.
            val input = object : ByteArrayInputStream("HTTP/1.1 200 OK\r\nX: y\r\n\r\nab".toByteArray()) {
                override fun read(): Int {
                    if (duringHeaders) clock += 1.milliseconds
                    return super.read()
                }

                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    bodyReads++
                    clock += 2.milliseconds
                    return super.read(bytes, offset, minOf(length, 1))
                }
            }
            assertFailsWith<SocketTimeoutException> {
                readThroughEof(
                    input,
                    setReadTimeout = { budgets += it },
                    clock = clock,
                    maximumBodyBytes = 2,
                    timeout = if (duringHeaders) 20.milliseconds else 8.milliseconds,
                ) {
                    headersRead = true
                    clock += 2.milliseconds
                }
            }
            assertEquals(!duringHeaders, headersRead)
            assertEquals(if (duringHeaders) 0 else 3, bodyReads)
            assertTrue(budgets.all { it > 0 })
            assertTrue(budgets.last() < budgets.first())
        }
    }

    @Test
    fun socketResetIsNotEofAndCannotHideAnExpiredDeadline() {
        val clock = TestTimeSource()
        val deadline = clock.markNow() + 1.seconds
        val reset = SocketException("Connection reset")
        fun response() = HttpResponseReader(
            object : ByteArrayInputStream("HTTP/1.1 200 OK\r\n\r\n".toByteArray()) {
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int = throw reset

                override fun read(): Int {
                    if (available() > 0) return super.read()
                    clock += 1.seconds
                    throw reset
                }
            },
            setReadTimeout = {},
            deadline = { deadline },
        )
        assertSame(reset, assertFailsWith<SocketException> { response().readThroughEof(0) })
        assertFailsWith<SocketTimeoutException> { awaitPeerEnd(response().body) }
    }

    private fun readThroughEof(
        input: InputStream,
        setReadTimeout: (Int) -> Unit,
        clock: TimeSource = TimeSource.Monotonic,
        maximumBodyBytes: Int,
        timeout: Duration = 15.seconds,
        onHeadersRead: () -> Unit = {},
    ) {
        val deadline = clock.markNow() + timeout
        val response = HttpResponseReader(input, setReadTimeout) { deadline }
        onHeadersRead()
        response.readThroughEof(maximumBodyBytes)
    }

    private fun headers(vararg lines: String): HttpResponseHeaders {
        val input = (lines.toList() + "").iterator()
        return readHttpResponseHeaders { input.next() }
    }
}
