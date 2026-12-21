package io.screenstream.vnc.access

import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

internal class VncTestIdentityCleanupTest {
    @Test
    fun confirmedStopRunsBeforeDeletion() {
        val events = mutableListOf<String>()
        val cleanup = VncTestIdentityCleanup()
        cleanup.withEntry(open = {}, delete = { events.add("delete") }) {
            cleanup.withWorkers(stop = { events.add("stop") }) { events.add("body") }
        }
        assertEquals(listOf("body", "stop", "delete"), events)
    }

    @Test
    fun bodyFailureStillStopsAndDeletes() {
        val events = mutableListOf<String>()
        val cleanup = VncTestIdentityCleanup()
        val body = AssertionError("body")
        val thrown = assertFails {
            cleanup.withEntry(open = {}, delete = { events.add("delete") }) {
                cleanup.withWorkers(stop = { events.add("stop") }) {
                    events.add("body")
                    throw body
                }
            }
        }
        assertSame(body, thrown)
        assertTrue(thrown.suppressed.isEmpty())
        assertEquals(listOf("body", "stop", "delete"), events)
    }

    @Test
    fun failedStopWithholdsDeletionAndBlocksReuse() {
        for (stop in listOf(CancellationException("cancelled"), IllegalStateException("stop"))) {
            val cleanup = VncTestIdentityCleanup()
            val events = mutableListOf<String>()
            val thrown = assertFails {
                cleanup.withEntry(open = {}, delete = { events.add("delete") }) {
                    cleanup.withWorkers(stop = { throw stop }) {}
                }
            }
            assertSame(stop, thrown)
            assertIs<IllegalStateException>(thrown.suppressed.single())
            assertFailsWith<IllegalStateException> {
                cleanup.withEntry(open = { events.add("open") }, delete = { events.add("delete") }) {
                    events.add("body")
                }
            }
            assertTrue(events.isEmpty())
        }
    }

    @Test
    fun bodyFailureStaysPrimaryWhenStopFails() {
        val cleanup = VncTestIdentityCleanup()
        val body = AssertionError("body")
        val stop = IllegalStateException("stop")
        val thrown = assertFails {
            cleanup.withEntry(open = {}, delete = { fail("Deleted with workers pending") }) {
                cleanup.withWorkers(stop = { throw stop }) { throw body }
            }
        }
        assertSame(body, thrown)
        assertEquals(2, thrown.suppressed.size)
        assertSame(stop, thrown.suppressed[0])
        assertIs<IllegalStateException>(thrown.suppressed[1])
    }

    @Test
    fun deletionFailureIsReported() {
        val cleanup = VncTestIdentityCleanup()
        val deletion = IllegalStateException("delete")
        val thrown = assertFails {
            cleanup.withEntry(open = {}, delete = { throw deletion }) {}
        }
        assertSame(deletion, thrown)
    }

    @Test
    fun bodyFailureStaysPrimaryWhenDeletionFails() {
        val cleanup = VncTestIdentityCleanup()
        val body = AssertionError("body")
        val deletion = IllegalStateException("delete")
        val thrown = assertFails {
            cleanup.withEntry(open = {}, delete = { throw deletion }) { throw body }
        }
        assertSame(body, thrown)
        assertSame(deletion, thrown.suppressed.single())
    }
}
