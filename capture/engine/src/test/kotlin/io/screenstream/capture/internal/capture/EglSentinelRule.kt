package io.screenstream.capture.internal.capture

import android.opengl.EGL14
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import io.mockk.mockk
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/**
 * The local Android stubs have no native sentinel handles. Keep each test's opaque replacements
 * installed for its entire lifetime, including work dispatched to its own threads.
 */
internal class EglSentinelRule : TestRule {
    override fun apply(base: Statement, description: Description): Statement = object : Statement() {
        override fun evaluate(): Unit = synchronized(sentinelLock) {
            val savedDisplay = EGL14.EGL_NO_DISPLAY
            val savedContext = EGL14.EGL_NO_CONTEXT
            val savedSurface = EGL14.EGL_NO_SURFACE
            val noDisplay = mockk<EGLDisplay>()
            val noContext = mockk<EGLContext>()
            val noSurface = mockk<EGLSurface>()
            try {
                EGL14.EGL_NO_DISPLAY = noDisplay
                EGL14.EGL_NO_CONTEXT = noContext
                EGL14.EGL_NO_SURFACE = noSurface
                base.evaluate()
            } finally {
                EGL14.EGL_NO_DISPLAY = savedDisplay
                EGL14.EGL_NO_CONTEXT = savedContext
                EGL14.EGL_NO_SURFACE = savedSurface
            }
        }
    }

    private companion object {
        private val sentinelLock = Any()
    }
}
