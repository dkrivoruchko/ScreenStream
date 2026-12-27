package io.screenstream.vnc.server

import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.capture.vnc.VncEncoder
import io.screenstream.capture.vnc.VncLogo
import io.screenstream.vnc.settings.AccessProfile
import io.screenstream.vnc.settings.SecretValue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds

internal class VncServerFixture(
    val encoder: VncEncoder = VncEncoder(1, VncLogo(1, 1, intArrayOf(0xffabcdef.toInt()), 0xff123456.toInt())),
) : AutoCloseable {
    val address = VncServer.Endpoint(1, InetAddress.getByName("127.0.0.1"))
    val warnings = LinkedBlockingQueue<VncServer.Warning>()
    val cleanupFailures = LinkedBlockingQueue<Pair<String, Throwable>>()
    val server = VncServer(encoder, { step, failure -> cleanupFailures.add(step to failure) }) { warnings.add(it) }
    var configuration = VncServer.Configuration(
        permitted = setOf(address),
        port = 0,
        streamName = "Standby",
        fallbackSize = FramebufferSize(WIDTH, HEIGHT),
        profile = AccessProfile.VncAuth,
        password = SecretValue("12345678"),
        limitFailedLogins = true,
        blockMinutes = 3,
        identity = null,
        keyAvailable = false,
    )
        private set

    fun listen() {
        // An unrelated listener can win the port between closing the reservation and binding.
        repeat(3) {
            val port = ServerSocket(0, 1, address.ip).use { it.localPort }
            val result = configure(configuration.copy(port = port))
            if (address in result.listening) return
        }
        fail("Could not bind loopback")
    }

    fun configure(next: VncServer.Configuration = configuration): VncServer.Snapshot {
        configuration = next
        val revision = server.configure(next)
        return awaitSnapshot { it.appliedRevision == revision }
    }

    fun awaitSnapshot(predicate: (VncServer.Snapshot) -> Boolean): VncServer.Snapshot = runBlocking {
        withTimeout(TIMEOUT) {
            server.snapshot.first { it.fatalCause != null || predicate(it) }.also { assertNull(it.fatalCause) }
        }
    }

    fun connect(): Peer {
        val socket = Socket()
        try {
            val timeoutMillis = TIMEOUT.inWholeMilliseconds.toInt()
            socket.soTimeout = timeoutMillis
            socket.connect(InetSocketAddress(address.ip, configuration.port), timeoutMillis)
            return Peer(socket)
        } catch (failure: Throwable) {
            socket.close()
            throw failure
        }
    }

    override fun close() {
        try {
            runBlocking { withTimeout(TIMEOUT) { server.stop() } }
        } finally {
            encoder.close()
        }
    }

    class Peer(private val socket: Socket) : AutoCloseable {
        val localPort: Int get() = socket.localPort
        private val input = DataInputStream(socket.getInputStream().buffered())
        private val output = socket.getOutputStream()
        private val banner = "RFB 003.008\n".encodeToByteArray()

        fun readBanner() = assertContentEquals(banner, read(banner.size))

        fun authenticate(pipeline: ByteArray = byteArrayOf()) {
            readBanner()
            sendVersion()
            finishAuthentication(pipeline)
        }

        fun sendVersion() {
            output.write(banner)
            assertContentEquals(byteArrayOf(1, 2), read(2))
        }

        fun finishAuthentication(pipeline: ByteArray = byteArrayOf()) {
            output.write(2)
            // RFB key bytes for the fixed test password 12345678, independent of VncChallenge.
            val key = SecretKeySpec("8c4ccc2cac6cec1c".hexToByteArray(), "DES")
            val cipher = Cipher.getInstance("DES/ECB/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            output.write(cipher.doFinal(read(16)))
            assertEquals(0, input.readInt())
            output.write(byteArrayOf(1) + pipeline)
            assertEquals(WIDTH, input.readUnsignedShort())
            assertEquals(HEIGHT, input.readUnsignedShort())
            assertContentEquals("2018000100ff00ff00ff000810000000".hexToByteArray(), read(16))
            assertEquals(7, input.readInt())
            assertEquals("Standby", read(7).decodeToString())
        }

        fun request() = output.write(REQUEST)

        fun assertRawUpdate() {
            assertEquals(1, input.readInt()) // FramebufferUpdate with one rectangle
            assertEquals(0, input.readInt())
            assertEquals(WIDTH, input.readUnsignedShort())
            assertEquals(HEIGHT, input.readUnsignedShort())
            assertEquals(0, input.readInt())
            val pixels = ByteBuffer.wrap(read(WIDTH * HEIGHT * 4))
            repeat(WIDTH * HEIGHT) { index ->
                val expected = if (index == WIDTH * HEIGHT / 2) 0xabcdefff.toInt() else 0x123456ff
                val actual = pixels.int
                if (actual != expected) fail("Unexpected pixel at index $index: ${actual.toHexString()}")
            }
        }

        fun sendUnsupportedFormat() = output.write(ByteArray(20))

        fun assertClosed() = assertEquals(-1, input.read())

        private fun read(size: Int): ByteArray = ByteArray(size).also { input.readFully(it) }

        override fun close() = socket.close()
    }

    companion object {
        val TIMEOUT = 10_000.milliseconds
        private const val WIDTH = 257
        private const val HEIGHT = 257
        val REQUEST = byteArrayOf(3, 0, 0, 0, 0, 0, 1, 1, 1, 1)
    }
}
