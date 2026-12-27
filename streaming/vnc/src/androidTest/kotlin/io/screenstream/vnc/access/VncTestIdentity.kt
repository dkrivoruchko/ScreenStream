package io.screenstream.vnc.access

import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import java.security.KeyStore
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * The library test APK owns the alias only for the duration of the block. Finish worker use before returning.
 * Cleanup deletes the test entry and verifies absence. If a server was started and shutdown cannot be
 * confirmed, the fixture fails, skips deletion and blocks reuse in this process. Stop and investigate
 * before another run.
 */
internal object VncTestIdentity {
    const val ALIAS = "io.screenstream.vnc.server"
    private const val TEST_PACKAGE = "io.screenstream.vnc.test"
    private val cleanup = VncTestIdentityCleanup()

    fun withIdentity(test: VncTestIdentityCleanup.(VncTlsIdentity) -> Unit) {
        withEmptyStore {
            val result = VncTlsIdentity.load(regenerate = true, confirmedLoss = null, isAdmitted = { true }) { _, _ -> }
            cleanup.test(assertIs<VncTlsIdentity.Loaded>(result).identity)
        }
    }

    @Synchronized
    fun withEmptyStore(test: (KeyStore) -> Unit) {
        cleanup.withEntry(open = ::openEmptyStore, delete = ::deleteEntry, test = test)
    }

    private fun openEmptyStore(): KeyStore {
        // AndroidKeyStore scopes this fixed alias to the calling UID. Never run against an app under test.
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val target = instrumentation.targetContext
        val uid = Process.myUid()
        assertEquals(TEST_PACKAGE, instrumentation.context.packageName)
        assertEquals(TEST_PACKAGE, target.packageName)
        assertEquals(uid, instrumentation.context.applicationInfo.uid)
        assertEquals(uid, target.applicationInfo.uid)
        assertEquals(listOf(TEST_PACKAGE), target.packageManager.getPackagesForUid(uid)?.toList())

        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        assertAbsent(store)
        return store
    }

    private fun deleteEntry(store: KeyStore) {
        store.deleteEntry(ALIAS)
        assertAbsent(store)
    }

    private fun assertAbsent(store: KeyStore) {
        assertFalse(store.containsAlias(ALIAS))
        assertNull(store.getKey(ALIAS, null))
        assertNull(store.getCertificate(ALIAS))
    }
}

internal class VncTestIdentityCleanup {
    private var workersPending = false

    fun <T> withEntry(open: () -> T, delete: (T) -> Unit, test: (T) -> Unit) {
        checkWorkersFinished()
        val store = open()
        AutoCloseable {
            checkWorkersFinished()
            delete(store)
        }.use { test(store) }
    }

    fun withWorkers(stop: () -> Unit, test: () -> Unit) {
        checkWorkersFinished()
        workersPending = true
        AutoCloseable {
            stop()
            // A cancelled wait can leave the server cleaning up on its selector thread.
            workersPending = false
        }.use { test() }
    }

    private fun checkWorkersFinished() {
        check(!workersPending) { "VNC server shutdown unconfirmed. Test key deletion and reuse blocked." }
    }
}
