package com.myapps.networkmonitor.ui.theme

import java.util.Locale

data class PaletteOption(
    val id: String,
    val titleEn: String,
    val titleAr: String,
)

val AVAILABLE_PALETTES = listOf(
    PaletteOption("ocean", "Ocean", "أزرق بحري"),
    PaletteOption("emerald", "Emerald", "أخضر زمردي"),
    PaletteOption("sunset", "Sunset", "غروب دافئ"),
    PaletteOption("violet", "Violet", "بنفسجي"),
    PaletteOption("rose", "Rose", "وردي"),
    PaletteOption("gold", "Gold", "ذهبي"),
    PaletteOption("graphite", "Graphite", "رمادي داكن"),
    PaletteOption("dynamic", "Dynamic", "ألوان النظام"),
)

object DigitsFormatter {
    // Protect technical tokens (USSD codes, IPv4/CIDR, MAC addresses, port suffixes, semver tags) from digit conversion.
    private val PROTECTED_TOKEN_REGEX = Regex(
        """\*[0-9*#]+#|(?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}|\b\d{1,3}(?:\.\d{1,3}){3}(?:/\d{1,2})?\b|:\d{2,5}\b|\bv?\d+\.\d+\.\d+\b"""
    )

    fun isArabicUi(appLanguagePref: String = "system", locale: Locale = Locale.getDefault()): Boolean =
        appLanguagePref == "ar" || (appLanguagePref == "system" && locale.language == "ar")

    fun dig(text: String, useArabicDigits: Boolean = isArabicUi()): String {
        if (!useArabicDigits || text.isEmpty()) return text
        val protectedRanges = PROTECTED_TOKEN_REGEX.findAll(text).map { it.range }.toList()
        val sb = StringBuilder(text.length)
        for ((idx, ch) in text.withIndex()) {
            val isProtected = protectedRanges.any { idx in it }
            if (!isProtected && ch in '0'..'9') {
                sb.append('\u0660' + (ch - '0'))
            } else {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun nf(fmt: String, value: Double, useArabicDigits: Boolean = isArabicUi()): String {
        val raw = String.format(Locale.US, fmt, value)
        if (!useArabicDigits) return raw
        val mapped = raw.replace(',', '\u066C').replace('.', '\u066B')
        return dig(mapped, useArabicDigits = true)
    }

    fun bidiIsolate(value: String): String = "\u2068$value\u2069"
}
