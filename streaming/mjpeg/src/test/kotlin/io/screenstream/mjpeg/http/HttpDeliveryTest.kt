package io.screenstream.mjpeg.http

import android.content.Context
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.ClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.cio.webSocketRawSession
import io.ktor.client.request.header
import io.ktor.client.request.url
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readReason
import io.screenstream.mjpeg.networkaddress.InterfaceType
import io.screenstream.mjpeg.networkaddress.NetworkAddress
import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.settings.SecretValue
import io.screenstream.mjpeg.settings.WebPageSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.TimeSource.Monotonic.ValueTimeMark

internal fun httpTestContext(): Context = RuntimeEnvironment.getApplication()

internal fun httpTestPageSettings(title: String = "Viewing contract"): WebPageSettings = WebPageSettings(title = title)

internal fun httpTestProtectedAccessSettings(pin: String = "123456"): AccessSettings =
    AccessSettings(pinEnabled = true, pin = SecretValue(pin), blockMinutes = 1)

internal fun httpTestAddress(id: Long = 1L, host: String = "127.0.0.1", interfaceName: String = "lo"): NetworkAddress =
    NetworkAddress(id, InetAddress.getByName(host), interfaceName, InterfaceType.Other)

internal suspend fun HttpDelivery.awaitHttpInfo(predicate: (HttpDelivery.Info) -> Boolean): HttpDelivery.Info =
    withTimeout(15.seconds) { info.first(predicate) }

internal suspend fun HttpDelivery.stopHttpTestDelivery() {
    withContext(NonCancellable) { withTimeout(15.seconds) { stop() } }
}

internal fun assertHttpFailure(expected: Throwable, actual: Throwable?) {
    val propagated = assertNotNull(actual)
    assertEquals(expected::class, propagated::class)
    assertTrue(
        generateSequence(propagated) { it.cause }.any { it === expected },
        "Expected original ${expected::class.java.name} in propagated cause chain",
    )
}

internal class HttpJpegResponse(val status: Int, val headers: HttpResponseHeaders, val bytes: ByteArray)

internal fun requestHttpJpeg(port: Int, path: String = "/jpeg"): HttpJpegResponse =
    RawHttpConnection(port, path).use { response ->
        checkNotNull(response.headers["content-length"]) { "Missing JPEG length" }
        HttpJpegResponse(response.status, response.headers, response.readBody())
    }

internal fun loopbackSocket(port: Int, host: String = "127.0.0.1", reuse: Boolean = true): ServerSocket =
    ServerSocket().apply {
        try {
            reuseAddress = reuse
            bind(InetSocketAddress(InetAddress.getByName(host), port))
        } catch (cause: Throwable) {
            close()
            throw cause
        }
    }

internal fun unusedLoopbackPort(): Int = loopbackSocket(0).use { it.localPort }

// After a live connection TIME_WAIT can outlast the listener. This probes the listening port only.
internal fun assertPortCanBind(port: Int) {
    loopbackSocket(port).close()
}

/** Independent wire fields: reject conflicting framing and repeated CORS origins; retain repeatable fields. */
internal class HttpResponseHeaders(private val fields: Map<String, List<String>>) {
    val keys: Set<String> get() = fields.keys

    /** Assertions using this accessor expect one unambiguous value. */
    operator fun get(name: String): String? = fields[name.lowercase()]?.distinct()?.single()

    fun getAll(name: String): List<String>? = fields[name.lowercase()]
}

internal fun readHttpResponseHeaders(readLine: () -> String): HttpResponseHeaders {
    val fields = linkedMapOf<String, MutableList<String>>()
    while (true) {
        val line = readLine()
        if (line.isEmpty()) break
        val separator = line.indexOf(':')
        check(separator > 0) { "Invalid HTTP header line" }
        val name = line.substring(0, separator).lowercase()
        val value = line.substring(separator + 1).trim()
        val values = fields.getOrPut(name) { mutableListOf() }
        if (name == "access-control-allow-origin") {
            check(values.isEmpty()) { "Duplicate HTTP header: $name" }
        } else if (name in CONSISTENT_VALUE_RESPONSE_FIELDS) {
            check(values.all { it == value }) { "Conflicting HTTP header: $name" }
        }
        values += value
    }
    check("transfer-encoding" !in fields || "content-length" !in fields) {
        "HTTP response has both Transfer-Encoding and Content-Length"
    }
    return HttpResponseHeaders(fields.mapValues { (_, values) -> values.toList() })
}

private val CONSISTENT_VALUE_RESPONSE_FIELDS = setOf(
    "content-length", "content-type", "content-range",
    "access-control-allow-credentials",
)

internal class HttpDeliveryTest {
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
    fun webSocketObserverRejectsTimeoutCancellationAndUnrelatedReadFailures() {
        for (failure in listOf(SocketTimeoutException(), CancellationException(), IOException("reader failed"))) {
            val observation = CompletableFuture<Int>()
            observation.completeExceptionally(failure)
            assertSame(failure, runCatching { observation.awaitPeerTermination() }.exceptionOrNull())
        }
    }

    private fun headers(vararg lines: String): HttpResponseHeaders {
        val input = (lines.toList() + "").iterator()
        return readHttpResponseHeaders { input.next() }
    }
}

private fun remainingReadMillis(deadline: ValueTimeMark): Int {
    val remaining = -deadline.elapsedNow()
    if (remaining <= Duration.ZERO) throw SocketTimeoutException("Overall HTTP read deadline expired")
    return remaining.inWholeMilliseconds.coerceAtLeast(1).toInt()
}

private fun awaitPeerEnd(body: InputStream) {
    try {
        while (body.read() >= 0) {
            // Drain the tail before closing the test client.
        }
    } catch (_: EOFException) {
        // A cancelled transfer may end mid-chunk.
    } catch (_: SocketException) {
        // The peer may reset instead of sending a final chunk. Read timeouts still propagate.
    }
}

/** Independent HTTP/1.1 reader; no Ktor serialization or response parser is reused. */
internal class RawHttpConnection(
    port: Int,
    path: String,
    extraHeaders: List<String> = emptyList(),
    requestBody: String? = null,
    method: String? = null,
    hostHeader: String? = "127.0.0.1:$port",
    closeConnection: Boolean = true,
    connectHost: String = "127.0.0.1",
) : AutoCloseable {
    private val socket = Socket()
    private var readDeadline = TimeSource.Monotonic.markNow() + 15.seconds
    val status: Int
    val headers: HttpResponseHeaders
    val body: InputStream

    init {
        try {
            socket.soTimeout = 15_000
            socket.connect(InetSocketAddress(connectHost, port), 15_000)
            val wireInput = socket.getInputStream().buffered()
            val input = object : InputStream() {
                override fun read(): Int {
                    boundReadToDeadline()
                    return try {
                        wireInput.read()
                    } finally {
                        checkReadCompletionDeadline()
                    }
                }

                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    boundReadToDeadline()
                    return try {
                        wireInput.read(bytes, offset, length)
                    } finally {
                        checkReadCompletionDeadline()
                    }
                }
            }
            socket.getOutputStream().apply {
                val requestMethod = method ?: if (requestBody == null) "GET" else "POST"
                val bodyBytes = requestBody?.toByteArray(Charsets.UTF_8)
                val request = buildString {
                    append("$requestMethod $path HTTP/1.1\r\n")
                    hostHeader?.let { append("Host: $it\r\n") }
                    if (closeConnection) append("Connection: close\r\n")
                    extraHeaders.forEach { append(it).append("\r\n") }
                    bodyBytes?.let { append("Content-Length: ${it.size}\r\n") }
                    append("\r\n")
                }
                write(request.toByteArray(Charsets.US_ASCII))
                bodyBytes?.let { write(it) }
                flush()
            }
            status = readCrlfLine(input).split(' ')[1].toInt()
            headers = readHeaderLines(input)
            body = if (headers["transfer-encoding"]?.lowercase() == "chunked") ChunkedBody(input) else input
        } catch (cause: Throwable) {
            socket.close()
            throw cause
        }
    }

    fun readBody(): ByteArray = headers["content-length"]?.toInt()?.let { readExact(body, it) } ?: body.readBytes()

    private fun boundReadToDeadline() {
        socket.soTimeout = remainingReadMillis(readDeadline)
    }

    private fun checkReadCompletionDeadline() {
        if (readDeadline.hasPassedNow()) throw SocketTimeoutException("Overall HTTP read deadline expired")
    }

    fun awaitExternalEnd() {
        readDeadline = TimeSource.Monotonic.markNow() + 15.seconds
        awaitPeerEnd(body)
    }

    fun abort() {
        socket.setSoLinger(true, 0)
        socket.close()
    }

    override fun close() {
        socket.close()
    }
}

internal class MultipartReader(private val input: InputStream) {
    private var first = true

    fun nextPart(): ByteArray {
        if (first) {
            assertEquals("--screenstream-jpeg", readCrlfLine(input))
            first = false
        }
        val headers = readHeaderLines(input)
        assertEquals(setOf("content-type", "content-length"), headers.keys)
        assertEquals("image/jpeg", headers["content-type"])
        val payload = readExact(input, checkNotNull(headers["content-length"]).toInt())
        assertEquals("", readCrlfLine(input))
        assertEquals("--screenstream-jpeg", readCrlfLine(input))
        return payload
    }
}

private class ChunkedBody(private val input: InputStream) : InputStream() {
    private var remaining = 0
    private var needFooter = false
    private var ended = false

    override fun read(): Int {
        if (ended) return -1
        if (remaining == 0) {
            if (needFooter) check(readCrlfLine(input).isEmpty()) { "Invalid HTTP chunk footer" }
            remaining = readCrlfLine(input).substringBefore(';').toInt(16)
            check(remaining >= 0)
            if (remaining == 0) {
                readHeaderLines(input)
                ended = true
                return -1
            }
            needFooter = true
        }
        val value = input.read()
        if (value < 0) throw EOFException("Truncated HTTP chunk")
        remaining--
        return value
    }
}

private fun readExact(input: InputStream, size: Int): ByteArray {
    require(size >= 0)
    val result = input.readNBytes(size)
    if (result.size != size) throw EOFException("Payload ended at ${result.size} of $size bytes")
    return result
}

internal fun readCrlfLine(input: InputStream): String {
    val bytes = ByteArrayOutputStream()
    while (true) {
        val value = input.read()
        if (value < 0) throw EOFException("Incomplete CRLF line")
        if (value == 13) {
            check(input.read() == 10) { "Missing line feed" }
            return bytes.toString(Charsets.US_ASCII)
        }
        check(bytes.size() < 16_384) { "Unexpectedly long protocol line" }
        bytes.write(value)
    }
}

private fun readHeaderLines(input: InputStream): HttpResponseHeaders = readHttpResponseHeaders { readCrlfLine(input) }

internal fun webSocketClient(): HttpClient = HttpClient(CIO) {
    install(WebSockets)
}

internal suspend fun HttpClient.observeWebSocket(urlString: String, vararg extraHeaders: Pair<String, String>): WebSocketObserver {
    val session = withTimeout(15.seconds) {
        webSocketRawSession {
            url(urlString)
            extraHeaders.forEach { (name, value) -> header(name, value) }
        }
    }
    return WebSocketObserver(this, session)
}

internal suspend fun HttpClient.closeSockets(sockets: List<WebSocketObserver>) {
    val clientJob = coroutineContext.job
    withContext(NonCancellable) {
        try {
            sockets.forEach(WebSocketObserver::cancel)
            withTimeout(15.seconds) { sockets.forEach { it.join() } }
        } finally {
            close()
            clientJob.cancel()
            withTimeout(15.seconds) {
                clientJob.join()
                engine.coroutineContext.job.join()
            }
        }
    }
}

private fun CompletableFuture<Int>.awaitPeerTermination() {
    try {
        get(15, TimeUnit.SECONDS)
    } catch (cause: ExecutionException) {
        // Revocation may close or reset the connection without sending a Close frame.
        val failure = cause.cause ?: cause
        if (failure !is EOFException && failure !is SocketException) throw failure
    }
}

internal class WebSocketObserver(client: HttpClient, private val session: ClientWebSocketSession) {
    private val messages = LinkedBlockingQueue<String>()
    val peerCloseCode = CompletableFuture<Int>()
    private val receiver = client.launch(Dispatchers.IO) {
        val partial = ByteArrayOutputStream()
        try {
            for (frame in session.incoming) {
                when (frame) {
                    is Frame.Text -> {
                        // UTF-8 characters may span fragments; decode the complete message only.
                        partial.write(frame.data)
                        if (frame.fin) {
                            messages.add(partial.toByteArray().decodeToString(throwOnInvalidSequence = true))
                            partial.reset()
                        }
                    }

                    is Frame.Ping -> session.send(Frame.Pong(frame.data))
                    is Frame.Pong -> Unit
                    is Frame.Close -> {
                        val reason = checkNotNull(frame.readReason()) { "Peer Close omitted its status code" }
                        // Raw sessions need a Close reply. Only this received frame proves peer closure.
                        peerCloseCode.complete(reason.code.toInt())
                        session.close(reason)
                        return@launch
                    }

                    is Frame.Binary -> Unit
                }
            }
            currentCoroutineContext().ensureActive()
            peerCloseCode.completeExceptionally(EOFException("WebSocket ended without a Close frame"))
        } catch (cause: Throwable) {
            // Canceling our receiver during cleanup cannot manufacture a peer termination.
            if (currentCoroutineContext().isActive) peerCloseCode.completeExceptionally(cause)
            else throw cause
        }
    }

    fun awaitTermination() = peerCloseCode.awaitPeerTermination()

    fun cancel() {
        receiver.cancel()
        session.cancel()
    }

    suspend fun join() {
        receiver.join()
        session.coroutineContext.job.join()
    }

    private fun nextText(): String = checkNotNull(messages.poll(15, TimeUnit.SECONDS)) { "No WebSocket snapshot" }

    fun nextJson(): JsonObject = Json.parseToJsonElement(nextText()).jsonObject

    fun remainingSnapshots(): List<JsonObject> {
        val queued = mutableListOf<String>()
        messages.drainTo(queued)
        return queued.map { Json.parseToJsonElement(it).jsonObject }
    }

    private fun awaitText(predicate: (JsonObject) -> Boolean): String {
        val deadline = TimeSource.Monotonic.markNow() + 15.seconds
        while (true) {
            val remaining = -deadline.elapsedNow()
            if (remaining <= Duration.ZERO) throw AssertionError("Expected WebSocket facts were not observed")
            val message = messages.poll(remaining.inWholeNanoseconds, TimeUnit.NANOSECONDS)
                ?: throw AssertionError("Expected WebSocket facts were not observed")
            val matches = predicate(Json.parseToJsonElement(message).jsonObject)
            if (deadline.hasPassedNow()) throw AssertionError("Expected WebSocket facts were not observed before the deadline")
            if (matches) return message
        }
    }

    fun awaitJson(predicate: (JsonObject) -> Boolean): JsonObject = Json.parseToJsonElement(awaitText(predicate)).jsonObject
}
