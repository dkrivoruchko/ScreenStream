package io.screenstream.capture

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import io.mockk.every
import io.mockk.mockk
import kotlin.test.Test
import kotlin.test.assertFailsWith

internal class CaptureMetricsSourceValidationTest {
    @Test
    fun fromDisplayRejectsMissingApplicationContext() {
        val context = mockk<Context>()
        every { context.applicationContext } returns null
        val display = display()
        assertFailsWith<IllegalArgumentException> { CaptureMetricsSource.fromDisplay(context, display) }
    }

    @Test
    fun fromDisplayRejectsMissingDisplayService() {
        val context = applicationWithService(null)
        val display = display()
        assertFailsWith<IllegalArgumentException> { CaptureMetricsSource.fromDisplay(context, display) }
    }

    @Test
    fun invalidTargetIsRejectedEvenWithAValidAssociation() {
        assertRejected(target = display(valid = false), association = display())
    }

    @Test
    fun validTargetRequiresAnAssociation() {
        assertRejected(target = display(), association = null)
    }

    @Test
    fun validTargetRejectsAnInvalidAssociation() {
        assertRejected(target = display(), association = display(valid = false))
    }

    @Test
    fun validTargetRejectsAnAssociationWithADifferentId() {
        assertRejected(target = display(), association = display(id = TARGET_ID + 1))
    }

    private fun assertRejected(target: Display, association: Display?) {
        val manager = mockk<DisplayManager>()
        every { manager.getDisplay(TARGET_ID) } returns association
        val context = applicationWithService(manager)
        assertFailsWith<IllegalArgumentException> { CaptureMetricsSource.fromDisplay(context, target) }
    }

    private fun applicationWithService(manager: DisplayManager?): Context {
        val application = mockk<Context>()
        every { application.applicationContext } returns application
        every { application.getSystemService(DisplayManager::class.java) } returns manager
        return application
    }

    private fun display(id: Int = TARGET_ID, valid: Boolean = true): Display {
        val display = mockk<Display>()
        every { display.displayId } returns id
        every { display.isValid } returns valid
        return display
    }

    private companion object {
        const val TARGET_ID = 7
    }
}
