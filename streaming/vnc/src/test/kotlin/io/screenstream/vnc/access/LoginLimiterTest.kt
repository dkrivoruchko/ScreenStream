package io.screenstream.vnc.access

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock
import java.net.InetAddress
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
internal class LoginLimiterTest {
    private val limiter = LoginLimiter()
    private val peer = address(1)

    @Test
    fun failureStreakExpiresFifteenMinutesAfterTheLatestFailure() {
        failLogin(peer)
        ShadowSystemClock.advanceBy(Duration.ofMinutes(1))
        repeat(3) { failLogin(peer) }
        val other = address(2)
        repeat(4) { failLogin(other) }

        ShadowSystemClock.advanceBy(Duration.ofMillis(899_999))
        failLogin(peer)
        assertBlocked(peer)
        ShadowSystemClock.advanceBy(Duration.ofMillis(1))
        failLogin(other)
        assertTrue(limiter.allows(other))
    }

    @Test
    fun aBlockFollowsTheAddressAndExpiresDuringSleep() {
        repeat(5) { failLogin(peer) }
        assertTrue(limiter.verify(address(2)) { true })
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(179_999))
        assertBlocked(address(1))
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(1))
        assertTrue(limiter.verify(peer) { true })
    }

    @Test
    fun newBlockDurationAppliesOnlyToTheNextBlock() {
        limiter.configure(enabled = true, blockMinutes = 2)
        repeat(5) { failLogin(peer) }
        limiter.configure(enabled = true, blockMinutes = 1)
        ShadowSystemClock.advanceBy(Duration.ofMillis(119_999))
        assertBlocked(peer)
        ShadowSystemClock.advanceBy(Duration.ofMillis(1))
        repeat(5) { failLogin(peer) }
        ShadowSystemClock.advanceBy(Duration.ofMillis(59_999))
        assertBlocked(peer)
        ShadowSystemClock.advanceBy(Duration.ofMillis(1))
        assertTrue(limiter.verify(peer) { true })
    }

    @Test
    fun successfulLoginStartsANewFailureStreak() {
        repeat(4) { failLogin(peer) }
        assertTrue(limiter.verify(peer) { true })
        repeat(4) { failLogin(peer) }
        assertTrue(limiter.allows(peer))
        failLogin(peer)
        assertBlocked(peer)
    }

    @Test
    fun disablingTheLimitClearsBlocksButStillChecksCredentials() {
        repeat(5) { failLogin(peer) }
        assertBlocked(peer)
        limiter.configure(enabled = false, blockMinutes = 3)
        repeat(5) { failLogin(peer) }
        assertTrue(limiter.allows(peer))
        limiter.configure(enabled = true, blockMinutes = 3)
        assertTrue(limiter.verify(peer) { true })
    }

    @Test
    fun fullTableAdmitsANewPeerOnlyAfterARecordExpires() {
        val newcomer = address(1025)
        assertTrue(limiter.allows(newcomer))
        failLogin(peer)
        ShadowSystemClock.advanceBy(Duration.ofMinutes(1))
        for (index in 2..1024) failLogin(address(index))
        assertBlocked(newcomer)

        val tracked = address(2)
        repeat(3) { failLogin(tracked) }
        ShadowSystemClock.advanceBy(Duration.ofMinutes(14))
        failLogin(newcomer)
        assertBlocked(address(1026))
        failLogin(tracked)
        assertBlocked(tracked)
    }

    @Test
    fun successfulLoginFreesTheLastSlot() {
        for (index in 1..1024) failLogin(address(index))
        assertBlocked(address(1025))
        assertTrue(limiter.verify(peer) { true })
        failLogin(address(1025))
        assertBlocked(peer)
    }

    @Test
    fun concurrentLoginsCannotExceedTheFailureLimit() {
        repeat(4) { failLogin(peer) }
        val workers = Executors.newFixedThreadPool(2)
        var evaluations = 0
        val verifying = CountDownLatch(1)
        val competing = CountDownLatch(1)
        try {
            val fifth = workers.submit<Boolean> {
                limiter.verify(peer) {
                    evaluations++
                    verifying.countDown()
                    check(competing.await(5, TimeUnit.SECONDS))
                    false
                }
            }
            assertTrue(verifying.await(5, TimeUnit.SECONDS))
            val sixth = workers.submit<Boolean> {
                competing.countDown()
                limiter.verify(peer) { fail("Credentials evaluated beyond the fifth failure") }
            }
            assertFalse(fifth.get(5, TimeUnit.SECONDS))
            assertFalse(sixth.get(5, TimeUnit.SECONDS))
            assertEquals(1, evaluations)
            assertBlocked(peer)
        } finally {
            competing.countDown()
            workers.shutdownNow()
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    private fun failLogin(address: InetAddress) {
        var evaluated = false
        assertFalse(limiter.verify(address) {
            evaluated = true
            false
        })
        assertTrue(evaluated)
    }

    private fun assertBlocked(address: InetAddress) {
        assertFalse(limiter.allows(address))
        assertFalse(limiter.verify(address) { fail("Blocked login evaluated credentials") })
    }

    private fun address(index: Int): InetAddress =
        InetAddress.getByAddress(byteArrayOf(10, 0, (index ushr 8).toByte(), index.toByte()))
}
