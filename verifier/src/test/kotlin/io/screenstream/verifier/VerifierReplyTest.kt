package io.screenstream.verifier

import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.ProtocolException
import javax.net.ssl.SSLHandshakeException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
internal class VerifierReplyTest {
    private fun Response.withReadFailure(error: IOException): Response {
        val broken = object : ForwardingSource(Buffer()) {
            override fun read(sink: Buffer, byteCount: Long): Long = throw error
        }
        return newBuilder().body(broken.buffer().asResponseBody()).build()
    }

    private suspend fun VerifierFixture.assertRejected(
        reason: VerifierFailure.Reason = VerifierFailure.Reason.MalformedReply,
        response: Request.() -> Response,
    ) {
        val before = posts.size
        val priorFailures = failures.size
        respond = response
        verifier.prefetchToken().assertUnavailable()
        assertEquals(before + 1, posts.size)
        assertEquals(priorFailures + 1, failures.size)
        assertEquals(reason, failures.last().reason)
    }

    private suspend fun VerifierFixture.assertPrefetchSucceeds(credential: String = JWT) {
        val before = posts.size
        respond = { reply(json = issued(credential)) }
        assertTrue(prefetch().jwt == credential)
        assertEquals(before + 1, posts.size)
    }

    @Test
    fun acceptsOpaqueCredentialAndInclusiveLimits() = runTest {
        val maximum = "YQ.Yg." + "A".repeat(8186)
        val json = issued(maximum, 1).padEnd(9 * 1024)
        val fixture = VerifierFixture(this)
        fixture.respond = { reply(json = json).newBuilder().header("Content-Length", "9216, 9216").build() }
        assertTrue(fixture.acquire().jwt == maximum)
        fixture.respond = { reply(json = """{"expiresIn":3600,"credential":"$JWT","code":"issued","v":1}""") }
        assertTrue(fixture.acquire().jwt == JWT)
    }

    @Test
    fun rejectsInvalidEnvelopesWithoutAutomaticRetryOrDenial() = runTest {
        val fixture = VerifierFixture(this)
        val success = issued()
        val malformed = listOf(
            success.replace("\"v\":1", "\"v\":2"),
            success.replace("\"v\":1", "\"v\":1,\"\\u0076\":1"),
            success.replace("\"v\":1", "\"extra\":true,\"v\":1"),
            success.replace("300", "300.0"), success.replace("300", "\"300\""),
            success.replaceFirst(',', ';'), "\uFEFF$success", "$success{}", DENIED,
            issued(seconds = 0), issued(seconds = 3601),
            issued("YQ.Yg." + "A".repeat(8187)), success.padEnd((9 * 1024) + 1),
        )
        for (body in malformed) {
            fixture.assertRejected { reply(json = body) }
        }
        fixture.assertPrefetchSucceeds()
    }

    @Test
    fun rejectsImpossibleLengthsAndNonzeroTrailingBitsInEveryCredentialSegment() = runTest {
        val fixture = VerifierFixture(this)
        val segments = listOf("YQ", "YWI", "YWJj")
        val malformed = mutableListOf("", "YQ.YWI", "YQ.YWI.YWJj.YQ")
        for (index in segments.indices) {
            for (invalid in listOf("A", "AAAAA", "YR", "YWJ", "YQ==", "+A", "éA", "")) {
                malformed.add(segments.toMutableList().apply { set(index, invalid) }.joinToString("."))
            }
        }
        for (credential in malformed) {
            fixture.assertRejected { reply(json = issued(credential)) }
        }
        fixture.assertPrefetchSucceeds(segments.joinToString("."))
    }

    @Test
    fun invalidDenialAndIncompleteReadsDoNotBlockPrefetchOrRetry() = runTest {
        val fixture = VerifierFixture(this)
        for (body in listOf(issued(), """{"v":1,"code":"denied","extra":0}""", """{"v":1,"code":"denied","v":1}""")) {
            fixture.assertRejected { reply(403, body) }
        }
        fixture.assertRejected(VerifierFailure.Reason.Transport) { reply(403, DENIED).withReadFailure(IOException()) }
        fixture.assertRejected(VerifierFailure.Reason.Tls) { reply(403, DENIED).withReadFailure(SSLHandshakeException("interrupted")) }
        fixture.assertPrefetchSucceeds()
    }

    @Test
    fun statusOnlyFailuresCloseTheBodyWithoutReadingIt() = runTest {
        for ((status, attempts) in listOf(400 to 1, 429 to 4, 503 to 4)) {
            val fixture = VerifierFixture(this)
            var closed = 0
            fixture.respond = {
                val source = object : ForwardingSource(Buffer()) {
                    override fun read(sink: Buffer, byteCount: Long): Long = throw AssertionError("Read HTTP $status")
                    override fun close() {
                        closed++
                        super.close()
                    }
                }
                reply(status).newBuilder().body(source.buffer().asResponseBody()).build()
            }
            fixture.verifier.acquireToken().assertUnavailable(if (attempts == 1) RecoveryHint.None else RecoveryHint.TryLater)
            assertEquals(attempts, fixture.posts.size)
            assertEquals(attempts, closed)
            assertEquals(status, fixture.failures.single().code)
        }
    }

    @Test
    fun protocolErrorReadingSuccessBodyIsTerminal() = runTest {
        val fixture = VerifierFixture(this)
        fixture.assertRejected(VerifierFailure.Reason.Protocol) { reply().withReadFailure(ProtocolException()) }
        fixture.assertPrefetchSucceeds()
    }

    @Test
    fun everyVisibleLengthMustMatchForBothSuccessAndDenial() = runTest {
        val fixture = VerifierFixture(this)
        for ((status, body) in listOf(200 to issued(), 403 to DENIED)) {
            for (invalid in listOf("0", "abc", "+${body.length}", "${body.length}, 1")) {
                fixture.assertRejected {
                    reply(status, body).newBuilder()
                        .addHeader("Content-Length", body.length.toString())
                        .addHeader("Content-Length", invalid)
                        .build()
                }
            }
        }
        fixture.assertPrefetchSucceeds()
    }
}
