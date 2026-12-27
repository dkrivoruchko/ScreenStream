package io.screenstream.vnc.ui.settings

import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

internal class SettingNumberFormatTest {
    @Test
    fun fractionalDraftsUseTheEditorLocaleAndRejectInvalidPastesAsAWhole() {
        for (locale in listOf(Locale.US, Locale.FRANCE, Locale.forLanguageTag("ar-EG"))) {
            val numbers = SettingNumberFormat(locale)
            for (input in listOf("12.34", "12,34", "12\u066B34")) {
                assertEquals(12.34, numbers.parseDecimal(input, 2))
            }
            assertEquals(12.34, numbers.parseDecimal(numbers.format(12.34), 2))
            assertEquals(12.0, numbers.parseDecimal("12.", 2))
            assertEquals("", numbers.decimalDraft("", 2))
            assertNull(numbers.parseDecimal("", 2))
            for (invalid in listOf("12.345", "123.4", "12..", "1,2.3", "-2", "2e1", "1 2")) {
                assertNull(numbers.decimalDraft(invalid, 2), invalid)
                assertNull(numbers.parseDecimal(invalid, 2), invalid)
            }
        }
    }

    @Test
    fun integerFieldsAcceptLocalizedDigitsWithoutTruncatingInvalidOrOverflowingValues() {
        val numbers = SettingNumberFormat(Locale.forLanguageTag("ar-EG"))
        assertEquals(5901, numbers.parseInteger("٥٩٠١"))
        assertEquals(Int.MAX_VALUE, numbers.parseInteger("2147483647"))
        for (input in listOf("2147483648", "12.0", "1,000", "12\n", "-1", "")) {
            assertNull(numbers.parseInteger(input), input)
        }
    }
}
