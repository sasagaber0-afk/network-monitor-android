package com.myapps.networkmonitor.core.vodafone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class VodafoneLegacyParsersTests {

    private val us = Locale.US

    @Test
    fun `plain numbers and thousands separators`() {
        assertEquals(1500.0, LocaleNumberParser.parseNum("1,500", us)!!, 0.0)
        assertEquals(1.5, LocaleNumberParser.parseNum("1,5", us)!!, 0.0)
        assertEquals(1234.5, LocaleNumberParser.parseNum("1,234.5", us)!!, 0.0)
        assertEquals(1234.5, LocaleNumberParser.parseNum("1.234,5", us)!!, 0.0)
        assertEquals(1234567.0, LocaleNumberParser.parseNum("1,234,567", us)!!, 0.0)
    }

    @Test
    fun `arabic indic digits and separators`() {
        assertEquals(1234.0, LocaleNumberParser.parseNum("١٢٣٤", us)!!, 0.0)
        assertEquals(12.5, LocaleNumberParser.parseNum("١٢٫٥", us)!!, 0.0)
        assertEquals(2500.0, LocaleNumberParser.parseNum("٢٬٥٠٠", us)!!, 0.0)
    }

    @Test
    fun `invalid input returns null`() {
        assertNull(LocaleNumberParser.parseNum("abc", us))
        assertNull(LocaleNumberParser.parseNum("", us))
    }

    @Test
    fun `parses mb and units blocks with dates`() {
        val msg = "متبقي 1500 ميجا صالح حتى 08-Nov-26 متبقي 200 وحدة صالحه حتي 09-Nov-26"
        val r = VodafoneArabicMessageParser.parse(msg)
        assertNotNull(r)
        assertEquals(1500.0, r!!.mb, 0.0)
        assertEquals(200.0, r.units, 0.0)
        assertEquals("08-Nov-26", r.mbUntil)
        assertEquals("09-Nov-26", r.unitsUntil)
    }

    @Test
    fun `arabic indic digits in message are folded`() {
        val r = VodafoneArabicMessageParser.parse("متبقي ١٥٠٠ ميجا")
        assertEquals(1500.0, r!!.mb, 0.0)
    }

    @Test
    fun `units for all networks are minutes and ignored but tracked`() {
        val msg = "متبقي 3779 وحدة لكل الشبكات صالحه حتي 08-Nov-26 متبقي 800 ميجا"
        val r = VodafoneArabicMessageParser.parse(msg)!!
        assertEquals(800.0, r.mb, 0.0)
        assertEquals(0.0, r.units, 0.0)
        assertEquals(3779.0, r.ignoredUnits, 0.0)
    }

    @Test
    fun `unrelated text returns null`() {
        assertNull(VodafoneArabicMessageParser.parse("hello world"))
        assertNull(VodafoneArabicMessageParser.parse("متبقي 50 دقيقة"))
    }

    @Test
    fun `per line overrides change classification`() {
        val msg = "متبقي 500 وحدة صالح حتى 01-Dec-26"
        val auto = VodafoneArabicMessageParser.parseParts(msg).single()
        assertEquals("units", auto.kind)
        val forced = VodafoneArabicMessageParser.parse(msg, overrides = mapOf(auto.signature to "mb"))!!
        assertEquals(500.0, forced.mb, 0.0)
        assertEquals(0.0, forced.units, 0.0)
    }

    @Test
    fun `sender trust rules`() {
        assertTrue(VodafoneArabicMessageParser.isTrustedVodafoneSender("Vodafone"))
        assertTrue(VodafoneArabicMessageParser.isTrustedVodafoneSender("868"))
        assertTrue(VodafoneArabicMessageParser.isTrustedVodafoneSender("+8000"))
        assertFalse(VodafoneArabicMessageParser.isTrustedVodafoneSender("+201001234567"))
        assertFalse(VodafoneArabicMessageParser.isTrustedVodafoneSender(""))
        assertTrue(VodafoneArabicMessageParser.isTrustedVodafoneSender("MyBank", listOf("mybank")))
        assertFalse(VodafoneArabicMessageParser.isTrustedVodafoneSender("Vodafone", listOf("mybank")))
    }

    @Test
    fun `gift with equal start and end date drops the end date`() {
        assertEquals("2026-11-01" to "", VodafoneArabicMessageParser.normalizeEqualDateGift("2026-11-01", "2026-11-01"))
        assertEquals("2026-11-01" to "2026-12-01", VodafoneArabicMessageParser.normalizeEqualDateGift("2026-11-01", "2026-12-01"))
    }

    @Test
    fun `estimated bytes sums mb and units`() {
        val r = VodafoneArabicMessageParser.parse("متبقي 100 ميجا متبقي 50 وحدة")!!
        assertEquals(150_000_000L, r.totalEstimatedBytes)
    }
}
