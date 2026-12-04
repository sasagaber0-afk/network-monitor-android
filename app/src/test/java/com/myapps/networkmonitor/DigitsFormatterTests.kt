package com.myapps.networkmonitor

import com.myapps.networkmonitor.ui.theme.DigitsFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DigitsFormatterTests {
    @Test
    fun `latin text is untouched when arabic digits are off`() {
        assertEquals("Used 12 MB", DigitsFormatter.dig("Used 12 MB", useArabicDigits = false))
    }

    @Test
    fun `digits convert to arabic indic`() {
        assertEquals("استهلاك ١٢٣ ميجا", DigitsFormatter.dig("استهلاك 123 ميجا", useArabicDigits = true))
    }

    @Test
    fun `technical tokens are protected`() {
        assertTrue(DigitsFormatter.dig("Gateway 192.168.1.1", true).contains("192.168.1.1"))
        assertTrue(DigitsFormatter.dig("Subnet 192.168.1.0/24", true).contains("192.168.1.0/24"))
        assertTrue(DigitsFormatter.dig("MAC 24:79:ef:45:b1:2b", true).contains("24:79:ef:45:b1:2b"))
        assertTrue(DigitsFormatter.dig("Dial *365*0#", true).contains("*365*0#"))
        assertTrue(DigitsFormatter.dig("Proxy 127.0.0.1:18890", true).contains(":18890"))
        assertTrue(DigitsFormatter.dig("Version v1.0.4", true).contains("v1.0.4"))
    }

    @Test
    fun `number formatting uses arabic separators`() {
        assertEquals("١٬٢٣٤٫٥", DigitsFormatter.nf("%,.1f", 1234.5, useArabicDigits = true))
        assertEquals("1,234.5", DigitsFormatter.nf("%,.1f", 1234.5, useArabicDigits = false))
    }

    @Test
    fun `bidi isolate wraps value`() {
        assertEquals("\u2068SIM 1\u2069", DigitsFormatter.bidiIsolate("SIM 1"))
    }
}
