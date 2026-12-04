package com.myapps.networkmonitor.core.vodafone

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Base64
import java.util.Locale

object VodafoneShellAndCurl {
    const val DEFAULT_BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val NO_ARG_FLAGS = setOf(
        "--compressed", "-s", "--silent", "-S", "--show-error",
        "-k", "--insecure", "-L", "--location", "-i", "--include",
        "-v", "--verbose", "--http2", "--http1.1",
    )

    fun normalizeValidMsisdn(raw: String?): String? {
        val digits = raw?.trim()?.takeIf { it.isNotEmpty() && it.all { ch -> ch in '0'..'9' } } ?: return null
        return when {
            digits.length == 10 && digits.substring(0, 2) in setOf("10", "11", "12", "15") -> "0$digits"
            digits.length == 11 && digits.startsWith("0") && digits.substring(0, 3) in setOf("010", "011", "012", "015") -> digits
            digits.length == 12 && digits.startsWith("20") -> normalizeValidMsisdn(digits.substring(2))
            else -> null
        }
    }

    fun isOfficialVodafoneHost(host: String): Boolean {
        val h = host.trim().lowercase(Locale.US).trimEnd('.')
        return h == "vodafone.com.eg" || h.endsWith(".vodafone.com.eg")
    }

    fun isValidVodafoneApiEndpoint(urlString: String): Boolean {
        val url = urlString.trim().toHttpUrlOrNull() ?: return false
        if (!url.isHttps) return false
        if (!isOfficialVodafoneHost(url.host)) return false
        val path = url.encodedPath.lowercase(Locale.US)
        if (!path.contains("/services/dxl/")) return false
        val rejected = listOf("/i18n/", "/assets/", "/webcontentapiv2/", "web_chat", "eligibleproductoffering")
        if (rejected.any { path.contains(it) }) return false
        val msisdnParam = url.queryParameter("msisdn")
        if (msisdnParam != null) {
            val d = msisdnParam.trim()
            if (d.isEmpty() || !d.all { it in '0'..'9' }) return false
        }
        return true
    }

    fun canonicalVodafoneEndpointKey(urlString: String): String {
        val url = urlString.toHttpUrlOrNull() ?: return urlString
        val segments = url.pathSegments.filter { it.isNotEmpty() }
        val dxlIdx = segments.indexOf("dxl")
        val tail = if (dxlIdx >= 0 && dxlIdx + 1 < segments.size) {
            segments.drop(dxlIdx + 1).joinToString("/")
        } else {
            segments.joinToString("/")
        }
        val extraType = url.queryParameter("type")?.takeIf { it.isNotEmpty() }
        return if (extraType != null) "$tail?type=$extraType" else tail
    }

    fun buildCurlCommand(
        url: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
    ): String {
        fun shQuote(s: String): String = "'" + s.replace("'", "'\"'\"'") + "'"
        val sb = StringBuilder("curl ${shQuote(url)}")
        if (!method.equals("GET", ignoreCase = true)) {
            sb.append(" -X ${method.uppercase(Locale.US)}")
        }
        for ((k, v) in headers.entries.sortedBy { it.key.lowercase(Locale.US) }) {
            sb.append(" -H ${shQuote("$k: $v")}")
        }
        if (body != null && body.isNotEmpty()) {
            sb.append(" --data-raw ${shQuote(String(body, Charsets.UTF_8))}")
        }
        return sb.toString()
    }

    fun splitMultipleCurlCommands(rawInput: String): List<String> {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return emptyList()
        val blocks = mutableListOf<String>()
        val currentLines = mutableListOf<String>()

        fun flush() {
            val joined = currentLines.joinToString("\n").trim()
            if (joined.isNotEmpty()) blocks += joined
            currentLines.clear()
        }

        for (rawLine in trimmed.lines()) {
            val clean = rawLine.trim()
            val lower = clean.lowercase(Locale.US)
            val prevContinued = currentLines.lastOrNull()?.trimEnd()?.endsWith("\\") == true
            val startsCurl = !prevContinued && (lower.startsWith("curl ") || lower == "curl")
            val startsUrl = !prevContinued &&
                currentLines.firstOrNull()?.trimStart()?.lowercase(Locale.US)?.startsWith("curl") != true &&
                (lower.startsWith("http://") || lower.startsWith("https://"))
            if ((startsCurl || startsUrl) && currentLines.isNotEmpty()) flush()
            if (clean.isNotEmpty()) currentLines += rawLine
        }
        flush()
        return blocks
    }

    fun parseCurlOrUrl(rawInput: String): ParsedHttpRequest {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) throw IspQuotaSyncException.EmptyRequest()

        val normalized = trimmed.replace("\\\r\n", " ").replace("\\\n", " ").trim()
        val lowerNorm = normalized.lowercase(Locale.US)
        if ((lowerNorm.startsWith("http://") || lowerNorm.startsWith("https://")) && !normalized.any { it.isWhitespace() }) {
            val httpUrl = normalized.toHttpUrlOrNull() ?: throw IspQuotaSyncException.InvalidUrl()
            return ParsedHttpRequest(httpUrl.toString(), "GET", emptyMap(), null)
        }

        val tokens = tokenizeShell(normalized).toMutableList()
        if (tokens.firstOrNull()?.equals("curl", ignoreCase = true) == true) {
            tokens.removeAt(0)
        }

        var explicitMethod: String? = null
        var urlString: String? = null
        val headers = linkedMapOf<String, String>()
        val bodyParts = mutableListOf<String>()
        var isJsonFlag = false

        var i = 0
        while (i < tokens.size) {
            val tok = tokens[i]
            val next = tokens.getOrNull(i + 1)
            when {
                (tok == "-X" || tok == "--request") && next != null -> {
                    explicitMethod = next.uppercase(Locale.US)
                    i += 2
                }
                (tok == "-H" || tok == "--header") && next != null -> {
                    parseHeaderLine(next)?.let { (k, v) -> headers[k] = v }
                    i += 2
                }
                (tok == "-b" || tok == "--cookie") && next != null -> {
                    headers["Cookie"] = next
                    i += 2
                }
                (tok == "-A" || tok == "--user-agent") && next != null -> {
                    headers["User-Agent"] = next
                    i += 2
                }
                (tok == "-e" || tok == "--referer") && next != null -> {
                    headers["Referer"] = next
                    i += 2
                }
                (tok == "-u" || tok == "--user") && next != null -> {
                    headers["Authorization"] = "Basic ${Base64.getEncoder().encodeToString(next.toByteArray(Charsets.UTF_8))}"
                    i += 2
                }
                tok in setOf("-d", "--data", "--data-raw", "--data-binary", "--data-ascii") && next != null -> {
                    bodyParts += next
                    i += 2
                }
                tok == "--json" && next != null -> {
                    bodyParts += next
                    isJsonFlag = true
                    i += 2
                }
                tok == "--url" && next != null -> {
                    urlString = next
                    i += 2
                }
                tok in NO_ARG_FLAGS -> i += 1
                tok.startsWith("-X") && tok.length > 2 -> {
                    explicitMethod = tok.substring(2).uppercase(Locale.US)
                    i += 1
                }
                tok.startsWith("--url=") -> {
                    urlString = tok.substring(6)
                    i += 1
                }
                !tok.startsWith("-") && tok.contains("://") -> {
                    val scheme = tok.substringBefore("://").lowercase(Locale.US)
                    if (scheme in setOf("http", "https")) {
                        urlString = tok
                    } else if (urlString == null) {
                        throw IspQuotaSyncException.UnsupportedScheme(scheme)
                    }
                    i += 1
                }
                else -> i += 1
            }
        }

        val finalUrl = urlString?.toHttpUrlOrNull()?.toString() ?: throw IspQuotaSyncException.InvalidUrl()
        if (isJsonFlag && headers.keys.none { it.equals("content-type", ignoreCase = true) }) {
            headers["Content-Type"] = "application/json"
        }
        val bodyBytes = if (bodyParts.isEmpty()) null else bodyParts.joinToString("&").toByteArray(Charsets.UTF_8)
        val method = explicitMethod ?: if (bodyBytes != null) "POST" else "GET"
        return ParsedHttpRequest(finalUrl, method, headers, bodyBytes)
    }

    private fun parseHeaderLine(raw: String): Pair<String, String>? {
        val idx = raw.indexOf(':')
        if (idx <= 0) return null
        val key = raw.substring(0, idx).trim()
        val valStr = raw.substring(idx + 1).trim()
        return if (key.isEmpty()) null else key to valStr
    }

    fun tokenizeShell(input: String): List<String> {
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        var hasCurrent = false
        var i = 0
        val n = input.length

        while (i < n) {
            val c = input[i]
            when {
                c.isWhitespace() -> {
                    if (hasCurrent) {
                        tokens += current.toString()
                        current.setLength(0)
                        hasCurrent = false
                    }
                    i += 1
                }
                c == '$' && i + 1 < n && input[i + 1] == '\'' -> {
                    hasCurrent = true
                    i = readAnsiCQuoted(input, i + 2, current)
                }
                c == '\'' -> {
                    hasCurrent = true
                    i += 1
                    while (i < n && input[i] != '\'') {
                        current.append(input[i])
                        i += 1
                    }
                    if (i < n) i += 1
                }
                c == '"' -> {
                    hasCurrent = true
                    i = readDoubleQuoted(input, i + 1, current)
                }
                c == '\\' && i + 1 < n -> {
                    hasCurrent = true
                    current.append(input[i + 1])
                    i += 2
                }
                else -> {
                    hasCurrent = true
                    current.append(c)
                    i += 1
                }
            }
        }
        if (hasCurrent) tokens += current.toString()
        return tokens
    }

    private fun readAnsiCQuoted(input: String, start: Int, out: StringBuilder): Int {
        var i = start
        val n = input.length
        while (i < n) {
            val sc = input[i]
            if (sc == '\'') return i + 1
            if (sc == '\\' && i + 1 < n) {
                i = readAnsiEscape(input, i, out)
            } else {
                out.append(sc)
                i += 1
            }
        }
        return i
    }

    private fun readAnsiEscape(input: String, backslashIdx: Int, out: StringBuilder): Int {
        val next = input[backslashIdx + 1]
        val n = input.length
        return when (next) {
            'n' -> { out.append('\n'); backslashIdx + 2 }
            'r' -> { out.append('\r'); backslashIdx + 2 }
            't' -> { out.append('\t'); backslashIdx + 2 }
            '\\', '\'', '"' -> { out.append(next); backslashIdx + 2 }
            'x' -> {
                val hex = if (backslashIdx + 3 < n) input.substring(backslashIdx + 2, backslashIdx + 4) else null
                val code = hex?.toIntOrNull(16)
                if (code != null) {
                    out.append(code.toChar())
                    backslashIdx + 4
                } else {
                    out.append(next)
                    backslashIdx + 2
                }
            }
            'u' -> {
                val hex = if (backslashIdx + 5 < n) input.substring(backslashIdx + 2, backslashIdx + 6) else null
                val code = hex?.toIntOrNull(16)
                if (code != null) {
                    out.append(code.toChar())
                    backslashIdx + 6
                } else {
                    out.append(next)
                    backslashIdx + 2
                }
            }
            else -> { out.append(next); backslashIdx + 2 }
        }
    }

    private fun readDoubleQuoted(input: String, start: Int, out: StringBuilder): Int {
        var i = start
        val n = input.length
        while (i < n) {
            val dc = input[i]
            if (dc == '"') return i + 1
            if (dc == '\\' && i + 1 < n && input[i + 1] in setOf('"', '\\', '$', '`')) {
                out.append(input[i + 1])
                i += 2
            } else {
                out.append(dc)
                i += 1
            }
        }
        return i
    }
}
