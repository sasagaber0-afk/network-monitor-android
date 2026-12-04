package com.myapps.networkmonitor.core.vodafone

import java.text.DecimalFormatSymbols
import java.util.Locale

object LocaleNumberParser {
    fun parseNum(raw: String, locale: Locale = Locale.getDefault()): Double? {
        val sb = StringBuilder()
        for (ch in raw.trim()) {
            when {
                ch in '\u0660'..'\u0669' -> sb.append('0' + (ch - '\u0660'))
                ch in '\u06F0'..'\u06F9' -> sb.append('0' + (ch - '\u06F0'))
                ch == '\u066B' -> sb.append('.')
                ch == '\u066C' || ch == ' ' || ch == '\u00A0' -> {}
                else -> sb.append(ch)
            }
        }
        var text = sb.toString()
        val lastComma = text.lastIndexOf(',')
        if (lastComma >= 0) {
            val lastDot = text.lastIndexOf('.')
            val tail = text.length - lastComma - 1
            val localeComma = DecimalFormatSymbols.getInstance(locale).decimalSeparator == ','
            val commaIsDecimal = when {
                lastDot > lastComma -> false
                lastDot >= 0 -> true
                text.count { it == ',' } > 1 -> false
                tail == 3 -> localeComma
                else -> true
            }
            text = if (commaIsDecimal) {
                text.replace(".", "").replace(",", ".")
            } else {
                text.replace(",", "")
            }
        }
        return text.toDoubleOrNull()?.takeIf { it.isFinite() }
    }
}

data class ParsedVodafoneMessagePart(
    val text: String,
    val signature: String,
    val amount: Double,
    val validUntil: String,
    val kind: String,
    val hasUnitWord: Boolean,
)

data class ParsedVodafoneSmsReply(
    val mb: Double,
    val units: Double,
    val mbUntil: String,
    val unitsUntil: String,
    val ignoredUnits: Double,
    val parts: List<ParsedVodafoneMessagePart>,
) {
    val totalEstimatedBytes: Long
        get() = ((mb + units) * 1_000_000.0).toLong().coerceAtLeast(0L)
}

object VodafoneArabicMessageParser {
    const val DEFAULT_USSD_CODE = "*365*0#"
    val DEFAULT_MARKERS = listOf("متبقي", "متبقى")
    val DEFAULT_SKIP_WORDS = listOf("لكل الشبكات", "دقيق")
    val DEFAULT_UNIT_WORDS = listOf("وحدة", "وحدات")
    val DEFAULT_MB_WORDS = listOf("ميجا")

    private val DATE_REGEX = Regex("""\d{1,2}-[A-Za-z]{3}-\d{2,4}|\d{1,2}-\d{1,2}-\d{4}""")

    fun foldArabic(raw: String): String {
        val sb = StringBuilder(raw.length)
        for ((i, ch) in raw.withIndex()) {
            when {
                ch == ',' -> {
                    val prevDigit = i > 0 && (raw[i - 1].isDigit() || raw[i - 1] in '\u0660'..'\u0669')
                    val nextDigits = (1..3).count { i + it < raw.length && raw[i + it].isDigit() }
                    val after = if (i + 4 < raw.length) raw[i + 4].isDigit() else false
                    val nextIsDigit = i + 1 < raw.length && raw[i + 1].isDigit()
                    if (prevDigit && nextIsDigit && !(nextDigits == 3 && !after)) sb.append('.')
                }
                ch in '\u0660'..'\u0669' -> sb.append('0' + (ch - '\u0660'))
                ch in '\u06F0'..'\u06F9' -> sb.append('0' + (ch - '\u06F0'))
                ch == '\u066B' -> sb.append('.')
                ch == '\u066C' -> {}
                ch in '\u200B'..'\u200F' || ch in '\u202A'..'\u202E' || ch in '\u2066'..'\u2069' ||
                    ch == '\uFEFF' || ch == '\u061C' || ch == '\u0640' || ch in '\u064B'..'\u065F' -> {}
                ch == '\u00A0' || ch == '\u202F' || ch == '\u2007' -> sb.append(' ')
                ch == '\u0649' -> sb.append('\u064A')
                ch == '\u0629' -> sb.append('\u0647')
                ch == '\u0623' || ch == '\u0625' || ch == '\u0622' -> sb.append('\u0627')
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun isTrustedVodafoneSender(sender: String?, customSenders: List<String> = emptyList()): Boolean {
        val s = sender?.trim().orEmpty()
        if (s.isEmpty()) return false
        if (customSenders.isNotEmpty()) return customSenders.any { it.equals(s, ignoreCase = true) }
        val digits = s.removePrefix("+")
        if (digits.isNotEmpty() && digits.all { it.isDigit() }) return digits.length in 3..6
        return s.contains("vodafone", ignoreCase = true) || s.contains("فودافون")
    }

    fun hasRemainingMarker(text: String, markers: List<String> = DEFAULT_MARKERS): Boolean {
        val folded = foldArabic(text)
        return markers.any { folded.contains(foldArabic(it)) }
    }

    fun parseParts(
        text: String,
        markers: List<String> = DEFAULT_MARKERS,
        skipWords: List<String> = DEFAULT_SKIP_WORDS,
        unitWords: List<String> = DEFAULT_UNIT_WORDS,
        mbWords: List<String> = DEFAULT_MB_WORDS,
        overrides: Map<String, String> = emptyMap(),
    ): List<ParsedVodafoneMessagePart> {
        val folded = foldArabic(text)
        val itemRegex = Regex("(?:" + markers.joinToString("|") { Regex.escape(foldArabic(it)) } + ")\\s*([0-9]+(?:\\.[0-9]+)?)")
        val skip = skipWords.map(::foldArabic)
        val units = unitWords.map(::foldArabic)
        val mbs = mbWords.map(::foldArabic)
        val hits = itemRegex.findAll(folded).toList()
        val out = ArrayList<ParsedVodafoneMessagePart>(hits.size)

        for ((i, m) in hits.withIndex()) {
            val end = if (i + 1 < hits.size) hits[i + 1].range.first else folded.length
            val block = folded.substring(m.range.first, end)
            val amount = m.groupValues[1].toDoubleOrNull() ?: continue
            val dateMatch = DATE_REGEX.find(block)
            val date = dateMatch?.value ?: ""
            val validIdx = block.indexOf(foldArabic("صالح")).takeIf { it >= 0 }
            val cut = listOfNotNull(dateMatch?.range?.first, validIdx).minOrNull()
            val from = minOf(m.value.length, block.length)
            val sig = block.substring(from, maxOf(from, cut ?: block.length))
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(60)
            val firstKind = (units + mbs).map { block.indexOf(it) }.filter { it >= 0 }.minOrNull()
            val firstSkip = skip.map { block.indexOf(it) }.filter { it >= 0 }.minOrNull()
            val isMinutes = if (cut != null) {
                skip.any { block.substring(0, cut).contains(it) }
            } else {
                firstSkip != null && (firstKind == null || firstSkip < firstKind)
            }
            val autoKind = when {
                isMinutes -> "minutes"
                units.any { block.contains(it) } -> "units"
                mbs.any { block.contains(it) } -> "mb"
                else -> "other"
            }
            out += ParsedVodafoneMessagePart(
                text = block.replace(Regex("\\s+"), " ").trim(),
                signature = sig,
                amount = amount,
                validUntil = date,
                kind = overrides[sig] ?: autoKind,
                hasUnitWord = units.any { block.contains(it) },
            )
        }
        return out
    }

    fun parse(
        text: String,
        markers: List<String> = DEFAULT_MARKERS,
        skipWords: List<String> = DEFAULT_SKIP_WORDS,
        unitWords: List<String> = DEFAULT_UNIT_WORDS,
        mbWords: List<String> = DEFAULT_MB_WORDS,
        overrides: Map<String, String> = emptyMap(),
    ): ParsedVodafoneSmsReply? {
        var mb = 0.0
        var units = 0.0
        var mbUntil = ""
        var unitsUntil = ""
        var ignoredUnits = 0.0
        var found = false
        val parts = parseParts(text, markers, skipWords, unitWords, mbWords, overrides)
        for (p in parts) {
            if (p.kind == "minutes" && p.hasUnitWord) ignoredUnits += p.amount
            when (p.kind) {
                "mb" -> {
                    mb += p.amount
                    if (p.validUntil.isNotEmpty() && mbUntil.isEmpty()) mbUntil = p.validUntil
                    found = true
                }
                "units" -> {
                    units += p.amount
                    if (p.validUntil.isNotEmpty() && unitsUntil.isEmpty()) unitsUntil = p.validUntil
                    found = true
                }
            }
        }
        return if (found) ParsedVodafoneSmsReply(mb, units, mbUntil, unitsUntil, ignoredUnits, parts) else null
    }

    fun normalizeEqualDateGift(startDate: String?, endDate: String?): Pair<String, String> {
        val s = startDate?.trim().orEmpty()
        val e = endDate?.trim().orEmpty()
        return if (s.isNotEmpty() && s == e) s to "" else s to e
    }
}
