package io.screenstream.capture.internal.capture

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import io.mockk.mockk
import org.junit.Rule
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class EglOwnerSharedDisplayTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    fun secondOwnerKeepsWorkingAcrossTheFirstOwnersContextDestruction() {
        verifyOwnerIsolation(denyUnbind = false)
    }

    @Test
    fun secondOwnerKeepsWorkingWhenTheFirstOwnerCannotUnbind() {
        verifyOwnerIsolation(denyUnbind = true)
    }

    private fun verifyOwnerIsolation(denyUnbind: Boolean) {
        val model = SharedDisplayModel()
        val a = model.client(holdDestruction = !denyUnbind, denyUnbind = denyUnbind)
        val b = model.client()
        val threadA = Executors.newSingleThreadExecutor()
        val threadB = Executors.newSingleThreadExecutor()
        try {
            threadA.submit<EglOwner.FragmentPrecision> { a.owner.open() }.get(5, TimeUnit.SECONDS)
            val closingA = threadA.submit<EglOwner.EglRetirementOutcome> {
                a.owner.close(allowInitializationRelease = true)
            }
            if (denyUnbind) {
                assertNotNull(closingA.get(5, TimeUnit.SECONDS).residue)
            } else {
                check(model.cleanupEntered.await(5, TimeUnit.SECONDS)) { "Owner A did not reach the cleanup gate" }
            }
            threadB.submit<EglOwner.FragmentPrecision> { b.owner.open() }.get(5, TimeUnit.SECONDS)
            threadB.submit { b.createTexture() }.get(5, TimeUnit.SECONDS)

            model.cleanupMayReturn.countDown()
            val retiredA = closingA.get(5, TimeUnit.SECONDS)
            if (denyUnbind) {
                assertNotNull(retiredA.cleanupFailure)
                assertNotNull(retiredA.residue)
                assertNull(retiredA.namespaceDestroyedProof)
            } else {
                assertNull(retiredA.cleanupFailure)
                assertNull(retiredA.residue)
                val proof = assertNotNull(retiredA.namespaceDestroyedProof)
                assertTrue(proof.matches(a.owner))
                assertFalse(proof.retires(EglOwner.GLNameResidue(b.owner, IllegalStateException("Unretired B name"))))
            }
            val repeatedA = threadA.submit<EglOwner.EglRetirementOutcome> {
                a.owner.close(allowInitializationRelease = true)
            }.get(5, TimeUnit.SECONDS)
            if (denyUnbind) assertNotNull(repeatedA.residue) else assertNull(repeatedA.residue)

            threadB.submit { b.createTexture() }.get(5, TimeUnit.SECONDS)
            val retiredB = threadB.submit<EglOwner.EglRetirementOutcome> {
                b.owner.close(allowInitializationRelease = true)
            }.get(5, TimeUnit.SECONDS)
            assertNull(retiredB.cleanupFailure)
            assertNull(retiredB.residue)
            assertTrue(assertNotNull(retiredB.namespaceDestroyedProof).matches(b.owner))
        } finally {
            model.cleanupMayReturn.countDown()
            // Always enqueue release on each binding thread, including when an assertion ends the overlap early.
            val releaseA = threadA.submit { a.owner.close(allowInitializationRelease = true) }
            val releaseB = threadB.submit { b.owner.close(allowInitializationRelease = true) }
            threadA.shutdown()
            threadB.shutdown()
            val aExited = threadA.awaitTermination(5, TimeUnit.SECONDS)
            val bExited = threadB.awaitTermination(5, TimeUnit.SECONDS)
            if (!aExited) threadA.shutdownNow()
            if (!bExited) threadB.shutdownNow()
            check(aExited && bExited) { "Shared-display test workers did not finish" }
            releaseA.get(5, TimeUnit.SECONDS)
            releaseB.get(5, TimeUnit.SECONDS)
        }
    }

    /**
     * Simulates cooperating callers with separate bindings and initialization references on one display. Tests can
     * hold one client's context destruction or reject its unbind while the other performs GLES work. This covers
     * owner isolation under the shared-display model.
     */
    private class SharedDisplayModel {
        private val lock = Any()
        private val display: EGLDisplay = mockk()
        private val contexts = mutableSetOf<EGLContext>()
        private val surfaces = mutableSetOf<EGLSurface>()
        private val bindings = mutableMapOf<Thread, Pair<EGLContext, EGLSurface>>()
        private var references = 0
        private var nextTexture = 1
        val cleanupEntered = CountDownLatch(1)
        val cleanupMayReturn = CountDownLatch(1)

        fun client(holdDestruction: Boolean = false, denyUnbind: Boolean = false): Client =
            Client(holdDestruction, denyUnbind)

        private fun releaseReference() {
            check(references > 0)
            references -= 1
            if (references == 0) {
                contexts.clear()
                surfaces.clear()
            }
        }

        inner class Client(private val holdDestruction: Boolean, private val denyUnbind: Boolean) {
            val context: EGLContext = mockk()
            val surface: EGLSurface = mockk()
            private val config: EGLConfig = mockk()
            private var ownsInitialization = false
            private var threadReleased = false
            private val baseGl = GraphicsTestGlesPlatform()
            private val gl = object : GlesPlatform by baseGl {
                override fun genTextures(names: IntArray) = synchronized(lock) {
                    requireLiveBinding()
                    names[0] = nextTexture++
                }

                override fun getInteger(name: Int, values: IntArray) = synchronized(lock) {
                    requireLiveBinding()
                    baseGl.getInteger(name, values)
                }

                override fun getFragmentHighFloatPrecisionFormat(range: IntArray, precision: IntArray) = synchronized(lock) {
                    requireLiveBinding()
                    baseGl.getFragmentHighFloatPrecisionFormat(range, precision)
                }
            }
            private val platform = object : EglPlatform {
                override val currentDisplay: EGLDisplay
                    get() = synchronized(lock) { if (bindings.containsKey(Thread.currentThread())) display else EGL14.EGL_NO_DISPLAY }
                override val currentContext: EGLContext
                    get() = synchronized(lock) { bindings[Thread.currentThread()]?.first ?: EGL14.EGL_NO_CONTEXT }
                override val currentReadSurface: EGLSurface
                    get() = synchronized(lock) { bindings[Thread.currentThread()]?.second ?: EGL14.EGL_NO_SURFACE }
                override val currentDrawSurface: EGLSurface get() = currentReadSurface
                override fun getDefaultDisplay(): EGLDisplay = display
                override fun initialize(display: EGLDisplay): Boolean = synchronized(lock) {
                    assertSame(this@SharedDisplayModel.display, display)
                    check(!ownsInitialization)
                    ownsInitialization = true
                    references += 1
                    true
                }

                override fun chooseConfig(display: EGLDisplay, attributes: IntArray, configs: Array<EGLConfig?>, count: IntArray): Boolean {
                    configs[0] = config
                    count[0] = 1
                    return true
                }

                override fun createContext(display: EGLDisplay, config: EGLConfig, attributes: IntArray): EGLContext = synchronized(lock) {
                    check(references > 0)
                    check(contexts.add(context))
                    context
                }

                override fun createPbufferSurface(display: EGLDisplay, config: EGLConfig, attributes: IntArray): EGLSurface = synchronized(lock) {
                    check(references > 0)
                    check(surfaces.add(surface))
                    surface
                }

                override fun makeCurrent(display: EGLDisplay, surface: EGLSurface, context: EGLContext): Boolean = synchronized(lock) {
                    if (context === EGL14.EGL_NO_CONTEXT) {
                        if (denyUnbind) return@synchronized false
                        bindings.remove(Thread.currentThread())
                    } else {
                        check(references > 0 && context in contexts && surface in surfaces)
                        bindings[Thread.currentThread()] = context to surface
                    }
                    true
                }

                override fun destroyContext(display: EGLDisplay, context: EGLContext): Boolean {
                    // Never hold the model monitor across the test gate: B must execute while A is held.
                    if (holdDestruction) {
                        cleanupEntered.countDown()
                        check(cleanupMayReturn.await(15, TimeUnit.SECONDS)) { "Context destruction gate never released" }
                    }
                    return synchronized(lock) {
                        assertSame(this@Client.context, context)
                        check(bindings.values.none { it.first === context })
                        check(contexts.remove(context))
                        true
                    }
                }

                override fun destroySurface(display: EGLDisplay, surface: EGLSurface): Boolean = synchronized(lock) {
                    assertSame(this@Client.surface, surface)
                    check(bindings.values.none { it.second === surface })
                    check(surfaces.remove(surface))
                    true
                }

                override fun releaseDisplayInitialization(display: EGLDisplay): Boolean = synchronized(lock) {
                    assertSame(this@SharedDisplayModel.display, display)
                    check(context !in contexts && surface !in surfaces)
                    check(ownsInitialization)
                    ownsInitialization = false
                    releaseReference()
                    true
                }

                override fun releaseThread(): Boolean = synchronized(lock) {
                    check(!bindings.containsKey(Thread.currentThread()))
                    check(!threadReleased)
                    threadReleased = true
                    true
                }

                override fun getError(): Int = EGL14.EGL_BAD_ACCESS
            }
            val owner = EglOwner(platform, gl)

            fun createTexture() {
                val names = IntArray(1)
                owner.runGlesGroup { api ->
                    api.genTextures(names)
                    names[0] != 0
                }
                assertTrue(names[0] != 0, "The second owner could not acquire a texture")
            }

            private fun requireLiveBinding() {
                check(references > 0 && context in contexts && surface in surfaces)
                check(bindings[Thread.currentThread()] == context to surface)
            }
        }
    }
}
