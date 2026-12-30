package io.screenstream.verifier

import com.google.android.gms.tasks.Tasks
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import io.screenstream.verifier.internal.IssuanceHttpClient
import io.screenstream.verifier.internal.VerifierClient
import io.screenstream.verifier.internal.VerifierPlatform
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetSocketAddress
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
@OptIn(ExperimentalCoroutinesApi::class)
internal class VerifierHttpsTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun loopbackKeyStore(password: String): KeyStore {
        val file = File(temporaryFolder.root, "loopback.p12")
        val keytool = File(System.getProperty("java.home"), "bin/keytool")
        val process = ProcessBuilder(
            keytool.path, "-genkeypair", "-alias", "loopback", "-keystore", file.path,
            "-storetype", "PKCS12", "-storepass", password, "-keyalg", "EC",
            "-dname", "CN=localhost", "-ext", "SAN=IP:127.0.0.1",
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(0, process.waitFor(), output)
        return KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, password.toCharArray()) } }
    }

    @Test
    fun zeroRetryAfterCannotReplayAPlayToken() = runTest {
        // Trust only this test's loopback certificate. Keep the production OkHttp interceptors.
        val password = UUID.randomUUID().toString()
        val store = loopbackKeyStore(password)
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password.toCharArray()) }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        val serverTls = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
        val clientTls = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
        val http = IssuanceHttpClient.clientBuilder()
            .sslSocketFactory(clientTls.socketFactory, trust.trustManagers.single() as X509TrustManager)
            .build()

        val posts = CopyOnWriteArrayList<String>()
        val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.httpsConfigurator = HttpsConfigurator(serverTls)
        server.createContext("/v1/verifier") { exchange ->
            exchange.use {
                posts.add(it.requestBody.bufferedReader().readText())
                if (posts.size == 1) {
                    it.responseHeaders.add("Retry-After", "0")
                    it.sendResponseHeaders(503, -1)
                } else {
                    val response = issued().encodeToByteArray()
                    it.sendResponseHeaders(200, response.size.toLong())
                    it.responseBody.write(response)
                }
            }
        }
        server.start()
        try {
            val play = VerifierFixture(this)
            play.requestToken = { Tasks.forResult(evidence("token-${play.requestHashes.size}")) }
            val client = VerifierClient(
                RuntimeEnvironment.getApplication(), "https://127.0.0.1:${server.address.port}", 123,
                VerifierPlatform(StandardTestDispatcher(testScheduler), play, http, play.keySlot),
            ) { throw AssertionError("Unexpected failure at ${it.stage}") }
            val result = async { client.acquireToken(prefetch = false) }
            runCurrent()
            advanceToEvent(4_999)
            assertEquals(1, posts.size)
            advanceToEvent(1)
            assertEquals(2, posts.size)
            assertIs<TokenResult.VerificationToken>(result.await())
            assertEquals(2, play.requestHashes.distinct().size)
            val (first, second) = posts.map(::JSONObject)
            assertEquals("token-1", first.getString("playToken"))
            assertEquals("token-2", second.getString("playToken"))
            assertNotEquals(first.getString("requestId"), second.getString("requestId"))
            assertNotEquals(first.getString("sig"), second.getString("sig"))
        } finally {
            server.stop(0)
            http.connectionPool.evictAll()
        }
    }
}
