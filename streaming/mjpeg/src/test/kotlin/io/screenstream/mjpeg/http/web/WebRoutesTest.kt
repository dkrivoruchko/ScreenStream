package io.screenstream.mjpeg.http.web

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.response.respond
import io.ktor.server.routing.RoutingRoot
import io.ktor.server.testing.runTestApplication
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import io.ktor.websocket.CloseReason
import io.ktor.websocket.DefaultWebSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketExtension
import io.ktor.websocket.readReason
import io.screenstream.mjpeg.MjpegKoinTestRule
import io.screenstream.mjpeg.http.CioHttpListener
import io.screenstream.mjpeg.http.ControlledHttpListener
import io.screenstream.mjpeg.http.HttpAccess
import io.screenstream.mjpeg.http.HttpDelivery.MediaFormat
import io.screenstream.mjpeg.http.HttpDelivery.ServerState
import io.screenstream.mjpeg.http.HttpListener
import io.screenstream.mjpeg.http.KtorHttpDelivery
import io.screenstream.mjpeg.http.MultipartReader
import io.screenstream.mjpeg.http.RawHttpConnection
import io.screenstream.mjpeg.http.UnstartedHttpListenerFixture
import io.screenstream.mjpeg.http.awaitHttpInfo
import io.screenstream.mjpeg.http.httpTestAddress
import io.screenstream.mjpeg.http.httpTestContext
import io.screenstream.mjpeg.http.httpTestPageSettings
import io.screenstream.mjpeg.http.httpTestProtectedAccessSettings
import io.screenstream.mjpeg.http.media.JpegStore.ImageKind
import io.screenstream.mjpeg.http.readHttpResponseHeaders
import io.screenstream.mjpeg.http.stopHttpTestDelivery
import io.screenstream.mjpeg.http.unusedLoopbackPort
import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.settings.SecretValue
import io.screenstream.mjpeg.settings.StreamBehaviorSettings.PostStopImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private const val LOCAL_HOST = "127.0.0.1:8080"
private const val LOCAL_ORIGIN = "http://$LOCAL_HOST"
private const val FORM = "application/x-www-form-urlencoded"
private const val SNAPSHOT_LIMIT = 256 * 1024
private val mediaPaths = mapOf("/jpeg" to MediaFormat.Jpeg, "/mjpeg" to MediaFormat.Mjpeg)
private val allowedMethods = mapOf(
    "/" to "GET",
    "/favicon.ico" to "GET",
    "/pin" to "POST",
    "/jpeg" to "GET, OPTIONS",
    "/mjpeg" to "GET, OPTIONS",
    "/ws" to "GET",
)

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
internal class WebRoutesTest {
    @Test
    fun hostSyntaxThenAuthorityThenListenerAreCheckedBeforeRouting() = withRoutes {
        for (host in listOf(LOCAL_HOST, "localhost:8080")) {
            get("/missing", host).assertResponse(404)
        }
        val rejectedHosts = mapOf(
            "127.0.0.2:8080" to 403,
            "example.com:8080" to 403,
            "[v1.fe80]:8080" to 403,
            "127.0.0.1:8081" to 403,
            "127.0.0.1" to 403,
            "user@$LOCAL_HOST" to 400,
            "$LOCAL_HOST/path" to 400,
            "$LOCAL_HOST?query" to 400,
            "$LOCAL_HOST#fragment" to 400,
            "127.0.0.1:word" to 400,
            "é:8080" to 400,
        )
        for ((host, status) in rejectedHosts) {
            get("/?token=", host) {
                header("X-Forwarded-Host", LOCAL_HOST)
                header("Forwarded", "host=$LOCAL_HOST")
            }.assertResponse(status, tokenPresent = true)
        }

        handler.active = false
        for (path in allowedMethods.keys + "/missing") {
            for (suffix in listOf("", "?token=")) {
                for ((host, status) in mapOf("bad/authority" to 400, "127.0.0.2:8080" to 403, LOCAL_HOST to 503)) {
                    val response = get(path + suffix, host)
                    response.assertResponse(status, tokenPresent = suffix.isNotEmpty())
                    assertNull(response.headers[HttpHeaders.AccessControlAllowOrigin])
                    assertNull(response.headers[HttpHeaders.RetryAfter])
                }
            }
            request(path, HttpMethod.Options).assertResponse(503)
            request(path, HttpMethod.Options, "bad/authority").assertResponse(400)
        }
        get("/jpeg?token=value").assertResponse(503, tokenPresent = true)
        assertNull(handler.lastMedia)
    }

    @Test
    fun localhostRequiresALoopbackListener() = withRoutes(host = "192.0.2.1") {
        get("/", "192.0.2.1:8080").assertResponse(200)
        get("/", "localhost:8080").assertResponse(403)
    }

    @Test
    fun omittedPortMeansHttpDefaultForBothHostAndOrigin() = withRoutes(host = "::1", port = 80) {
        get("/", "[::1]").assertResponse(200)
        get("/", "localhost").assertResponse(200)
        get("/", "[::2]").assertResponse(403)
        pin(host = "[::1]", origin = "http://[::1]").assertResponse(204)
        pin(host = "[::1]", origin = "http://[0:0:0:0:0:0:0:1]").assertResponse(403)
        assertEquals(1, handler.verifications)
    }

    @Test
    fun hostMatchesAddressBytesButOriginUsesTheHostSpelling() = withRoutes(host = "2001:db8::1") {
        val host = "[2001:db8::1]:8080"
        get("/", host).assertResponse(200)
        get("/", "[2001:DB8:0:0:0:0:0:1]:8080").assertResponse(200)
        get("/", "[2001:db8::1]:word").assertResponse(400)
        get("/", "[2001:db8::1%lo]:8080").assertResponse(403)
        pin(host = host, origin = "http://$host", referer = "http://foreign:8080/page").assertResponse(204)
        pin(host = host, origin = "http://[2001:db8:0:0:0:0:0:1]:8080", referer = "http://$host/page").assertResponse(403)
        pin(host = host, origin = "http://$host/path", referer = "http://$host/page").assertResponse(403)
        pin(host = host, origin = null, referer = "http://$host/page?query=1").assertResponse(204)
        pin(host = host, origin = null).assertResponse(403)
        assertEquals(2, handler.verifications)
    }

    @Test
    fun knownPathsAdvertiseOnlyTheirSupportedMethods() = withRoutes {
        for ((path, allow) in allowedMethods) {
            val methods = listOf(HttpMethod.Head, HttpMethod.Put, HttpMethod.Delete) + when (path) {
                "/pin" -> listOf(HttpMethod.Get)
                in mediaPaths -> listOf(HttpMethod.Post)
                else -> emptyList()
            }
            for (method in methods) {
                val response = request(path, method)
                response.assertResponse(405, message = "$method $path")
                assertEquals(allow, response.headers[HttpHeaders.Allow], "$method $path")
            }
        }
    }

    @Test
    fun onlyMediaOptionsAdvertiseCorsRegardlessOfRequestedMethodHeadersOrCredentials() = withRoutes {
        for (path in allowedMethods.keys + "/missing") {
            for (origin in listOf(null, "null", "https://foreign.example")) {
                for (preflight in listOf(false, true)) {
                    val response = request(path, HttpMethod.Options) {
                        origin?.let { header(HttpHeaders.Origin, it) }
                        if (preflight) {
                            header(HttpHeaders.AccessControlRequestMethod, "DELETE")
                            header(HttpHeaders.AccessControlRequestHeaders, "X-Custom")
                            header(HttpHeaders.Cookie, handler.cookieHeader())
                        }
                    }
                    val fields = response.headers
                    assertEquals(allowedMethods[path], fields[HttpHeaders.Allow], path)
                    assertNull(fields[HttpHeaders.AccessControlAllowCredentials])
                    if (path in mediaPaths) {
                        response.assertResponse(204)
                        assertEquals("*", fields[HttpHeaders.AccessControlAllowOrigin])
                        assertEquals("GET, OPTIONS", fields[HttpHeaders.AccessControlAllowMethods])
                        assertEquals("Content-Type, Range", fields[HttpHeaders.AccessControlAllowHeaders])
                    } else {
                        response.assertResponse(if (path in allowedMethods) 405 else 404)
                        assertNull(fields[HttpHeaders.AccessControlAllowOrigin])
                    }
                }
            }
        }
        assertNull(handler.lastMedia)
    }

    @Test
    fun packagedPageAndIconStayPublicAndOnlySuccessfulHtmlUsesGzip() = withRoutes {
        val assets = httpTestContext().assets
        val html = assets.open("mjpeg/index.html").use { it.readBytes() }
        val cookie = handler.cookieHeader()
        for (configured in listOf(false, true)) {
            if (configured) handler.webState.value = viewerState("Configured title").copy(accessOpen = false)
            for (gzip in listOf(false, true)) {
                val page = get("/") {
                    if (gzip) header(HttpHeaders.AcceptEncoding, "gzip")
                    if (configured) header(HttpHeaders.Cookie, cookie)
                }
                page.assertResponse(200)
                assertTrue(page.headers[HttpHeaders.ContentType].orEmpty().startsWith("text/html"))
                assertNull(page.headers[HttpHeaders.SetCookie])
                assertEquals(if (gzip) "gzip" else null, page.headers[HttpHeaders.ContentEncoding])
                val body = page.body<ByteArray>()
                assertContentEquals(html, if (gzip) GZIPInputStream(body.inputStream()).use { it.readBytes() } else body)
            }
        }
        for ((path, status) in mapOf("/?token=" to 303, "/favicon.ico" to 200, "/jpeg" to 403, "/mjpeg" to 403, "/missing" to 404)) {
            val response = get(path) { header(HttpHeaders.AcceptEncoding, "gzip") }
            response.assertResponse(status, tokenPresent = path == "/?token=")
            assertNull(response.headers[HttpHeaders.ContentEncoding], path)
            assertNull(response.headers[HttpHeaders.SetCookie])
            if (path == "/favicon.ico") {
                assertTrue(response.headers[HttpHeaders.ContentType].orEmpty().startsWith("image/x-icon"))
                assertContentEquals(assets.open("mjpeg/favicon.ico").use { it.readBytes() }, response.body<ByteArray>())
            }
        }
        handler.openAccess()
        val page = get("/")
        page.assertResponse(200)
        assertContentEquals(html, page.body<ByteArray>())
        assertNull(page.headers[HttpHeaders.SetCookie])
    }

    @Test
    fun tokenRedirectOnlySetsTheExistingCookieForACurrentProtectedLink() = withRoutes {
        val token = handler.token()
        val cookie = handler.cookieHeader()
        for (open in listOf(false, true)) {
            if (open) handler.openAccess()
            for ((supplied, sendCookie) in listOf("" to false, "wrong" to false, token to false, token to true, "wrong" to true)) {
                val response = get("/?token=$supplied") {
                    if (sendCookie) header(HttpHeaders.Cookie, cookie)
                }
                response.assertResponse(303, tokenPresent = true)
                assertEquals("/", response.headers[HttpHeaders.Location])
                if (open || supplied != token) assertNull(response.headers[HttpHeaders.SetCookie])
                else response.assertViewingCookie(cookie)
            }
        }
    }

    @Test
    fun rejectedPinOriginsLeaveTheBodyAndAttemptBudgetUntouched() = withRoutes {
        val unread = ByteChannel(autoFlush = true)
        try {
            unread.writeFully(byteArrayOf(42))
            pin(origin = null, input = unread).assertResponse(403)
            unread.assertMarker(42)
        } finally {
            unread.cancel(null)
        }
        pin(origin = null, referer = "http://127.0.0.2:8080/page").assertResponse(403)
        for (origin in listOf(
            "null", "https://$LOCAL_HOST", "http://127.0.0.2:8080", "http://127.0.0.1:8081",
            "http://user@$LOCAL_HOST", "$LOCAL_ORIGIN/#fragment", "$LOCAL_ORIGIN/page", "$LOCAL_ORIGIN?query",
        )) {
            pin(origin = origin, referer = "$LOCAL_ORIGIN/page?x=1").assertResponse(403)
        }
        assertTrue(handler.receivedPins.isEmpty())
        repeat(5) { index ->
            pin("pin=000000", forwarded = "198.51.100.$index").assertResponse(if (index == 4) 429 else 403)
        }
        handler.nowMillis = 60_000
        pin(origin = null, referer = "$LOCAL_ORIGIN/page?x=1").assertResponse(204)
    }

    @Test
    fun malformedFormsSpendAttemptsAndRetryAfterRoundsUpToWholeSeconds() = withRoutes {
        for (body in listOf("pin=123456&pin=123456", "other=123456", "pin=", "pin=%GG")) {
            val response = pin(body)
            response.assertResponse(403)
            assertNull(response.headers[HttpHeaders.SetCookie])
        }
        val blocked = pin(type = "text/plain")
        assertEquals(listOf(null, null, "", null, null), handler.receivedPins)
        blocked.assertResponse(429)
        assertEquals("60", blocked.headers[HttpHeaders.RetryAfter])
        assertNull(blocked.headers[HttpHeaders.SetCookie])
        for ((elapsed, retry) in listOf(1_001L to "59", 58_000L to "2", 58_800L to "2")) {
            handler.nowMillis = elapsed
            val response = pin()
            response.assertResponse(429)
            assertEquals(retry, response.headers[HttpHeaders.RetryAfter])
            assertNull(response.headers[HttpHeaders.SetCookie])
        }
        handler.nowMillis = 60_000
        val exact = "pin=123456&padding=".padEnd(256, 'x')
        val accepted = pin(exact, type = FORM)
        accepted.assertResponse(204)
        accepted.assertViewingCookie(handler.cookieHeader())
        handler.openAccess()
        val open = pin("other=irrelevant")
        open.assertResponse(204)
        assertNull(open.headers[HttpHeaders.SetCookie])
    }

    @Test
    fun pinFormPreservesWhitespaceAndMatchesTheExactFieldName() = withRoutes {
        for (body in listOf("pin= 123456", "pin=123456 ", " pin=123456", "PIN=123456")) {
            pin(body).assertResponse(403)
        }
        val encoded = pin("other=a%26b&%70i%6E=%31%32%33%34%35%36")
        encoded.assertResponse(204)
        encoded.assertViewingCookie(handler.cookieHeader())
        pin("pin=123+456").assertResponse(403)
        pin("pin=123456&other=%GG").assertResponse(403)
        assertEquals(listOf(" 123456", "123456 ", null, null, "123456", "123 456", null), handler.receivedPins)
    }

    @Test
    fun bareAndEmptyPinFieldsCountAsOccurrencesInEitherOrder() = withRoutes {
        for (empty in listOf("pin", "%70in=")) {
            for (body in listOf("$empty&pin=123456", "pin=123456&$empty")) {
                val response = pin(body)
                response.assertResponse(403)
                assertNull(response.headers[HttpHeaders.SetCookie])
            }
        }
        assertEquals(List<String?>(4) { null }, handler.receivedPins)
    }

    @Test
    fun malformedContentTypeReachesVerificationAsAMissingPin() = runBlocking {
        val handler = RouteHandler()
        withListener(handler) { port, _ ->
            val headers = listOf("Origin: http://127.0.0.1:$port", "Content-Type: application")
            RawHttpConnection(port, "/pin", headers, requestBody = "pin=123456").use {
                assertEquals(403, it.status)
                assertCommonHeaders(it.headers::get)
                assertNull(it.headers[HttpHeaders.SetCookie])
            }
        }
        assertEquals(listOf<String?>(null), handler.receivedPins)
    }

    @Test
    fun pinSizeCountsEncodedBytesAndStopsAfterTheFirstExcessByte() = withRoutes {
        val exact = "pin=123456&padding=" + "雪".repeat(79)
        assertEquals(256, exact.encodeToByteArray().size)
        pin(exact).assertResponse(204)
        pin(exact + "x").assertResponse(403)
        val input = ByteChannel(autoFlush = true)
        try {
            input.writeFully((exact + "yz").encodeToByteArray())
            val response = pin(input = input)
            response.assertResponse(403)
            assertNull(response.headers[HttpHeaders.SetCookie])
            input.assertMarker('z'.code)
            assertEquals(listOf("123456", null, null), handler.receivedPins)
        } finally {
            input.cancel(null)
        }
    }

    @Test
    fun unsupportedTypesSkipReadingAndNonAsciiDigitsReachVerificationUnchanged() = withRoutes {
        for (type in listOf("text/plain", null)) {
            val input = ByteChannel(autoFlush = true)
            try {
                input.writeFully(byteArrayOf(42))
                val response = pin(input = input, type = type)
                response.assertResponse(403)
                assertNull(response.headers[HttpHeaders.SetCookie])
                input.assertMarker(42)
            } finally {
                input.cancel(null)
            }
        }
        pin("pin=１２３４５６").assertResponse(403)
        assertEquals(listOf(null, null, "１２３４５６"), handler.receivedPins)
    }

    @Test
    fun listenerRetiredWhileReadingPinReturnsUnavailableWithoutVerification() = withRoutes {
        val channel = ByteChannel(autoFlush = true)
        val entered = CompletableDeferred<Unit>()
        val input = object : ByteReadChannel by channel {
            override suspend fun awaitContent(min: Int): Boolean {
                entered.complete(Unit)
                return channel.awaitContent(min)
            }
        }
        try {
            withTimeout(5.seconds) {
                val response = async { pin(input = input) }
                entered.await()
                handler.active = false
                channel.writeFully("pin=123456".encodeToByteArray())
                channel.flushAndClose()
                val unavailable = response.await()
                unavailable.assertResponse(503)
                assertNull(unavailable.headers[HttpHeaders.SetCookie])
                assertNull(unavailable.headers[HttpHeaders.RetryAfter])
            }
            assertEquals(listOf<String?>("123456"), handler.receivedPins)
            assertEquals(0, handler.verifications)
        } finally {
            channel.cancel(null)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun interruptedPinReadsNeverConsumeAttempts() = runBlocking {
        // Ktor also uses a real client dispatcher. Only advance the server clock once the read has started.
        val scheduler = TestCoroutineScheduler()
        val failures = Channel<Throwable>(Channel.UNLIMITED)
        val listener = UnstartedHttpListenerFixture()
        val handler = RouteHandler()
        try {
            runTestApplication {
                engine { dispatcher = UnconfinedTestDispatcher(scheduler) }
                application {
                    intercept(ApplicationCallPipeline.Monitoring) {
                        try {
                            proceed()
                        } catch (cause: Throwable) {
                            failures.trySend(cause)
                            throw cause
                        }
                    }
                    WebRoutes(httpTestContext(), handler).installRoutes(this, listener.listener)
                }
                val routes = RouteClient(client, handler)
                val readError = IOException("Request body interrupted")
                for (failure in ReadFailure.entries) {
                    val source = ByteChannel()
                    val readStarted = CompletableDeferred<Job>()
                    val input = object : ByteReadChannel by source {
                        override suspend fun awaitContent(min: Int): Boolean {
                            readStarted.complete(currentCoroutineContext().job)
                            if (failure == ReadFailure.IO) source.cancel(readError)
                            return source.awaitContent(min)
                        }
                    }
                    try {
                        withTimeout(5.seconds) {
                            // The engine may translate a failed receive to a response or propagate it.
                            // Monitoring above records the original cause in either case.
                            val response = async(Dispatchers.Default) { runCatching { routes.pin(input = input) } }
                            val reading = readStarted.await()
                            when (failure) {
                                ReadFailure.IO -> Unit
                                ReadFailure.CANCELLED -> reading.cancel()
                                ReadFailure.TIMEOUT -> {
                                    scheduler.advanceTimeBy(4_999.milliseconds)
                                    scheduler.runCurrent()
                                    assertFalse(response.isCompleted)
                                    assertTrue(failures.tryReceive().isFailure)
                                    scheduler.advanceTimeBy(1.milliseconds)
                                    scheduler.runCurrent()
                                }
                            }
                            val cause = failures.receive()
                            val causes = generateSequence(cause) { it.cause }
                            assertTrue(
                                when (failure) {
                                    ReadFailure.IO -> causes.any { it === readError }
                                    ReadFailure.CANCELLED -> causes.any { it is CancellationException && it !is TimeoutCancellationException }
                                    ReadFailure.TIMEOUT -> causes.any { it is TimeoutCancellationException }
                                },
                                "$failure produced ${cause::class.simpleName}",
                            )
                            response.await().exceptionOrNull()?.let { clientFailure ->
                                val related = generateSequence(clientFailure) { it.cause }.any {
                                    it === cause || it === readError || it is CancellationException
                                }
                                if (!related) throw clientFailure
                            }
                        }
                    } finally {
                        source.cancel(null)
                    }
                    assertTrue(handler.receivedPins.isEmpty(), failure.name)
                }
                repeat(5) { index -> routes.pin("pin=000000").assertResponse(if (index == 4) 429 else 403) }
            }
        } finally {
            failures.cancel()
            listener.close()
        }
    }

    private enum class ReadFailure { IO, TIMEOUT, CANCELLED }

    @Test
    fun repeatedMediaHeadersSuppressTheCookieButKeepTheTokenOnBothRoutes() = runBlocking {
        val handler = RouteHandler()
        val observed = Channel<List<String>?>(Channel.UNLIMITED)
        try {
            withListener(handler, configure = {
                monitor.subscribe(RoutingRoot.RoutingCallStarted) { call ->
                    val name = checkNotNull(call.request.queryParameters["header"])
                    observed.trySend(call.request.headers.getAll(name)?.toList())
                }
            }) { port, _ ->
                val origin = "http://127.0.0.1:$port"
                val fields = mapOf("Origin" to origin, "Sec-Fetch-Site" to "same-origin", "Referer" to "$origin/page")
                handler.checkMediaCredentials { credentials ->
                    for ((name, value) in fields) {
                        val separator = if ('?' in credentials.path) '&' else '?'
                        val path = "${credentials.path}${separator}header=$name"
                        val headers = mutableListOf("$name: $value", "$name: $value")
                        credentials.cookie?.let { headers += "Cookie: $it" }
                        RawHttpConnection(port, path, headers).use {
                            assertEquals(listOf(value, value), withTimeout(5.seconds) { observed.receive() })
                            credentials.assertAdmission(handler, keepCookie = false, status = it.status, signal = name)
                            assertMediaCors(it.headers::get)
                        }
                    }
                }
            }
        } finally {
            observed.cancel()
        }
    }

    @Test
    fun mediaRoutesForwardTokensButDropCookiesOnAnyForeignSignal() = withRoutes {
        val signals = listOf(
            emptyList<Pair<String, String>>() to true,
            listOf("Origin" to LOCAL_ORIGIN) to true,
            listOf("Sec-Fetch-Site" to "same-origin") to true,
            listOf("Sec-Fetch-Site" to "none") to true,
            listOf("Referer" to "$LOCAL_ORIGIN/page?x=1") to true,
            listOf("Origin" to "http://127.0.0.2:8080") to false,
            listOf("Origin" to "null") to false,
            listOf("Origin" to "malformed") to false,
            listOf("Sec-Fetch-Site" to "same-site") to false,
            listOf("Sec-Fetch-Site" to "cross-site") to false,
            listOf("Referer" to "http://127.0.0.2:8080/page") to false,
            listOf("Referer" to "malformed") to false,
            listOf("Origin" to LOCAL_ORIGIN, "Sec-Fetch-Site" to "cross-site") to false,
        )
        handler.checkMediaCredentials { credentials ->
            for ((fields, keepCookie) in signals) {
                val response = get(credentials.path) {
                    fields.forEach { (name, value) -> header(name, value) }
                    credentials.cookie?.let { header(HttpHeaders.Cookie, it) }
                }
                credentials.assertAdmission(handler, keepCookie, response.status.value, fields.toString())
                assertMediaCors(response.headers::get)
            }
        }
    }
}

private fun withRoutes(host: String = "127.0.0.1", port: Int = 8080, block: suspend RouteClient.() -> Unit) = testApplication {
    val owner = UnstartedHttpListenerFixture(host, port)
    val handler = RouteHandler()
    try {
        application { WebRoutes(httpTestContext(), handler).installRoutes(this, owner.listener) }
        RouteClient(createClient { followRedirects = false }, handler).block()
    } finally {
        owner.close()
    }
}

private class RouteClient(private val client: HttpClient, val handler: RouteHandler) {
    suspend fun request(
        path: String,
        method: HttpMethod,
        host: String = LOCAL_HOST,
        configure: HttpRequestBuilder.() -> Unit = {},
    ): HttpResponse = client.request("http://localhost$path") {
        this.method = method
        header(HttpHeaders.Host, host)
        configure()
    }

    suspend fun get(path: String, host: String = LOCAL_HOST, configure: HttpRequestBuilder.() -> Unit = {}): HttpResponse =
        request(path, HttpMethod.Get, host, configure)

    suspend fun pin(
        formBody: String = "pin=123456",
        type: String? = "$FORM; charset=UTF-8",
        host: String = LOCAL_HOST,
        origin: String? = LOCAL_ORIGIN,
        referer: String? = null,
        forwarded: String? = null,
        input: ByteReadChannel? = null,
    ): HttpResponse = request("/pin", HttpMethod.Post, host) {
        origin?.let { header(HttpHeaders.Origin, it) }
        referer?.let { header(HttpHeaders.Referrer, it) }
        forwarded?.let { header("X-Forwarded-For", it) }
        setBody(object : OutgoingContent.ReadChannelContent() {
            override val contentType: ContentType? = type?.let { ContentType.parse(it) }
            override fun readFrom(): ByteReadChannel = input ?: ByteReadChannel(formBody.encodeToByteArray())
        })
    }
}

private suspend fun ByteChannel.assertMarker(expected: Int) {
    withTimeout(2.seconds) {
        val marker = ByteArray(1)
        assertEquals(1, readAvailable(marker))
        assertEquals(expected, marker.single().toInt())
    }
}

private fun HttpResponse.assertResponse(code: Int, tokenPresent: Boolean = false, message: String? = null) {
    assertEquals(code, status.value, message)
    assertCommonHeaders(headers::get, tokenPresent, message)
}

private fun assertCommonHeaders(field: (String) -> String?, tokenPresent: Boolean = false, message: String? = null) {
    assertEquals("no-store", field(HttpHeaders.CacheControl), message)
    assertEquals("nosniff", field("X-Content-Type-Options"), message)
    assertEquals(if (tokenPresent) "no-referrer" else "same-origin", field("Referrer-Policy"), message)
    assertEquals("ScreenStream", field(HttpHeaders.Server), message)
    assertNotNull(field(HttpHeaders.Date), message)
}

private fun HttpResponse.assertViewingCookie(expected: String) {
    val attributes = assertNotNull(headers.getAll(HttpHeaders.SetCookie)).single().split("; ")
    assertTrue(attributes.first() == expected, "Unexpected viewing cookie")
    assertEquals(setOf("Path=/", "HttpOnly", "SameSite=Lax"), attributes.drop(1).toSet())
}

private fun assertMediaCors(field: (String) -> String?) {
    assertEquals("*", field(HttpHeaders.AccessControlAllowOrigin))
    assertEquals("Content-Length, Content-Range, Retry-After", field(HttpHeaders.AccessControlExposeHeaders))
    assertNull(field(HttpHeaders.AccessControlAllowCredentials))
}

private class MediaRequest(val format: MediaFormat, val token: String?, val cookie: String?)

private class MediaCredentials(
    val path: String,
    val cookie: String?,
    private val format: MediaFormat,
    private val token: String?,
    private val currentToken: Boolean,
    private val open: Boolean,
) {
    fun assertAdmission(handler: RouteHandler, keepCookie: Boolean, status: Int, signal: String) {
        val context = "$format / $signal / open=$open / token=${token != null} / current=$currentToken / cookie=${cookie != null}"
        val actual = assertNotNull(handler.lastMedia, context)
        handler.lastMedia = null
        assertEquals(format, actual.format, context)
        assertTrue(token == actual.token, context)
        val expectedCookie = if (keepCookie) cookie?.substringAfter('=') else null
        assertTrue(expectedCookie == actual.cookie, context)
        assertEquals(if (open || currentToken || expectedCookie != null) 204 else 403, status, context)
    }
}

private suspend fun RouteHandler.checkMediaCredentials(check: suspend (MediaCredentials) -> Unit) {
    val current = token()
    val cookie = cookieHeader()
    for (open in listOf(false, true)) {
        if (open) openAccess()
        for ((path, format) in mediaPaths) {
            for (token in listOf(null, "wrong", current)) {
                val url = if (token == null) path else "$path?token=$token"
                for (header in listOf(null, cookie)) check(MediaCredentials(url, header, format, token, token == current, open))
            }
        }
    }
}

/** Observe what the adapter forwards while leaving the access decision to the real policy. */
private open class RouteHandler : WebRoutes.RequestHandler {
    private val access = HttpAccess().apply { updateSettings(httpTestProtectedAccessSettings()) }

    @Volatile
    var active = true

    @Volatile
    var nowMillis = 0L

    @Volatile
    var lastMedia: MediaRequest? = null
    val receivedPins = mutableListOf<String?>()
    var verifications = 0
        private set

    override val webState = MutableStateFlow<WebState?>(null)
    override fun isListenerActive(listener: HttpListener): Boolean = active
    fun token(): String = synchronized(access) { checkNotNull(access.token).value }
    fun cookieHeader(): String = synchronized(access) { "screenstream_access=${checkNotNull(access.exchangeToken(token())).value}" }
    fun openAccess() = synchronized(access) { access.updateSettings(AccessSettings()) }

    override fun exchangeToken(listener: HttpListener, token: String?): SecretValue? =
        synchronized(access) { access.exchangeToken(token) }

    override fun verifyPin(listener: HttpListener, pin: String?, peerIp: String): HttpAccess.PinResult? = synchronized(access) {
        receivedPins += pin
        if (!active) return null
        verifications++
        access.verifyPin(pin, peerIp, nowMillis)
    }

    override suspend fun respondMedia(call: ApplicationCall, listener: HttpListener, format: MediaFormat, token: String?, accessCookie: String?) {
        lastMedia = MediaRequest(format, token, accessCookie)
        val allowed = synchronized(access) { access.allowsViewing(token, accessCookie) }
        call.respond(if (allowed) HttpStatusCode.NoContent else HttpStatusCode.Forbidden)
    }

    override fun admitWebSocket(listener: HttpListener, accessCookie: String?, peerIp: String, requestJob: Job): WebRoutes.WebSocketAdmission =
        error("Unexpected WebSocket admission")

    override fun isWebSocketCurrent(listener: HttpListener, credentialGeneration: Long): Boolean = error("Unexpected state check")
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
internal class WebRoutesDeliveryTest {
    @get:Rule
    val koin = MjpegKoinTestRule()

    @Test
    fun mediaChecksCredentialsBeforeLateUnavailabilityAndKeepsCors() = testApplication {
        val created = CompletableDeferred<HttpListener>()
        val delivery = KtorHttpDelivery(httpTestContext()) { parent, host, port, _ ->
            ControlledHttpListener(parent, host, port).also { created.complete(it) }
        }
        try {
            check(delivery.start(httpTestProtectedAccessSettings(), PostStopImage.Placeholder, httpTestPageSettings(), byteArrayOf(1)))
            delivery.configureServers(listOf(httpTestAddress()), 8080)
            delivery.awaitHttpInfo { it.servers.single().state == ServerState.Listening }
            val retired = withTimeout(5.seconds) { created.await() }
            val token = checkNotNull(delivery.appliedToken).value
            val cookie = checkNotNull(delivery.exchangeToken(retired, token)).value
            delivery.configureServers(emptyList(), 8080)
            // Simulate retirement between the initial authority check and media admission.
            val afterAuthority = object : WebRoutes.RequestHandler by delivery {
                override fun isListenerActive(listener: HttpListener): Boolean = true
            }
            application { WebRoutes(httpTestContext(), afterAuthority).installRoutes(this, retired) }
            for (closing in listOf(false, true)) {
                if (closing) delivery.requestStop()
                for (path in mediaPaths.keys) {
                    for (withCookie in listOf(false, true)) {
                        for (query in listOf("", "?token=wrong", "?token=$token")) {
                            val response = client.request("http://localhost$path$query") {
                                header(HttpHeaders.Host, LOCAL_HOST)
                                if (withCookie) header(HttpHeaders.Cookie, "screenstream_access=$cookie")
                            }
                            val allowed = withCookie || query == "?token=$token"
                            response.assertResponse(if (allowed) 503 else 403, tokenPresent = query.isNotEmpty())
                            assertEquals(if (allowed) "1" else null, response.headers[HttpHeaders.RetryAfter])
                            assertMediaCors(response.headers::get)
                        }
                    }
                }
            }
        } finally {
            delivery.stopHttpTestDelivery()
        }
    }

    @Test
    fun directHostAndMethodResponsesUseTheAdvertisedWireHeaders() = withDelivery { port, _, _ ->
        val host = "127.0.0.1:$port"
        // CIO can reject an invalid request before the application appends its headers.
        for (authority in listOf(null, "$host/path", "user@$host", "127.0.0.1:wrong")) {
            RawHttpConnection(port, "/unknown?token=", hostHeader = authority).use { assertEquals(400, it.status, authority) }
        }
        RawHttpConnection(port, "/", listOf("Host: $host")).use { assertEquals(400, it.status) }
        val forwarded = listOf("Forwarded: host=$host", "X-Forwarded-Host: $host")
        RawHttpConnection(port, "/jpeg", forwarded, hostHeader = "foreign.example:$port").use {
            assertEquals(403, it.status)
            assertCommonHeaders(it.headers::get)
            assertNull(it.headers[HttpHeaders.AccessControlAllowOrigin])
        }
        RawHttpConnection(port, "/unknown?token=").use {
            assertEquals(404, it.status)
            assertCommonHeaders(it.headers::get, tokenPresent = true)
        }
        RawHttpConnection(port, "/ws").use {
            assertEquals(400, it.status)
            assertCommonHeaders(it.headers::get)
        }
        for ((path, allow) in allowedMethods) {
            RawHttpConnection(port, path, method = "HEAD").use {
                assertEquals(405, it.status, path)
                assertCommonHeaders(it.headers::get, message = path)
                assertEquals(allow, it.headers["allow"], path)
            }
        }
        val preflight = listOf("Origin: https://viewer.example", "Access-Control-Request-Method: GET")
        for (path in mediaPaths.keys) {
            RawHttpConnection(port, path, preflight, method = "OPTIONS").use {
                assertEquals(204, it.status, path)
                assertCommonHeaders(it.headers::get, message = path)
                assertNull(it.headers["content-length"], path)
                assertEquals("*", it.headers["access-control-allow-origin"], path)
                assertEquals("GET, OPTIONS", it.headers[HttpHeaders.Allow], path)
                assertEquals("GET, OPTIONS", it.headers[HttpHeaders.AccessControlAllowMethods], path)
                assertEquals("Content-Type, Range", it.headers[HttpHeaders.AccessControlAllowHeaders], path)
                assertNull(it.headers[HttpHeaders.AccessControlAllowCredentials], path)
            }
        }
    }

    @Test
    fun rangeAndGzipStillReturnTheCompleteOriginalImageInBothFormats() = withDelivery { port, _, _ ->
        for (path in mediaPaths.keys) {
            val fields = listOf("Range: bytes=1-2", "Accept-Encoding: gzip", "X-Forwarded-For: 198.51.100.7")
            RawHttpConnection(port, "$path?ignored=start", fields).use {
                assertEquals(200, it.status, path)
                assertCommonHeaders(it.headers::get, message = path)
                assertNull(it.headers["content-range"])
                assertNull(it.headers["content-encoding"])
                assertMediaCors(it.headers::get)
                val image = if (path == "/jpeg") it.readBody() else MultipartReader(it.body).nextPart()
                assertContentEquals(logo, image, path)
            }
        }
    }

    @Test
    fun protectedSocketRequiresOriginAndUsesOnlyTheViewingCookie() = withDelivery(protected = true) { port, delivery, calls ->
        val token = checkNotNull(delivery.appliedToken).value
        val origin = "http://127.0.0.1:$port"
        val cookie = RawHttpConnection(port, "/?token=$token").use {
            assertEquals(303, it.status)
            checkNotNull(it.headers["set-cookie"]).substringBefore(';')
        }
        calls.withPeer(port, path = "/ws?token=$token") { expectDenial() }
        calls.withPeer(port, cookie = "screenstream_access=wrong") { expectDenial() }
        for (source in listOf(null, "http://127.0.0.2:$port")) {
            calls.withPeer(port, origin = source, cookie = cookie, referer = "$origin/page") {
                expectClose(1008)
            }
        }
        for (binary in listOf(false, true)) {
            calls.withPeer(port, cookie = cookie) {
                val state = readState()
                assertEquals(stateKeys, state.keys)
                assertEquals("authorized", state.access)
                assertEquals("Viewing contract", state.title)
                if (binary) send(BINARY, byteArrayOf(1, 2)) else send(TEXT, "start".encodeToByteArray())
                expectClose(1008, allowedRepeat = state)
            }
        }
        calls.withPeer(port, cookie = cookie) {
            val state = readState()
            expectPong(state)
            send(CLOSE, byteArrayOf(3, -24))
            expectClose(1000, allowedRepeat = state, reply = false)
        }
    }

    @Test
    fun snapshotLimitCountsTheCompleteEscapedUtf8Document() = withDelivery { port, delivery, calls ->
        calls.withPeer(port) {
            val template = readState()
            assertEquals("open", template.access)
            var previous = template
            // Synthetic titles exercise transport limits beyond the stream name editor's 64 UTF-16 units.
            val seed = "雪\"\\\n".repeat(100)
            fun sizeWithTitle(title: String): Int {
                val display = JsonObject(template.getValue("display").jsonObject + ("title" to JsonPrimitive(title)))
                return JsonObject(template + ("display" to display)).toString().encodeToByteArray().size
            }

            val seedBytes = sizeWithTitle(seed)
            for (size in SNAPSHOT_LIMIT - 1..SNAPSHOT_LIMIT + 1) {
                val title = seed + "x".repeat(size - seedBytes)
                assertEquals(size, sizeWithTitle(title))
                check(delivery.updateConfiguration(AccessSettings(), PostStopImage.Placeholder, httpTestPageSettings(title)))
                if (size > SNAPSHOT_LIMIT) {
                    expectClose(1011, allowedRepeat = previous)
                } else {
                    while (true) {
                        val message = readMessage()
                        val state = message.state()
                        if (state == previous) continue
                        assertEquals(size, message.payload.size)
                        assertTrue(state.title == title, "Title changed in $size byte snapshot")
                        previous = state
                        break
                    }
                }
            }
        }
    }

    private val logo = byteArrayOf(1, 0, 2, 3, 4)

    private fun withDelivery(
        protected: Boolean = false,
        block: suspend (Int, KtorHttpDelivery, SocketCalls) -> Unit,
    ) = runBlocking {
        val calls = SocketCalls()
        val port = unusedLoopbackPort()
        val delivery = KtorHttpDelivery(httpTestContext()) { parent, host, selectedPort, install ->
            CioHttpListener(parent, host, selectedPort) { listener ->
                calls.observe(this)
                install(listener)
            }
        }
        try {
            val settings = if (protected) httpTestProtectedAccessSettings() else AccessSettings()
            check(delivery.start(settings, PostStopImage.Placeholder, httpTestPageSettings(), logo))
            delivery.configureServers(listOf(httpTestAddress()), port)
            delivery.awaitHttpInfo { it.servers.singleOrNull()?.state == ServerState.Listening }
            block(port, delivery, calls)
        } finally {
            delivery.stopHttpTestDelivery()
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
internal class WebSocketOutputTest {
    private enum class Stage { Send, Flush }

    @Test
    fun sendAndFlushShareFiveSecondsEvenWhenSendConsumesMostOfTheBudget() = runTest {
        for (stage in Stage.entries) {
            withSession { session ->
                session.hold(stage)
                expectDeadline(session, "{}") {
                    assertTrue(session.sendEntered.isCompleted)
                    assertEquals(stage == Stage.Flush, session.flushEntered.isCompleted)
                }
                session.assertExited(stage)
            }
        }
        withSession { session ->
            session.hold(Stage.Send)
            session.hold(Stage.Flush)
            expectDeadline(session, "{}") {
                advanceTimeBy(3.seconds)
                session.releaseSend()
                runCurrent()
                assertIs<Frame.Text>(session.frames.single())
                assertTrue(session.flushEntered.isCompleted)
            }
            session.assertExited(Stage.Flush)
        }
    }

    @Test
    fun cancellingTheWriterInterruptsEitherStageImmediately() = runTest {
        for (stage in Stage.entries) {
            withSession { session ->
                session.hold(stage)
                val writing = async { session.writeSnapshot("{}") }
                runCurrent()
                assertTrue(session.sendEntered.isCompleted)
                assertEquals(stage == Stage.Flush, session.flushEntered.isCompleted)
                val before = testScheduler.currentTime
                writing.cancel()
                runCurrent()
                assertTrue(writing.isCompleted && writing.isCancelled)
                session.assertExited(stage)
                assertEquals(before, testScheduler.currentTime)
            }
        }
    }

    @Test
    fun exactLimitProducesOneUnmodifiedTextFrameAndOneFlush() = runTest {
        withSession { session ->
            val json = snapshot(SNAPSHOT_LIMIT)
            session.writeSnapshot(json)
            val text = assertIs<Frame.Text>(session.frames.single())
            assertContentEquals(json.encodeToByteArray(), text.data)
            assertEquals(1, session.flushCount)
            assertTrue(session.sessionJob.isActive)
        }
    }

    @Test
    fun oversizeWaitsForSessionCompletionAfterFlushingOnlyTheClose() = runTest {
        withSession { session ->
            val writing = async { runCatching { session.writeSnapshot(snapshot(SNAPSHOT_LIMIT + 1)) } }
            runCurrent()
            val close = assertIs<Frame.Close>(session.frames.single())
            assertEquals(CloseReason(CloseReason.Codes.INTERNAL_ERROR, "Page settings exceed snapshot limit"), close.readReason())
            assertTrue(session.flushExited.isCompleted)
            assertFalse(writing.isCompleted)
            session.sessionJob.complete()
            runCurrent()
            assertTrue(writing.isCompleted)
            val cause = assertIs<CancellationException>(writing.await().exceptionOrNull())
            assertFalse(cause is TimeoutCancellationException)
        }
    }

    @Test
    fun closeAndSessionJoinShareOneFiveSecondDeadline() = runTest {
        for (releaseClose in listOf(false, true)) {
            withSession { session ->
                session.hold(Stage.Send)
                expectDeadline(session, snapshot(SNAPSHOT_LIMIT + 1)) {
                    assertTrue(session.sendEntered.isCompleted)
                    if (releaseClose) {
                        advanceTimeBy(3.seconds)
                        session.releaseSend()
                        runCurrent()
                        assertIs<Frame.Close>(session.frames.single())
                        assertTrue(session.flushExited.isCompleted)
                    }
                }
                assertTrue(session.sessionJob.isActive)
                assertTrue(session.sendExited.isCompleted)
            }
        }
    }

    private suspend fun TestScope.expectDeadline(session: OutputSession, json: String, afterStart: () -> Unit) {
        val start = testScheduler.currentTime
        val writing = async { runCatching { session.writeSnapshot(json) } }
        try {
            runCurrent()
            afterStart()
            advanceTimeBy((start + 4_999 - testScheduler.currentTime).milliseconds)
            runCurrent()
            assertFalse(writing.isCompleted)
            advanceTimeBy(1.milliseconds)
            runCurrent()
            assertTrue(writing.isCompleted)
            assertIs<TimeoutCancellationException>(writing.await().exceptionOrNull())
        } finally {
            writing.cancelAndJoin()
        }
    }

    private suspend fun TestScope.withSession(block: suspend (OutputSession) -> Unit) {
        val session = OutputSession(coroutineContext)
        try {
            block(session)
        } finally {
            session.dispose()
        }
    }

    private fun snapshot(bytes: Int): String {
        val prefix = "{\"title\":\"雪\\\"\\\\\\n"
        val suffix = "\"}"
        return prefix + "x".repeat(bytes - prefix.encodeToByteArray().size - suffix.length) + suffix
    }

    private class OutputSession(parentContext: CoroutineContext) : DefaultWebSocketSession {
        private val routes = WebRoutes(httpTestContext(), RouteHandler())
        val sessionJob = Job(parentContext.job)
        override val coroutineContext = parentContext + sessionJob
        override var masking = false
        override var maxFrameSize = Long.MAX_VALUE
        override var pingIntervalMillis = 0L
        override var timeoutMillis = 0L
        override val extensions = emptyList<WebSocketExtension<*>>()
        override val incoming = Channel<Frame>()
        override val outgoing = Channel<Frame>()
        override val closeReason = CompletableDeferred<CloseReason?>()
        val frames = mutableListOf<Frame>()
        val sendEntered = CompletableDeferred<Unit>()
        val sendExited = CompletableDeferred<Unit>()
        val flushEntered = CompletableDeferred<Unit>()
        val flushExited = CompletableDeferred<Unit>()
        var flushCount = 0
        private val gates = mutableMapOf<Stage, CompletableDeferred<Unit>>()

        suspend fun writeSnapshot(json: String) = with(routes) { this@OutputSession.sendStateSnapshot(json) }

        fun hold(stage: Stage) {
            gates[stage] = CompletableDeferred()
        }

        fun releaseSend() {
            gates.getValue(Stage.Send).complete(Unit)
        }

        fun assertExited(stage: Stage) {
            assertTrue(sendExited.isCompleted)
            assertEquals(stage == Stage.Flush, flushExited.isCompleted)
            assertEquals(stage == Stage.Flush, flushEntered.isCompleted)
        }

        override suspend fun send(frame: Frame) {
            sendEntered.complete(Unit)
            try {
                gates[Stage.Send]?.await()
                frames += frame
            } finally {
                sendExited.complete(Unit)
            }
        }

        override suspend fun flush() {
            check(sendExited.isCompleted)
            flushCount++
            flushEntered.complete(Unit)
            try {
                gates[Stage.Flush]?.await()
            } finally {
                flushExited.complete(Unit)
            }
        }

        @OptIn(io.ktor.utils.io.InternalAPI::class)
        override fun start(negotiatedExtensions: List<WebSocketExtension<*>>) = Unit

        @Deprecated("Use cancel() instead.", ReplaceWith("cancel()", "kotlinx.coroutines.cancel"), level = DeprecationLevel.ERROR)
        override fun terminate() {
            sessionJob.cancel()
        }

        suspend fun dispose() {
            gates.values.forEach { it.cancel() }
            incoming.cancel()
            outgoing.cancel()
            closeReason.cancel()
            sessionJob.cancelAndJoin()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
internal class WebSocketTransportTest {
    @Test
    fun cancelledAdmissionSendsNoSnapshotOrDenial() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val checked = CompletableDeferred<Unit>()
        val handler = StateHandler().apply {
            onAdmission = {
                entered.complete(Unit)
                throw CancellationException("Listener retired before admission")
            }
            onCheck = { checked.complete(Unit) }
        }
        withListener(handler) { port, calls ->
            calls.withPeer(port) { awaitEnd() }
            assertTrue(entered.isCompleted)
            assertFalse(checked.isCompleted)
        }
    }

    @Test
    fun capturedSnapshotPrecedesLatestStateAndNeverCrossesCredentialGeneration() = runBlocking {
        val currentCheckGate = CallGate()
        val handler = StateHandler().apply { onCheck = currentCheckGate::holdOnce }
        withListener(handler) { port, calls ->
            calls.withPeer(port) {
                try {
                    currentCheckGate.awaitEntry()
                    handler.webState.value = viewerState("Skipped")
                    handler.webState.value = viewerState("Latest").copy(notice = "paused", imageKind = ImageKind.Retained)
                } finally {
                    currentCheckGate.release()
                }
                readState().assertFacts("Transport contract", "stopped", "logo")
                val latest = readState()
                latest.assertFacts("Latest", "paused", "retained")
                handler.webState.value = viewerState("Successor").copy(credentialGeneration = 1)
                awaitEnd(allowedRepeat = latest)
            }
        }
    }

    @Test
    fun missingStateOrRevokedAdmissionEndsTheCallBeforeAnotherSnapshot() = runBlocking {
        for (missing in listOf(true, false)) {
            val handler = StateHandler()
            withListener(handler) { port, calls ->
                calls.withPeer(port) {
                    val first = readState()
                    if (missing) {
                        handler.webState.value = null
                    } else {
                        handler.current = false
                        handler.webState.value = viewerState("Not current")
                    }
                    awaitEnd(allowedRepeat = first)
                }
            }
        }
    }

    @Test
    fun oversizedDeclaredFrameEndsTheCallBeforeThePingTimeout() = withStatePeer {
        val initial = readState()
        deadlineAfter(12.seconds)
        sendUnfinishedBinaryFrame(4_097)
        awaitEnd(allowedRepeat = initial)
        withTimeout(remainingTime()) { requestJob.join() }
    }

    @Test
    fun fragmentAtTheInputLimitStillAllowsPingAndPong() = withStatePeer {
        val first = readState()
        send(BINARY, ByteArray(4_096) { 1 }, fin = false)
        expectPong(first)
        assertTrue(requestJob.isActive)
        close()
    }

    @Test
    fun normalPeerCloseReceivesAReplyBeforeTransportEnds() = runBlocking {
        val handler = StateHandler()
        withListener(handler) { port, calls ->
            // The reply competes with call cleanup on each independent connection.
            repeat(50) {
                calls.withPeer(port) {
                    val state = readState()
                    expectPong(state)
                    withTimeout(5.seconds) { handler.webState.subscriptionCount.first { it > 0 } }
                    send(CLOSE, byteArrayOf(3, -24))
                    expectClose(1000, allowedRepeat = state, reply = false)
                }
            }
        }
    }

    @Test
    fun peerCloseDuringAdmissionGetsAReplyWithoutStartingTheWriter() = runBlocking {
        val checked = CompletableDeferred<Unit>()
        val handler = StateHandler().apply { onCheck = { checked.complete(Unit) } }
        withListener(handler) { port, calls ->
            repeat(50) {
                val admission = CallGate()
                handler.onAdmission = admission::holdOnce
                try {
                    calls.withPeer(port) {
                        admission.awaitEntry()
                        send(CLOSE, byteArrayOf(3, -24))
                        // Ktor can reply during admission. Release the handler before waiting for EOF.
                        expectClose(1000, reply = false, onClose = admission::release)
                    }
                } finally {
                    admission.release()
                }
                assertFalse(checked.isCompleted)
            }
        }
    }

    @Test
    fun abruptDisconnectEndsTheWaitingCallWithoutAnotherSnapshotCheck() = runBlocking {
        val checks = AtomicInteger()
        val handler = StateHandler().apply { onCheck = { checks.incrementAndGet() } }
        withListener(handler) { port, calls ->
            calls.withPeer(port) {
                readState()
                withTimeout(5.seconds) { handler.webState.subscriptionCount.first { it > 0 } }
                val beforeDisconnect = checks.get()
                assertTrue(beforeDisconnect > 0)
                close()
                withTimeout(5.seconds) { requestJob.join() }
                assertEquals(beforeDisconnect, checks.get())
            }
        }
    }

    @Test
    fun dataSentDuringAdmissionTriggersReadOnlyCloseAfterAdmission() = runBlocking {
        val admission = CallGate()
        val handler = StateHandler().apply { onAdmission = admission::holdOnce }
        withListener(handler) { port, calls ->
            calls.withPeer(port) {
                try {
                    admission.awaitEntry()
                    repeat(5) { send(BINARY, byteArrayOf(it.toByte())) }
                } finally {
                    admission.release()
                }
                expectClose(1008, allowedRepeat = viewerState("Transport contract").encodeJson())
            }
        }
    }

    @Test
    fun blockedPeerGetsOnlyTheRemainingWaitAndANormalClose() = withStatePeer(
        handler = StateHandler(WebRoutes.WebSocketAdmission.Denied(1_234L)),
    ) {
        expectDenial(1_234L)
    }

    @Test
    fun unansweredCloseAfterDenialStillEndsTheCall() = withStatePeer(
        handler = StateHandler(WebRoutes.WebSocketAdmission.Denied(null)),
    ) {
        deadlineAfter(12.seconds)
        expectDenial(reply = false)
        // EOF can arrive while the server is still waiting for the missing Close reply.
        withTimeout(remainingTime()) { requestJob.join() }
    }

    @Test
    fun peerThatStopsReadingAfterInitialStateEventuallyReleasesTheCall() = runBlocking {
        val checks = Channel<WebState>(Channel.CONFLATED)
        val handler = StateHandler().apply { onCheck = { checks.trySend(checkNotNull(webState.value)) } }
        try {
            withListener(handler) { port, calls ->
                calls.withPeer(port, receiveBuffer = 1_024) {
                    val initial = readState()
                    initial.assertFacts("Transport contract", "stopped", "logo")
                    val title = "雪".repeat(80_000)
                    // Establish that this peer can receive a large update before it stops reading.
                    handler.webState.value = viewerState(title)
                    var received = readState()
                    while (received == initial) received = readState()
                    assertTrue(received.title == title, "Large snapshot did not reach the peer intact")
                    withTimeout(14.seconds) {
                        val large = viewerState(title + "0")
                        handler.webState.value = large
                        // Discard queued checks from before the peer stopped reading.
                        do {
                            val checked = select {
                                checks.onReceive { it }
                                requestJob.onJoin { error("Call ended before checking a large snapshot") }
                            }
                        } while (checked !== large)
                        var revision = 1
                        handler.webState.value = viewerState(title + revision)
                        while (!requestJob.isCompleted) {
                            select {
                                requestJob.onJoin { }
                                checks.onReceive { handler.webState.value = viewerState(title + ++revision) }
                            }
                        }
                    }
                    deadlineAfter(5.seconds)
                    drainTransport()
                }
            }
        } finally {
            checks.cancel()
        }
    }

    @Test
    fun unchangedStateRepeatsButAReaderIgnoringPingIsDisconnected() = withStatePeer {
        val first = readState()
        assertEquals(stateKeys, first.keys)
        assertEquals("open", first.access)
        deadlineAfter(5.seconds)
        assertEquals(first, readState())
        deadlineAfter(36.seconds)
        assertTrue(awaitEnd(allowedRepeat = first), "Expected a server Ping before disconnection")
    }
}

private class CallGate {
    private val entered = CompletableDeferred<Unit>()
    private val released = CountDownLatch(1)

    // RequestHandler checks are synchronous on the CIO worker.
    fun holdOnce() {
        if (entered.complete(Unit)) check(released.await(10, TimeUnit.SECONDS))
    }

    suspend fun awaitEntry() = withTimeout(5.seconds) { entered.await() }
    fun release() = released.countDown()
}

private fun viewerState(title: String) = WebState(
    0,
    accessOpen = true,
    notice = "stopped",
    imageKind = ImageKind.Logo,
    display = httpTestPageSettings(title),
)

private class StateHandler(
    private val admission: WebRoutes.WebSocketAdmission = WebRoutes.WebSocketAdmission.Accepted(0),
) : RouteHandler() {
    init {
        webState.value = viewerState("Transport contract")
    }

    @Volatile
    var current = true
    var onCheck: () -> Unit = {}

    @Volatile
    var onAdmission: () -> Unit = {}

    override fun admitWebSocket(listener: HttpListener, accessCookie: String?, peerIp: String, requestJob: Job): WebRoutes.WebSocketAdmission {
        onAdmission()
        return admission
    }

    override fun isWebSocketCurrent(listener: HttpListener, credentialGeneration: Long): Boolean {
        onCheck()
        return current
    }
}

private fun withStatePeer(handler: StateHandler = StateHandler(), block: suspend SocketPeer.() -> Unit) = runBlocking {
    withListener(handler) { port, calls -> calls.withPeer(port, block = block) }
}

private suspend fun withListener(
    handler: RouteHandler,
    configure: Application.() -> Unit = {},
    block: suspend (Int, SocketCalls) -> Unit,
) {
    val port = unusedLoopbackPort()
    val parent = Job()
    val calls = SocketCalls()
    val listener = CioHttpListener(parent, "127.0.0.1", port) { current ->
        calls.observe(this)
        configure()
        WebRoutes(httpTestContext(), handler).installRoutes(this, current)
    }
    try {
        withTimeout(5.seconds) { listener.startListening() }
        block(port, calls)
    } finally {
        withContext(NonCancellable) {
            try {
                withTimeout(15.seconds) { listener.stopAndAwaitCleanup() }
            } finally {
                parent.cancel()
                withTimeout(5.seconds) { parent.join() }
            }
        }
    }
}

private class SocketCalls {
    private val requests = Channel<Job>(Channel.UNLIMITED)

    fun observe(application: Application) {
        application.intercept(ApplicationCallPipeline.Monitoring) {
            if (call.request.local.uri.substringBefore('?') == "/ws") requests.trySend(call.coroutineContext.job)
            proceed()
        }
    }

    suspend fun withPeer(
        port: Int,
        path: String = "/ws",
        origin: String? = "http://127.0.0.1:$port",
        cookie: String? = null,
        referer: String? = null,
        receiveBuffer: Int = 8_192,
        block: suspend SocketPeer.() -> Unit,
    ) {
        SocketPeer(port, path, origin, cookie, referer, receiveBuffer).use { peer ->
            peer.requestJob = withTimeout(5.seconds) { requests.receive() }
            peer.block()
            // The server must settle this particular call before test cleanup closes the listener.
            withTimeout(5.seconds) { peer.requestJob.join() }
        }
    }
}

private val stateKeys = setOf("access", "notice", "hasImage", "imageKind", "display")
private val JsonObject.title get() = getValue("display").jsonObject.getValue("title").jsonPrimitive.content
private val JsonObject.access get() = getValue("access").jsonPrimitive.content

private fun JsonObject.assertFacts(title: String, notice: String, kind: String) {
    assertEquals(stateKeys, keys)
    assertEquals("open", access)
    assertEquals(title, this.title)
    assertEquals(JsonPrimitive(notice), getValue("notice"))
    assertEquals(JsonPrimitive(kind), getValue("imageKind"))
}

private const val TEXT = 1
private const val BINARY = 2
private const val CLOSE = 8
private const val PING = 9
private const val PONG = 10

private class Message(val opcode: Int, val payload: ByteArray) {
    fun state(): JsonObject {
        assertEquals(TEXT, opcode)
        return Json.parseToJsonElement(payload.decodeToString(throwOnInvalidSequence = true)).jsonObject
    }
}

/** A local peer that can deliberately leave Ping, Close or a fragmented message unfinished. */
private class SocketPeer(
    port: Int,
    path: String,
    origin: String?,
    cookie: String?,
    referer: String?,
    receiveBuffer: Int,
) : AutoCloseable {
    lateinit var requestJob: Job
    private val socket = Socket()
    private val input: InputStream
    private val output: OutputStream
    private var deadline = TimeSource.Monotonic.markNow() + 10.seconds
    private val partial = ByteArrayOutputStream()
    private var fragmented = false

    init {
        try {
            socket.receiveBufferSize = receiveBuffer
            socket.connect(InetSocketAddress("127.0.0.1", port), 5_000)
            input = socket.getInputStream().buffered()
            output = socket.getOutputStream()
            val upgrade = buildString {
                append("GET $path HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n")
                origin?.let { append("Origin: $it\r\n") }
                cookie?.let { append("Cookie: $it\r\n") }
                referer?.let { append("Referer: $it\r\n") }
                append("Accept-Encoding: gzip\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n")
                append("Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n")
            }
            output.write(upgrade.toByteArray(Charsets.US_ASCII))
            output.flush()
            assertEquals(101, line().split(' ')[1].toInt())
            val headers = readHttpResponseHeaders { line() }
            assertNull(headers["content-encoding"])
        } catch (cause: Throwable) {
            socket.close()
            throw cause
        }
    }

    fun deadlineAfter(timeout: Duration) {
        deadline = TimeSource.Monotonic.markNow() + timeout
    }

    fun remainingTime(): Duration = -deadline.elapsedNow()

    fun readState(): JsonObject = readMessage().state()

    fun expectDenial(waitMillis: Long? = null, reply: Boolean = true) {
        val expected = if (waitMillis == null) """{"access":"pin_required"}""" else """{"access":"blocked","retryAfterMs":$waitMillis}"""
        assertEquals(Json.parseToJsonElement(expected).jsonObject, readState())
        expectClose(1000, reply = reply)
    }

    fun expectClose(code: Int, allowedRepeat: JsonObject? = null, reply: Boolean = true, onClose: () -> Unit = {}) {
        while (true) {
            val message = readMessage()
            if (message.opcode == TEXT) {
                assertTrue(message.state() == allowedRepeat, "Unexpected state before Close")
                continue
            }
            assertEquals(CLOSE, message.opcode)
            val bytes = message.payload
            assertTrue(bytes.size >= 2)
            assertEquals(code, ((bytes[0].toInt() and 255) shl 8) or (bytes[1].toInt() and 255))
            if (reply) send(CLOSE, bytes)
            onClose()
            assertNull(nextMessage(), "Unexpected frame after Close")
            return
        }
    }

    fun expectPong(state: JsonObject) {
        val payload = byteArrayOf(7, 0, 9)
        send(PING, payload)
        while (true) {
            val message = readMessage()
            if (message.opcode == TEXT) {
                assertEquals(state, message.state())
                continue
            }
            assertEquals(PONG, message.opcode)
            assertContentEquals(payload, message.payload)
            return
        }
    }

    /** Returns whether a Ping was observed before the external end. */
    fun awaitEnd(allowedRepeat: JsonObject? = null): Boolean {
        var sawPing = false
        while (true) {
            val message = nextMessage() ?: return sawPing
            when (message.opcode) {
                TEXT -> assertEquals(allowedRepeat, message.state())
                PING -> sawPing = true
                CLOSE -> {
                    assertNull(nextMessage(), "Unexpected frame after Close")
                    return sawPing
                }

                else -> error("Unexpected opcode ${message.opcode}")
            }
        }
    }

    // A stalled transfer can be cut off mid-frame. Only this test drains an arbitrary byte tail.
    fun drainTransport() {
        val bytes = ByteArray(DEFAULT_BUFFER_SIZE)
        try {
            while (read { input.read(bytes) } >= 0) {
                // Drain until the remote transport ends.
            }
        } catch (reset: SocketException) {
            if (socket.isClosed) throw reset
        }
    }

    fun readMessage(): Message = nextMessage() ?: throw EOFException("Missing WebSocket message")

    private fun nextMessage(): Message? {
        while (true) {
            val first = try {
                read { input.read() }
            } catch (reset: SocketException) {
                if (socket.isClosed || fragmented) throw reset
                return null
            }
            if (first < 0) {
                check(!fragmented) { "Incomplete WebSocket message" }
                return null
            }
            val opcode = first and 15
            val finished = (first and 128) != 0
            val second = readByte()
            check(second and 128 == 0) { "Masked server frame" }
            val size = when (val length = second and 127) {
                126 -> (readByte() shl 8) or readByte()
                127 -> {
                    var bytes = 0L
                    repeat(8) { bytes = (bytes shl 8) or readByte().toLong() }
                    check(bytes in 0L..SNAPSHOT_LIMIT.toLong())
                    bytes.toInt()
                }

                else -> length
            }
            val bytes = ByteArray(size)
            var offset = 0
            while (offset < size) {
                val count = read { input.read(bytes, offset, size - offset) }
                if (count < 0) throw EOFException("Incomplete frame")
                offset += count
            }
            if (opcode >= CLOSE) {
                check(finished)
                return Message(opcode, bytes)
            }
            check(opcode == if (fragmented) 0 else TEXT)
            check(partial.size() + bytes.size <= SNAPSHOT_LIMIT)
            partial.write(bytes)
            fragmented = !finished
            if (finished) return Message(TEXT, partial.toByteArray()).also { partial.reset() }
        }
    }

    private fun line(): String {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val next = readByte()
            if (next == 13) {
                check(readByte() == 10)
                return bytes.toString(Charsets.US_ASCII)
            }
            check(bytes.size() < 16_384)
            bytes.write(next)
        }
    }

    private inline fun read(operation: () -> Int): Int {
        val remaining = remainingTime()
        if (remaining <= Duration.ZERO) throw SocketTimeoutException("WebSocket read deadline expired")
        socket.soTimeout = remaining.inWholeMilliseconds.coerceAtLeast(1).toInt()
        val result = operation()
        if (deadline.hasPassedNow()) throw SocketTimeoutException("WebSocket read deadline expired")
        return result
    }

    private fun readByte(): Int = read { input.read() }.also { if (it < 0) throw EOFException("Incomplete WebSocket frame or upgrade") }

    fun send(opcode: Int, payload: ByteArray, fin: Boolean = true) {
        val mask = writeFrameHeader(opcode, payload.size, fin)
        output.write(ByteArray(payload.size) { index -> (payload[index].toInt() xor mask[index % 4].toInt()).toByte() })
        output.flush()
    }

    fun sendUnfinishedBinaryFrame(declaredLength: Int) {
        writeFrameHeader(BINARY, declaredLength, fin = false)
        output.flush()
    }

    private fun writeFrameHeader(opcode: Int, length: Int, fin: Boolean): ByteArray {
        require(length in 0..65_535)
        output.write((if (fin) 128 else 0) or opcode)
        if (length < 126) output.write(128 or length) else {
            output.write(128 or 126)
            output.write(length ushr 8)
            output.write(length and 255)
        }
        return byteArrayOf(1, 2, 3, 4).also(output::write)
    }

    override fun close() = socket.close()
}
