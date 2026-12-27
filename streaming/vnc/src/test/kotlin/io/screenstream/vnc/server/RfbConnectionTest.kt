package io.screenstream.vnc.server

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
internal class RfbConnectionTest {
    @Test
    fun pipelinedRequestSurvivesParsingAndWriteBudgets() = VncServerFixture().use { fixture ->
        fixture.listen()
        fixture.connect().use { peer ->
            // ClientInit shares a write with more than one turn of messages. Each reply exceeds 256 KiB.
            val keys = ByteArray(80 * 8) { if (it % 8 == 0) 4 else 0 }
            peer.authenticate(keys + VncServerFixture.REQUEST)
            peer.assertRawUpdate()
            peer.request()
            peer.assertRawUpdate()
            assertTrue(fixture.warnings.isEmpty())
        }
    }

    @Test
    fun unsupportedPixelFormatDisconnectsOnlyThatViewerWithOneWarning() = withHealthyViewer {
        connect().use { rejected ->
            rejected.authenticate()
            awaitSnapshot { it.viewers.size == 2 }
            rejected.sendUnsupportedFormat()
            rejected.assertClosed()
        }
        awaitSnapshot { it.viewers.size == 1 }
        assertEquals(listOf(VncServer.Warning.UnsupportedPixelFormat), warnings.toList())
    }

    @Test
    fun malformedMessageOrClientCloseRemovesOnlyThatViewerSilently() = withHealthyViewer {
        connect().use { malformed ->
            malformed.authenticate(byteArrayOf(-1))
            malformed.assertClosed()
        }
        // An invalid pipelined message can end a connection before its admission is published.
        assertEquals(1, configure().viewers.size)
        connect().use { departing ->
            departing.authenticate()
            awaitSnapshot { it.viewers.size == 2 }
        }
        awaitSnapshot { it.viewers.size == 1 }
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun aLateSuccessfulHandshakeClearsTheIdleViewersDeadline() = VncServerFixture().use { fixture ->
        fixture.listen()
        fixture.connect().use { peer ->
            peer.readBanner()
            ShadowSystemClock.advanceBy(59, TimeUnit.SECONDS)
            peer.sendVersion()
            peer.finishAuthentication()
            val admitted = fixture.awaitSnapshot { it.viewers.size == 1 }.viewers

            ShadowSystemClock.advanceBy(61, TimeUnit.SECONDS)
            assertEquals(admitted, fixture.configure().viewers)
            peer.request()
            peer.assertRawUpdate()
        }
    }

    @Test
    fun handshakeProgressDoesNotExtendTheAdmissionDeadline() = withHealthyViewer {
        val pending = mutableListOf<VncServerFixture.Peer>()
        try {
            repeat(8) {
                val peer = connect()
                pending.add(peer)
                peer.readBanner()
            }
            connect().use { it.assertClosed() }
            ShadowSystemClock.advanceBy(59, TimeUnit.SECONDS)
            pending.first().sendVersion()
            connect().use { it.assertClosed() }

            ShadowSystemClock.advanceBy(1, TimeUnit.SECONDS)
            configure() // Wake the selector after advancing the clock.
            pending.forEach { it.assertClosed() }
            connect().use { replacement ->
                replacement.authenticate()
                awaitSnapshot { it.viewers.size == 2 }
            }
            awaitSnapshot { it.viewers.size == 1 }
            assertTrue(warnings.isEmpty())
        } finally {
            pending.forEach { it.close() }
        }
    }

    private fun withHealthyViewer(test: VncServerFixture.() -> Unit) {
        VncServerFixture().use { fixture ->
            fixture.listen()
            fixture.connect().use { healthy ->
                healthy.authenticate()
                val admitted = fixture.awaitSnapshot { it.viewers.size == 1 }.viewers
                fixture.test()
                assertEquals(admitted, fixture.server.snapshot.value.viewers)
                healthy.request()
                healthy.assertRawUpdate()
            }
        }
    }
}
