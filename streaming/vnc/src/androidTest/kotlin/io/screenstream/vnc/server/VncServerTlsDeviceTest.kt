package io.screenstream.vnc.server

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.capture.vnc.VncEncoder
import io.screenstream.capture.vnc.VncLogo
import io.screenstream.vnc.access.VncTestIdentity
import io.screenstream.vnc.access.VncTlsIdentity
import io.screenstream.vnc.settings.AccessProfile
import io.screenstream.vnc.settings.SecretValue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.concurrent.LinkedBlockingQueue
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds

@RunWith(AndroidJUnit4::class)
internal class VncServerTlsDeviceTest {
    private val address = VncServer.Endpoint(1, InetAddress.getByName("127.0.0.1"))
    private val banner = "RFB 003.008\n".encodeToByteArray()

    @Test
    fun tlsViewerReceivesStandbyFramesAcrossCaptureStops() = withServer { server, configuration, identity ->
        val supported = pinnedContext(identity).supportedSSLParameters.protocols
        assertTrue("TLSv1.2" in supported)
        for (protocol in listOf("TLSv1.2", "TLSv1.3").filter { it in supported }) {
            withTls(configuration.port, identity, protocol) { viewer ->
                viewer.login()
                val admitted = server.awaitSnapshot { it.viewers.size == 1 }.viewers
                viewer.requestAndCheckRaw()
                repeat(2) {
                    // Unattached runs exercise standby continuity without projection consent.
                    val run = server.encoder.newRun()
                    val stoppedAt = SystemClock.elapsedRealtime()
                    server.trackStop(run.stop(), stoppedAt)
                    viewer.requestAndCheckRaw()
                }
                assertEquals(admitted, server.snapshot.value.viewers)
            }
            server.awaitSnapshot { it.viewers.isEmpty() }
        }
    }

    @Test
    fun retiringTheKeyBlocksNewLoginsUntilTheSameCertificateIsReloaded() = withServer { server, configuration, identity ->
        withTls(configuration.port, identity) { viewer ->
            viewer.login()
            val admitted = server.awaitSnapshot { it.viewers.size == 1 }.viewers
            connect(configuration.port).use { pending ->
                val input = DataInputStream(pending.getInputStream())
                assertContentEquals(banner, input.readBytes(banner.size))
                identity.retire()
                val retired = server.applyConfiguration(configuration.copy(keyAvailable = false))
                assertEquals(admitted, retired.viewers)
                assertEquals(setOf(address), retired.listening)
                assertEquals(-1, input.read())
            }
            connect(configuration.port).use { assertEquals(-1, it.getInputStream().read()) }
            viewer.requestAndCheckRaw()

            val loaded = VncTlsIdentity.load(regenerate = false, confirmedLoss = null, isAdmitted = { true }) { _, _ -> }
            val recovered = assertIs<VncTlsIdentity.Loaded>(loaded).identity
            assertEquals(identity.certificate, recovered.certificate)
            assertEquals(admitted, server.applyConfiguration(configuration.copy(identity = recovered)).viewers)
            withTls(configuration.port, recovered) { second ->
                second.login()
                server.awaitSnapshot { it.viewers.size == 2 }
                second.requestAndCheckRaw()
                viewer.requestAndCheckRaw()
            }
        }
    }

    @Test
    fun replacingTheCertificateDisconnectsExistingViewers() = withServer { server, configuration, identity ->
        withTls(configuration.port, identity) { viewer ->
            viewer.login()
            server.awaitSnapshot { it.viewers.size == 1 }
            val loaded = VncTlsIdentity.load(
                regenerate = true, confirmedLoss = null, previous = identity.certificate, isAdmitted = { true },
            ) { _, _ -> }
            val renewed = assertIs<VncTlsIdentity.Loaded>(loaded)
            assertTrue(renewed.renewed)
            assertNotEquals(identity.certificate, renewed.identity.certificate)
            val replaced = server.applyConfiguration(configuration.copy(identity = renewed.identity))
            assertTrue(replaced.viewers.isEmpty())
            withTls(configuration.port, renewed.identity) { next ->
                next.login()
                next.requestAndCheckRaw()
            }
        }
    }

    @Test
    fun wrongPasswordReturnsTheCompleteFailureBeforeTlsCloses() = withServer { server, configuration, identity ->
        withTls(configuration.port, identity) { peer ->
            peer.sendCredentials("Server43")
            assertEquals(1, peer.input.readInt())
            assertEquals(21, peer.input.readInt())
            assertEquals("Authentication failed", peer.input.readBytes(21).decodeToString())
            assertEquals(-1, peer.input.read())
        }
        assertTrue(server.snapshot.value.viewers.isEmpty())
        assertTrue(identity.available)
        withTls(configuration.port, identity) { viewer ->
            viewer.login()
            viewer.requestAndCheckRaw()
        }
    }

    private fun withServer(test: (VncServer, VncServer.Configuration, VncTlsIdentity) -> Unit) {
        VncTestIdentity.withIdentity { identity ->
            val logo = VncLogo(1, 1, intArrayOf(0xff349812.toInt()), 0xff436582.toInt())
            VncEncoder(1, logo).use { encoder ->
                val warnings = LinkedBlockingQueue<VncServer.Warning>()
                val server = VncServer(encoder) { warnings.add(it) }
                withWorkers(stop = { runBlocking { withTimeout(TIMEOUT) { server.stop() } } }) {
                    test(server, listen(server, identity), identity)
                }
                assertTrue(warnings.isEmpty(), warnings.toString())
            }
        }
    }

    private fun listen(server: VncServer, identity: VncTlsIdentity): VncServer.Configuration {
        repeat(3) {
            val configuration = VncServer.Configuration(
                permitted = setOf(address),
                port = ServerSocket(0, 1, address.ip).use { it.localPort },
                streamName = "Secure",
                fallbackSize = FramebufferSize(257, 257),
                profile = AccessProfile.X509Plain,
                password = SecretValue(PASSWORD),
                limitFailedLogins = true,
                blockMinutes = 3,
                identity = identity,
                keyAvailable = true,
            )
            val revision = server.configure(configuration)
            val applied = server.awaitSnapshot {
                it.appliedRevision == revision && (address in it.listening || address in it.failures)
            }
            if (address in applied.listening) return configuration
        }
        fail("Could not bind loopback")
    }

    private fun connect(port: Int): Socket {
        val socket = Socket()
        try {
            val timeoutMillis = TIMEOUT.inWholeMilliseconds.toInt()
            socket.soTimeout = timeoutMillis
            socket.connect(InetSocketAddress(address.ip, port), timeoutMillis)
            return socket
        } catch (failure: Throwable) {
            socket.close()
            throw failure
        }
    }

    private fun withTls(port: Int, identity: VncTlsIdentity, protocol: String? = null, test: (Peer) -> Unit) {
        connect(port).use { socket ->
            negotiateVeNCrypt(socket)
            val factory = pinnedContext(identity).socketFactory
            val upgraded = factory.createSocket(socket, "localhost", port, true) as SSLSocket
            upgraded.use { tls ->
                tls.soTimeout = TIMEOUT.inWholeMilliseconds.toInt()
                if (protocol != null) tls.enabledProtocols = arrayOf(protocol)
                tls.startHandshake()
                if (protocol != null) assertEquals(protocol, tls.session.protocol)
                test(Peer(tls))
            }
        }
    }

    private fun negotiateVeNCrypt(socket: Socket) {
        // No buffered input here. The upgraded socket must own every TLS byte.
        val input = DataInputStream(socket.getInputStream())
        val output = socket.getOutputStream()
        assertContentEquals(banner, input.readBytes(banner.size))
        output.write(banner)
        assertContentEquals(byteArrayOf(1, 19), input.readBytes(2))
        output.write(19)
        assertEquals(2, input.readUnsignedShort())
        output.write(byteArrayOf(0, 2))
        assertContentEquals(byteArrayOf(0, 1), input.readBytes(2))
        assertEquals(262, input.readInt())
        output.write(byteArrayOf(0, 0, 1, 6))
        assertEquals(1, input.readUnsignedByte())
    }

    private inner class Peer(private val socket: SSLSocket) {
        val input = DataInputStream(socket.inputStream.buffered())

        fun sendCredentials(value: String) {
            val output = socket.outputStream
            val username = "screenstream".encodeToByteArray()
            val password = value.encodeToByteArray()
            val lengths = ByteBuffer.allocate(8).putInt(username.size).putInt(password.size).array()
            output.write(lengths, 0, 3)
            output.write(lengths, 3, 5)
            output.write(username)
            output.write(password)
        }

        fun login() {
            sendCredentials(PASSWORD)
            assertEquals(0, input.readInt())
            socket.outputStream.write(1)
            assertEquals(257, input.readUnsignedShort())
            assertEquals(257, input.readUnsignedShort())
            assertContentEquals("2018000100ff00ff00ff000810000000".hexToByteArray(), input.readBytes(16))
            assertEquals(6, input.readInt())
            assertEquals("Secure", input.readBytes(6).decodeToString())
        }

        fun requestAndCheckRaw() {
            socket.outputStream.write(byteArrayOf(3, 0, 0, 0, 0, 0, 1, 1, 1, 1))
            assertContentEquals("00000001000000000101010100000000".hexToByteArray(), input.readBytes(16))
            val pixels = ByteBuffer.wrap(input.readBytes(257 * 257 * 4))
            repeat(257 * 257) { index ->
                val expected = if (index == 257 * 257 / 2) 0x349812ff else 0x436582ff
                val actual = pixels.int
                if (actual != expected) fail("Unexpected pixel at index $index: ${actual.toHexString()}")
            }
        }
    }

    private fun VncServer.applyConfiguration(configuration: VncServer.Configuration): VncServer.Snapshot {
        val revision = configure(configuration)
        return awaitSnapshot { it.appliedRevision == revision }
    }

    private fun VncServer.awaitSnapshot(predicate: (VncServer.Snapshot) -> Boolean): VncServer.Snapshot = runBlocking {
        withTimeout(TIMEOUT) {
            snapshot.first { it.fatalCause != null || predicate(it) }.also { assertNull(it.fatalCause) }
        }
    }

    private fun DataInputStream.readBytes(count: Int): ByteArray = ByteArray(count).also { readFully(it) }

    private companion object {
        const val PASSWORD = "Server42"
        val TIMEOUT = 15_000.milliseconds
    }
}

internal fun pinnedContext(identity: VncTlsIdentity): SSLContext {
    val factory = CertificateFactory.getInstance("X.509")
    val leaf = factory.generateCertificate(identity.certificate.pem.byteInputStream())
    val anchors = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null, null)
        setCertificateEntry("test-server", leaf)
    }
    val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(anchors) }
    return SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
}
