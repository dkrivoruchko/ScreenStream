package io.screenstream.mjpeg.http.media

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

private const val MAX_FRAME_BYTES = 32 * 1024 * 1024
private const val MAX_LINE_BYTES = 8192
private const val MAX_HEADER_BYTES = 16 * 1024

/** Independent, bounded wire reader; it does not use production framing or JPEG writers. */
private class MjpegMultipartReader(private val input: InputStream, boundary: String) {
    private val marker: String
    private var firstPart = true

    init {
        require(boundary.length in 1..200 && boundary.all { it.code in 32..126 }) { "Invalid multipart boundary" }
        marker = "--$boundary"
    }

    fun nextFrame(): ByteArray {
        if (firstPart) {
            check(readMjpegWireLine(input, "Multipart") == marker) { "Multipart boundary differs from its Content-Type" }
            firstPart = false
        }
        val headers = readMjpegWireHeaders(input, "Multipart")
        check(headers["content-type"] == "image/jpeg") { "Missing or invalid multipart Content-Type" }
        val lengthText = checkNotNull(headers["content-length"]) { "Missing multipart Content-Length" }
        check(lengthText.isNotEmpty() && lengthText.all { it in '0'..'9' }) { "Invalid multipart Content-Length" }
        val length = checkNotNull(lengthText.toIntOrNull()) { "Oversized multipart Content-Length" }
        val bytes = readJpegPayload(input, length)
        check(input.read() == '\r'.code && input.read() == '\n'.code) { "Missing multipart payload CRLF" }
        check(readMjpegWireLine(input, "Multipart") == marker) { "Missing or incorrect next multipart boundary" }
        return bytes
    }
}

private fun readMjpegWireLine(input: InputStream, framing: String): String {
    val bytes = ByteArrayOutputStream()
    while (bytes.size() < MAX_LINE_BYTES) {
        val next = input.read()
        if (next < 0) throw EOFException("$framing ended while reading framing")
        if (next == '\r'.code) {
            check(input.read() == '\n'.code) { "$framing line must end with CRLF" }
            return bytes.toString(Charsets.US_ASCII.name())
        }
        check(next in 32..126 || next == '\t'.code) { "Invalid $framing header byte" }
        bytes.write(next)
    }
    error("Oversized $framing line")
}

private fun readMjpegWireHeaders(input: InputStream, framing: String, section: String = "headers"): Map<String, String> {
    val headers = mutableMapOf<String, String>()
    var headerBytes = 0
    while (true) {
        val line = readMjpegWireLine(input, framing)
        headerBytes += line.length + 2
        check(headerBytes <= MAX_HEADER_BYTES) { "Oversized $framing $section" }
        if (line.isEmpty()) return headers
        val separator = line.indexOf(':')
        check(separator > 0) { "Malformed $framing header" }
        val name = line.substring(0, separator)
        check(name.matches(Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+"))) { "Malformed $framing header name" }
        val key = name.lowercase()
        check(key !in headers) { "Duplicate $framing header: $name" }
        headers[key] = line.substring(separator + 1).trim()
    }
}

internal fun readJpegPayload(input: InputStream, length: Int): ByteArray {
    require(length in 1..MAX_FRAME_BYTES) { "Invalid JPEG Content-Length: $length" }
    val bytes = ByteArray(length)
    var offset = 0
    while (offset < length) {
        val read = input.read(bytes, offset, length - offset)
        if (read < 0) throw EOFException("JPEG ended at $offset/$length bytes")
        if (read == 0) {
            val next = input.read()
            if (next < 0) throw EOFException("JPEG ended at $offset/$length bytes")
            bytes[offset++] = next.toByte()
        } else {
            offset += read
        }
    }
    return bytes
}

/** Test-only HTTP/1.1 viewer. Owning the socket lets its read budget interrupt Android blocking IO. */
internal class MjpegMultipartConnection(
    port: Int,
    private val socket: Socket = Socket(),
    private val elapsedMillis: () -> Long = SystemClock::elapsedRealtime,
) : Closeable {
    private var deadlineElapsedMillis: Long? = null
    private val input: InputStream
    private val reader: MjpegMultipartReader

    init {
        try {
            socket.connect(InetSocketAddress("127.0.0.1", port), 2_000)
            val wireInput = socket.getInputStream()
            val boundedSocketInput = object : InputStream() {
                override fun read(): Int {
                    beforeRead()
                    val value = wireInput.read()
                    checkDeadline()
                    return value
                }

                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    beforeRead()
                    val count = wireInput.read(bytes, offset, length)
                    checkDeadline()
                    return count
                }

                override fun available(): Int = wireInput.available()
            }
            // Guard every socket read, including repeated reads inside BufferedInputStream.read.
            val boundedInput = boundedSocketInput.buffered()
            socket.getOutputStream().apply {
                write(
                    ("GET /mjpeg HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n" +
                            "Accept-Encoding: identity\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII)
                )
                flush()
            }
            val headers = withinReadBudget(15_000) {
                check(readMjpegWireLine(boundedInput, "HTTP").matches(Regex("HTTP/1\\.[01] 200(?: .*)?"))) { "Expected HTTP 200" }
                readMjpegWireHeaders(boundedInput, "HTTP")
            }
            check(headers["content-encoding"].let { it == null || it.equals("identity", ignoreCase = true) }) { "Unsupported content encoding" }
            val type = checkNotNull(headers["content-type"]) { "Missing multipart Content-Type" }
            check(type.substringBefore(';').trim().equals("multipart/x-mixed-replace", ignoreCase = true)) { "Unexpected Content-Type: $type" }
            val boundary = type.split(';').drop(1).map { it.trim() }.singleOrNull { it.startsWith("boundary=", ignoreCase = true) }
                ?.substringAfter('=')?.trim()?.trim('"') ?: error("Missing multipart boundary: $type")
            val transfer = headers["transfer-encoding"]
            input = when {
                transfer != null -> {
                    check(transfer.equals("chunked", ignoreCase = true) && "content-length" !in headers) { "Unsupported transfer framing" }
                    ChunkedInput(boundedInput)
                }

                "content-length" in headers -> FixedLengthInput(boundedInput, checkNotNull(headers["content-length"]?.toLongOrNull()).also { require(it >= 0) })
                else -> boundedInput
            }
            reader = MjpegMultipartReader(input, boundary)
        } catch (failure: Throwable) {
            socket.close()
            throw failure
        }
    }

    fun nextFrame(): ByteArray = withinReadBudget(15_000) { reader.nextFrame() }

    fun awaitFrame(description: String, timeoutMillis: Long = 15_000, matches: (ByteArray) -> Boolean) {
        try {
            withinReadBudget(timeoutMillis) {
                while (true) {
                    val matched = matches(reader.nextFrame())
                    checkDeadline() // Matching/decoding may finish after the read itself.
                    if (matched) return@withinReadBudget
                }
            }
        } catch (failure: SocketTimeoutException) {
            throw SocketTimeoutException("Multipart did not deliver $description within its read budget").apply { initCause(failure) }
        }
    }

    fun assertResponseEnded(timeoutMillis: Long = 15_000) {
        check(!socket.isClosed) { "A locally closed viewer cannot prove server closure" }
        try {
            withinReadBudget(timeoutMillis) {
                val buffer = ByteArray(8192)
                try {
                    while (input.read(buffer) >= 0) {
                        // Drain the decoded response; every underlying read shares this budget.
                    }
                } catch (_: EOFException) {
                    // A transport EOF inside an unfinished HTTP chunk also ends the response.
                } catch (failure: SocketException) {
                    if (socket.isClosed) throw failure
                }
                // The final bytes can already be buffered when another thread closes the viewer.
                if (socket.isClosed) throw SocketException("Viewer closed locally during response drain")
            }
        } catch (failure: SocketTimeoutException) {
            throw AssertionError("Multipart response did not end before the deadline", failure)
        }
    }

    private fun beforeRead() {
        val remaining = checkNotNull(deadlineElapsedMillis) - elapsedMillis()
        if (remaining <= 0) throw SocketTimeoutException("Multipart aggregate read deadline expired")
        try {
            socket.soTimeout = remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        } catch (failure: SocketException) {
            // A local option failure must not count as peer termination during a drain.
            throw IOException("Cannot configure multipart read timeout", failure)
        }
    }

    private fun checkDeadline() {
        if (deadlineElapsedMillis?.let { elapsedMillis() >= it } == true) {
            throw SocketTimeoutException("Multipart aggregate read deadline expired")
        }
    }

    private fun <T> withinReadBudget(timeoutMillis: Long, action: () -> T): T {
        require(timeoutMillis > 0)
        check(deadlineElapsedMillis == null) { "Multipart read budgets cannot overlap" }
        deadlineElapsedMillis = elapsedMillis() + timeoutMillis
        try {
            val result = action()
            checkDeadline() // A late EOF is not a successful close receipt.
            return result
        } catch (failure: SocketTimeoutException) {
            socket.close()
            throw failure
        } finally {
            deadlineElapsedMillis = null
        }
    }

    override fun close() {
        socket.close() // Socket.close also interrupts a blocked read on another thread.
    }

    private class FixedLengthInput(private val input: InputStream, private var remaining: Long) : InputStream() {
        override fun read(): Int {
            if (remaining == 0L) return -1
            val value = input.read()
            if (value < 0) throw EOFException("Truncated HTTP response body")
            remaining--
            return value
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (remaining == 0L) return -1
            val count = input.read(bytes, offset, minOf(length.toLong(), remaining).toInt())
            if (count < 0) throw EOFException("Truncated HTTP response body")
            remaining -= count
            return count
        }
    }

    private class ChunkedInput(private val input: InputStream) : InputStream() {
        private var remaining = 0L
        private var footerPending = false
        private var ended = false

        private fun prepareChunk(): Boolean {
            if (ended) return false
            if (remaining == 0L) {
                if (footerPending) check(readMjpegWireLine(input, "HTTP").isEmpty()) { "Invalid HTTP chunk footer" }
                val length = readMjpegWireLine(input, "HTTP").substringBefore(';')
                check(length.isNotEmpty() && length.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) { "Invalid HTTP chunk length" }
                remaining = checkNotNull(length.toLongOrNull(16)) { "Oversized HTTP chunk length" }
                if (remaining == 0L) {
                    readMjpegWireHeaders(input, "HTTP", section = "headers/trailers")
                    ended = true
                    return false
                }
                footerPending = true
            }
            return true
        }

        override fun read(): Int {
            if (!prepareChunk()) return -1
            val value = input.read()
            if (value < 0) throw EOFException("Truncated HTTP chunk: $remaining bytes missing")
            remaining--
            return value
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (!prepareChunk()) return -1
            val count = input.read(bytes, offset, minOf(length.toLong(), remaining).toInt())
            if (count < 0) throw EOFException("Truncated HTTP chunk: $remaining bytes missing")
            remaining -= count
            return count
        }
    }
}

@RunWith(AndroidJUnit4::class)
internal class MjpegMultipartReaderTest {
    private val type = "Content-Type: image/jpeg\r\n"
    private val length = "Content-Length: 1\r\n"

    private fun reader(wire: String): MjpegMultipartReader =
        MjpegMultipartReader(ByteArrayInputStream(wire.toByteArray(Charsets.US_ASCII)), "fixture")

    private fun part(headers: String = type + length, payload: String = "X\r\n") =
        "--fixture\r\n$headers\r\n$payload"

    @Test
    fun binaryAndTextPartsUseDeclaredLengthsAcrossHeaderCaseChanges() {
        val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0x0a, 0xff.toByte(), 0xd9.toByte())
        val first = part(type + "Content-Length: 5\r\n", payload = "").toByteArray() + jpeg + "\r\n".toByteArray()
        val second = part(type.lowercase() + "content-length: 3\r\n", "XYZ\r\n").toByteArray()
        val reader = MjpegMultipartReader(ByteArrayInputStream(first + second + "--fixture\r\n".toByteArray()), "fixture")
        assertContentEquals(jpeg, reader.nextFrame())
        assertContentEquals("XYZ".toByteArray(), reader.nextFrame())
    }

    @Test
    fun rejectsInvalidDelimitersAndHeadersBeforeReadingAnOtherwiseValidBody() {
        val invalid = mapOf(
            "bare LF after boundary" to part().replaceFirst("\r\n", "\n"),
            "missing colon" to part().replaceFirst("Type:", "Type"),
            "bare LF after header" to part(type.replace("\r\n", "\n") + length),
            "wrong boundary" to part().replaceFirst("fixture", "other"),
            "missing media type" to part(length),
            "wrong media type" to part().replaceFirst("jpeg", "png"),
            "duplicate length" to part(type + length + length.lowercase()),
            "duplicate type" to part(type + type.lowercase() + length),
        )
        for ((name, wire) in invalid) {
            assertFailsWith<IllegalStateException>(name) { reader(wire).nextFrame() }
        }
    }

    @Test
    fun rejectsAbsentSignedOverflowingOrOutOfRangeLengths() {
        assertFailsWith<IllegalStateException> { reader(part(type)).nextFrame() }
        for (value in listOf("-1", "+1", "2147483648")) {
            assertFailsWith<IllegalStateException>(value) { reader(part(type + "Content-Length: $value\r\n")).nextFrame() }
        }
        for (value in listOf(0, 33_554_433)) {
            assertFailsWith<IllegalArgumentException>("length=$value") { reader(part(type + "Content-Length: $value\r\n")).nextFrame() }
        }
    }

    @Test
    fun boundsSingleLinesAndTheTotalHeaderBlockIndependently() {
        val oversizedLine = "X-Long: ${"x".repeat(8192)}\r\n"
        val oversizedBlock = (1..3).joinToString("") { "X-$it: ${"x".repeat(6000)}\r\n" }
        for ((reason, extra) in mapOf("line" to oversizedLine, "headers" to oversizedBlock)) {
            val failure = assertFailsWith<IllegalStateException>(reason) { reader(part(type + length + extra)).nextFrame() }
            assertTrue(failure.message.orEmpty().contains(reason))
        }
    }

    @Test
    fun aFrameRequiresItsDeclaredBytesAndTheCompleteNextBoundary() {
        assertFailsWith<EOFException> { reader(part(type + "Content-Length: 5\r\n", "XY")).nextFrame() }
        for (terminator in listOf("", "\n", "\rX", "--fixture\r\n")) {
            assertFailsWith<IllegalStateException>("terminator bytes=${terminator.toByteArray().toList()}") {
                reader(part(payload = "X$terminator")).nextFrame()
            }
        }
        for (incomplete in listOf("", "--fix")) {
            assertFailsWith<EOFException> { reader(part() + incomplete).nextFrame() }
        }
        for (invalid in listOf("--other\r\n", "--fixture--\r\n")) {
            assertFailsWith<IllegalStateException> { reader(part() + invalid).nextFrame() }
        }
    }

    @Test
    fun shortAndZeroBulkReadsPreserveTheNextPayloadByte() {
        val input = object : ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)) {
            private var emptyRead = true

            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                if (emptyRead) {
                    emptyRead = false
                    return 0
                }
                return super.read(bytes, offset, minOf(1, length))
            }
        }
        assertContentEquals(byteArrayOf(1, 2, 3), readJpegPayload(input, 3))
        assertContentEquals(byteArrayOf(4), readJpegPayload(input, 1))
    }
}

/** Actual Android loopback IO; these fixtures do not start capture, the module or production CIO. */
@RunWith(AndroidJUnit4::class)
internal class MjpegMultipartConnectionTest {
    private val boundaryLine = "--fixture\r\n".toByteArray(Charsets.US_ASCII)

    @Test(timeout = 15_000)
    fun multipartFramesSpanChunksAndTheFinalTrailerEndsTheResponse() {
        // Split the first payload, its CRLF and the next boundary across HTTP chunks.
        val first = boundaryLine + partBody("ABC")
        val chunks = chunk(first.copyOf(first.size - 4)) + chunk("BC\r".toByteArray()) +
                chunk("\n--fix".toByteArray()) + chunk("ture\r\n".toByteArray() + part("XYZ")) +
                "0\r\nX-End: done\r\n\r\n".toByteArray()
        withPeer({ socket, peer ->
            socket.getOutputStream().apply { write(headers("Transfer-Encoding: chunked\r\n") + chunks); flush() }
            peer.awaitClientClose(socket) // Decoded EOF must not require this physical socket to close.
        }) { port, _ ->
            MjpegMultipartConnection(port).use { connection ->
                assertContentEquals("ABC".toByteArray(), connection.nextFrame())
                connection.awaitFrame("second literal frame") { it.contentEquals("XYZ".toByteArray()) }
                connection.assertResponseEnded()
            }
        }
    }

    @Test(timeout = 15_000)
    fun fixedLengthEndsTheResponseWhileUnframedInputRequiresTransportEof() {
        for (fixedLength in listOf(false, true)) {
            val frame = boundaryLine + part("frame")
            withPeer({ socket, peer ->
                val framing = if (fixedLength) "Content-Length: ${frame.size}\r\n" else ""
                socket.getOutputStream().apply { write(headers(framing) + frame); flush() }
                if (fixedLength) peer.awaitClientClose(socket)
            }) { port, _ ->
                MjpegMultipartConnection(port).use { connection ->
                    assertContentEquals("frame".toByteArray(), connection.nextFrame())
                    connection.assertResponseEnded()
                }
            }
        }
    }

    @Test(timeout = 15_000)
    fun stalledFrameReadTimesOutAndClosesTheOwnedSocketBeforeFixtureCleanup() {
        withPeer({ socket, peer ->
            socket.getOutputStream().apply { write(headers()); flush() }
            peer.awaitClientClose(socket)
        }) { port, peer ->
            MjpegMultipartConnection(port).use { connection ->
                val started = SystemClock.elapsedRealtime()
                assertFailsWith<SocketTimeoutException> { connection.awaitFrame("stalled frame", 300) { true } }
                assertTrue(SystemClock.elapsedRealtime() - started < 3_000, "A stalled read exceeded its aggregate budget")
                assertTrue(peer.clientClosed.await(2, TimeUnit.SECONDS), "Timeout must close the exact client socket")
            }
        }
    }

    @Test(timeout = 15_000)
    fun progressingPayloadCannotRestartTheWholeFrameBudget() {
        val writes = AtomicInteger()
        withPeer({ socket, peer ->
            val output = socket.getOutputStream()
            output.write(headers() + "--fixture\r\nContent-Type: image/jpeg\r\nContent-Length: 10000\r\n\r\n".toByteArray())
            output.flush()
            try {
                while (!peer.stop.await(25, TimeUnit.MILLISECONDS)) {
                    output.write('x'.code)
                    output.flush()
                    writes.incrementAndGet()
                }
            } catch (_: SocketException) {
                peer.clientClosed.countDown()
            }
        }) { port, peer ->
            MjpegMultipartConnection(port).use { connection ->
                val started = SystemClock.elapsedRealtime()
                assertFailsWith<SocketTimeoutException> { connection.awaitFrame("progressing frame", 400) { true } }
                assertTrue(peer.clientClosed.await(2, TimeUnit.SECONDS), "Client must disconnect before fixture cleanup")
                assertTrue(writes.get() >= 2, "The peer must continue sending while parsing is pending")
                assertTrue(SystemClock.elapsedRealtime() - started < 3_000, "Payload progress extended the aggregate budget")
            }
        }
    }

    @Test(timeout = 15_000)
    fun bufferedBulkReadsRefreshTheBudgetBeforeEveryAvailableSocketRead() {
        withPeer({ socket, peer ->
            socket.getOutputStream().apply { write(headers() + boundaryLine + part("x".repeat(12_288))); flush() }
            peer.awaitClientClose(socket, allowTransportError = true)
        }) { port, peer ->
            val socket = ShortReadSocket()
            // Force the clock past the deadline inside the buffered read, independent of OS packet sizes.
            MjpegMultipartConnection(port, socket) { socket.elapsed }.use { connection ->
                socket.measureReads = true
                assertFailsWith<SocketTimeoutException> { connection.awaitFrame("buffered bulk payload", 200) { true } }
                assertTrue(socket.measuredReads >= 2, "Expected repeated reads")
                assertTrue(socket.bytesRead < 12_288, "The deadline must interrupt the payload before completion")
                assertTrue(peer.clientClosed.await(2, TimeUnit.SECONDS), "The peer must observe client termination before cleanup")
            }
        }
    }

    @Test(timeout = 15_000)
    fun matchingFrameThatFinishesDecodingAfterTheBudgetCannotPass() {
        withPeer({ socket, peer ->
            socket.getOutputStream().apply { write(headers() + boundaryLine + part("matching")); flush() }
            peer.awaitClientClose(socket)
        }) { port, peer ->
            var elapsed = 0L
            MjpegMultipartConnection(port) { elapsed }.use { connection ->
                var matcherEntered = false
                assertFailsWith<SocketTimeoutException> {
                    connection.awaitFrame("late decoded match", 300) {
                        matcherEntered = true
                        elapsed = 301L
                        true
                    }
                }
                assertTrue(matcherEntered)
                assertTrue(peer.clientClosed.await(2, TimeUnit.SECONDS))
            }
        }
    }

    @Test(timeout = 15_000)
    fun responseDrainTimeoutClosesTheViewerBeforeFixtureCleanup() {
        withPeer({ socket, peer ->
            socket.getOutputStream().apply { write(headers()); flush() }
            peer.awaitClientClose(socket)
        }) { port, peer ->
            MjpegMultipartConnection(port).use { connection ->
                val failure = assertFailsWith<AssertionError> { connection.assertResponseEnded(150) }
                assertIs<SocketTimeoutException>(failure.cause)
                assertTrue(peer.clientClosed.await(2, TimeUnit.SECONDS), "Drain timeout must close the viewer")
            }
        }
    }

    @Test(timeout = 15_000)
    fun settingTheRemainingDrainBudgetCannotProvePeerClosure() {
        withPeer({ socket, peer ->
            socket.getOutputStream().apply { write(headers()); flush() }
            peer.awaitClientClose(socket)
        }) { port, _ ->
            val failure = SocketException("Local timeout setting failed")
            val socket = object : Socket() {
                var failOnSet = false
                var requestedTimeout = 0
                override fun setSoTimeout(timeout: Int) {
                    if (failOnSet) {
                        requestedTimeout = timeout
                        throw failure
                    }
                    super.setSoTimeout(timeout)
                }
            }
            MjpegMultipartConnection(port, socket) { 0L }.use { viewer ->
                socket.failOnSet = true
                val thrown = assertFailsWith<IOException> { viewer.assertResponseEnded(12_000) }
                assertSame(failure, thrown.cause)
                assertEquals(12_000, socket.requestedTimeout)
            }
        }
    }

    @Test(timeout = 15_000)
    fun lateTransportEofCannotConfirmResponseEnd() {
        withPeer({ socket, _ ->
            socket.getOutputStream().write(headers())
        }) { port, _ ->
            var elapsed = 0L
            val socket = object : Socket() {
                override fun getInputStream(): InputStream {
                    val input = super.getInputStream()
                    return object : FilterInputStream(input) {
                        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                            val count = super.read(bytes, offset, length)
                            if (count < 0) elapsed = 150L
                            return count
                        }
                    }
                }
            }
            MjpegMultipartConnection(port, socket) { elapsed }.use { connection ->
                val failure = assertFailsWith<AssertionError> { connection.assertResponseEnded(150) }
                assertIs<SocketTimeoutException>(failure.cause)
                assertEquals(150L, elapsed)
                assertTrue(socket.isClosed)
            }
        }
    }

    @Test(timeout = 15_000)
    fun aCompletedReadBudgetCannotCloseTheNextRead() {
        val next = CountDownLatch(1)
        withPeer({ socket, peer ->
            val output = socket.getOutputStream()
            output.write(headers() + boundaryLine + part("first"))
            output.flush()
            check(next.await(5, TimeUnit.SECONDS))
            if (!peer.stop.await(450, TimeUnit.MILLISECONDS)) {
                output.write(part("second"))
                output.flush()
            }
            peer.awaitClientClose(socket)
        }) { port, _ ->
            MjpegMultipartConnection(port).use { connection ->
                connection.awaitFrame("first", 300) { it.contentEquals("first".toByteArray()) }
                next.countDown()
                connection.awaitFrame("second", 2_000) { it.contentEquals("second".toByteArray()) }
            }
        }
    }

    @Test(timeout = 15_000)
    fun closingTheOwnerInterruptsAnEnteredAndroidSocketReadAndDoesNotProvePeerClosure() {
        withPeer({ socket, peer ->
            socket.getOutputStream().apply { write(headers()); flush() }
            peer.awaitClientClose(socket)
        }) { port, _ ->
            val socket = ObservedSocket()
            MjpegMultipartConnection(port, socket).use { connection ->
                val executor = Executors.newSingleThreadExecutor()
                socket.observe.set(true)
                val reading = executor.submit<Throwable?> { runCatching { connection.assertResponseEnded() }.exceptionOrNull() }
                try {
                    assertTrue(socket.readEntered.await(2, TimeUnit.SECONDS), "The worker must enter the actual socket input")
                    connection.close()
                    assertIs<SocketException>(reading.get(2, TimeUnit.SECONDS))
                    assertTrue(socket.readExited.await(2, TimeUnit.SECONDS))
                } finally {
                    connection.close()
                    executor.shutdownNow()
                    assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS), "Reader worker did not terminate")
                }
            }
        }
    }

    @Test(timeout = 15_000)
    fun truncatedChunkAndPeerResetRemainTransportTerminationReceipts() {
        for (reset in listOf(false, true)) {
            val allowTermination = CountDownLatch(1)
            withPeer({ socket, _ ->
                socket.getOutputStream().apply { write(headers("Transfer-Encoding: chunked\r\n") + "10\r\npartial".toByteArray()); flush() }
                check(allowTermination.await(5, TimeUnit.SECONDS))
                if (reset) socket.setSoLinger(true, 0)
            }) { port, _ ->
                MjpegMultipartConnection(port).use {
                    allowTermination.countDown()
                    it.assertResponseEnded()
                }
            }
        }
    }

    @Test(timeout = 15_000)
    fun unsupportedEncodingAndMalformedOrOversizedHttpFramingFail() {
        val responses = mapOf(
            "HTTP 200" to headers(status = "404 Not Found"),
            "Unexpected Content-Type" to headers(type = "image/jpeg"),
            "content encoding" to headers("Content-Encoding: gzip\r\n"),
            "mixed transfer" to headers("Transfer-Encoding: gzip, chunked\r\n"),
            "conflicting framing" to headers("Transfer-Encoding: chunked\r\nContent-Length: 0\r\n"),
            "long HTTP line" to headers("X-Long: ${"x".repeat(8192)}\r\n"),
            "large HTTP headers" to headers((1..3).joinToString("") { "X-$it: ${"x".repeat(6000)}\r\n" }),
        )
        for ((name, response) in responses) withPeer({ socket, _ ->
            socket.getOutputStream().write(response)
        }) { port, _ ->
            val socket = Socket()
            assertFailsWith<IllegalStateException>(name) { MjpegMultipartConnection(port, socket).close() }
            assertTrue(socket.isClosed, "A rejected $name response leaked its socket")
        }
        for (body in listOf("-1\r\n", "1\r\nXoops\r\n", "0\r\nX-Long: ${"x".repeat(8192)}\r\n\r\n")) {
            withPeer({ socket, _ ->
                socket.getOutputStream().apply { write(headers("Transfer-Encoding: chunked\r\n") + body.toByteArray()); flush() }
            }) { port, _ ->
                MjpegMultipartConnection(port).use { connection ->
                    assertFailsWith<IllegalStateException>("body: ${body.take(16)}") { connection.assertResponseEnded() }
                }
            }
        }
    }

    @Test(timeout = 15_000)
    fun truncatedHttpChunkCannotProduceAMultipartFrame() {
        val completeChunk = chunk(boundaryLine + partBody("frame"))
        withPeer({ socket, _ ->
            val output = socket.getOutputStream()
            output.write(headers("Transfer-Encoding: chunked\r\n"))
            // Omit the last two payload bytes, the part CRLF and the chunk CRLF.
            output.write(completeChunk, 0, completeChunk.size - 6)
        }) { port, _ ->
            MjpegMultipartConnection(port).use { connection ->
                val failure = assertFailsWith<EOFException> { connection.nextFrame() }
                assertEquals("Truncated HTTP chunk: 4 bytes missing", failure.message)
            }
        }
    }

    @Test(timeout = 15_000)
    fun localCloseDuringDrainCannotPassWhenTheResponseEndIsAlreadyKnown() {
        withPeer({ socket, peer ->
            socket.getOutputStream().write(headers("Content-Length: 0\r\n"))
            peer.awaitClientClose(socket)
        }) { port, _ ->
            val socket = Socket()
            var closeOnNextBudget = false
            MjpegMultipartConnection(port, socket) {
                // The drain budget starts after the open-socket check. A zero-length body
                // reaches decoded EOF without another socket read that could signal closure.
                if (closeOnNextBudget) {
                    closeOnNextBudget = false
                    socket.close()
                }
                SystemClock.elapsedRealtime()
            }.use { viewer ->
                closeOnNextBudget = true
                val failure = assertFailsWith<SocketException> { viewer.assertResponseEnded() }
                assertEquals("Viewer closed locally during response drain", failure.message)
            }
        }
    }

    private fun headers(
        extra: String = "",
        status: String = "200 OK",
        type: String = "multipart/x-mixed-replace; boundary=fixture",
    ): ByteArray = "HTTP/1.1 $status\r\nContent-Type: $type\r\n$extra\r\n".toByteArray(Charsets.US_ASCII)

    private fun part(payload: String): ByteArray = partBody(payload) + boundaryLine

    private fun partBody(payload: String): ByteArray =
        "Content-Type: image/jpeg\r\nContent-Length: ${payload.length}\r\n\r\n$payload\r\n".toByteArray(Charsets.US_ASCII)

    private fun chunk(bytes: ByteArray): ByteArray = "${bytes.size.toString(16)};fixture=yes\r\n".toByteArray() + bytes + "\r\n".toByteArray()

    private class Peer {
        val stop = CountDownLatch(1)
        val clientClosed = CountDownLatch(1)

        fun awaitClientClose(socket: Socket, allowTransportError: Boolean = false) {
            try {
                assertEquals(-1, socket.getInputStream().read())
            } catch (failure: SocketException) {
                if (!allowTransportError || socket.isClosed || stop.count == 0L) throw failure
            }
            clientClosed.countDown()
        }
    }

    private fun withPeer(serve: (Socket, Peer) -> Unit, assertions: (Int, Peer) -> Unit) {
        val peer = Peer()
        val accepted = AtomicReference<Socket>()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val executor = Executors.newSingleThreadExecutor()
            val worker = executor.submit {
                try {
                    server.accept().use { socket ->
                        accepted.set(socket)
                        socket.soTimeout = 5_000
                        val request = StringBuilder()
                        while (!request.endsWith("\r\n\r\n")) {
                            val value = socket.getInputStream().read()
                            if (value < 0) throw EOFException("No viewer request")
                            check(request.length < 4096)
                            request.append(value.toChar())
                        }
                        assertTrue(request.contains("Accept-Encoding: identity\r\n"))
                        serve(socket, peer)
                    }
                } catch (failure: SocketException) {
                    if (peer.stop.count != 0L) throw failure
                }
            }
            var failure: Throwable? = null
            fun attempt(action: () -> Unit) {
                try {
                    action()
                } catch (cause: Throwable) {
                    val primary = failure
                    if (primary == null) failure = cause else if (primary !== cause) primary.addSuppressed(cause)
                }
            }
            try {
                attempt { assertions(server.localPort, peer) }
            } finally {
                peer.stop.countDown()
                attempt { accepted.get()?.close() }
                attempt { server.close() }
                attempt { worker.get(5, TimeUnit.SECONDS) }
                attempt {
                    executor.shutdownNow()
                    assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS), "Peer worker did not terminate")
                }
            }
            failure?.let { throw it }
        }
    }

    private class ObservedSocket : Socket() {
        val observe = AtomicBoolean()
        val readEntered = CountDownLatch(1)
        val readExited = CountDownLatch(1)

        override fun getInputStream(): InputStream {
            val input = super.getInputStream()
            return object : InputStream() {
                override fun read(): Int = observed { input.read() }
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int = observed { input.read(bytes, offset, length) }

                private fun observed(read: () -> Int): Int {
                    val watching = observe.get()
                    if (watching) readEntered.countDown()
                    try {
                        return read()
                    } finally {
                        if (watching) readExited.countDown()
                    }
                }
            }
        }
    }

    private class ShortReadSocket : Socket() {
        var measureReads = false
        var measuredReads = 0
        var bytesRead = 0
        val elapsed: Long get() = measuredReads * 25L

        override fun getInputStream(): InputStream {
            val input = super.getInputStream()
            return object : InputStream() {
                override fun available(): Int = input.available()
                override fun read(): Int = input.read()
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    val count = input.read(bytes, offset, minOf(64, length))
                    if (measureReads && count > 0) {
                        measuredReads++
                        bytesRead += count
                    }
                    return count
                }
            }
        }
    }
}
