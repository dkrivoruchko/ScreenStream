package io.screenstream.verifier.internal

import io.screenstream.verifier.VerifierFailure.Reason
import io.screenstream.verifier.internal.IssuancePostResult.Failed
import okhttp3.Call
import okhttp3.ConnectionSpec
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.time.Duration.Companion.seconds

/** Blocks the calling thread. Each POST requires fresh Play evidence and a new signature. */
internal class IssuanceHttpClient(private val issuer: String, http: Call.Factory?) {
    companion object {
        val CALL_TIMEOUT = 20.seconds

        fun clientBuilder() = OkHttpClient.Builder()
            .connectionSpecs(
                listOf(ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS).allEnabledTlsVersions().allEnabledCipherSuites().build()),
            )
            .followRedirects(followRedirects = false)
            .retryOnConnectionFailure(retryOnConnectionFailure = false)
            .callTimeout(CALL_TIMEOUT)
            .connectTimeout(CALL_TIMEOUT)
            .readTimeout(CALL_TIMEOUT)
            .writeTimeout(CALL_TIMEOUT)
    }

    private val client = http ?: clientBuilder().build()

    private class OneShotJsonBody(private val bytes: ByteArray) : RequestBody() {
        override fun contentType() = "application/json".toMediaType()
        override fun contentLength() = bytes.size.toLong()

        // Prevent OkHttp from replaying the body on HTTP 503 with Retry-After: 0.
        override fun isOneShot() = true

        override fun writeTo(sink: BufferedSink) {
            sink.write(bytes)
        }
    }

    fun post(body: ByteArray): IssuancePostResult {
        val request = Request.Builder().url("$issuer/v1/verifier").post(OneShotJsonBody(body)).build()
        val call = client.newCall(request)
        var status: Int? = null
        return try {
            call.execute().use { response ->
                status = response.code
                if ((status != 200) && (status != 403)) return IssuancePostResult.failureForStatus(response.code)
                // Allow 8 KiB for the token and 1 KiB for the envelope, measured after decoding.
                val source = response.body.source()
                if (source.request((9L * 1024) + 1) || !response.hasMatchingContentLengths(source.buffer.size)) {
                    return IssuancePostResult.failureForStatus(response.code)
                }
                IssuancePostResult.parse(response.code, source.buffer.readByteArray())
            }
        } catch (error: IOException) {
            classifyIOFailure(error, status, call.isCanceled())
        }
    }

    // Check every visible length for truncation. OkHttp removes the compressed length after gzip decoding.
    private fun Response.hasMatchingContentLengths(decodedSize: Long): Boolean =
        headers("Content-Length").all { header ->
            header.splitToSequence(',').all { part ->
                val declaredLength = part.trim(' ', '\t')
                declaredLength.all { it in '0'..'9' } && (declaredLength.toLongOrNull() == decodedSize)
            }
        }

    private fun classifyIOFailure(error: IOException, status: Int?, callCanceled: Boolean): IssuancePostResult = when {
        error is SSLPeerUnverifiedException -> Failed(Reason.Tls, status)
        error is SSLHandshakeException -> {
            val certificateFailure = generateSequence<Throwable>(error) { it.cause }.take(16).any { it is CertificateException }
            Failed(Reason.Tls, status, retryable = (status != 403) && !certificateFailure)
        }

        // An incomplete 403 response cannot establish denial or trigger a retry.
        error is ProtocolException -> Failed(Reason.Protocol, status)
        error is SSLException -> Failed(Reason.Tls, status, retryable = status != 403)
        // Only the call timer cancels this private call. An interrupt alone need not indicate a timeout.
        (error is SocketTimeoutException) || (callCanceled && (error is InterruptedIOException)) ->
            Failed(Reason.Timeout, status, retryable = status != 403)

        else -> Failed(Reason.Transport, status, retryable = status != 403)
    }
}
