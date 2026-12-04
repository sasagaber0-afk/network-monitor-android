package com.myapps.networkmonitor.core.vodafone

import com.myapps.networkmonitor.core.model.TelecomAccountMetadata
import com.myapps.networkmonitor.core.model.TelecomBalanceActivity
import com.myapps.networkmonitor.core.model.TelecomBucketCategory
import com.myapps.networkmonitor.core.model.TelecomCapturedRequest
import com.myapps.networkmonitor.core.model.TelecomMetricBucket
import com.myapps.networkmonitor.core.model.VodafoneOAuthSession
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.net.URLDecoder
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToLong

object VodafoneParsers {
    private val flexWordRegex = Regex("\\bflex(es)?\\b")
    private val arabicDigits = mapOf(
        '٠' to '0', '١' to '1', '٢' to '2', '٣' to '3', '٤' to '4',
        '٥' to '5', '٦' to '6', '٧' to '7', '٨' to '8', '٩' to '9',
        '۰' to '0', '۱' to '1', '۲' to '2', '۳' to '3', '۴' to '4',
        '۵' to '5', '۶' to '6', '۷' to '7', '۸' to '8', '۹' to '9',
        '٫' to '.', '٬' to ',',
    )

    fun normalizeArabicNumerals(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) sb.append(arabicDigits[ch] ?: ch)
        return sb.toString()
    }

    fun isVodafoneOnlyBucket(title: String, unit: String = ""): Boolean {
        val lower = title.trim().lowercase(Locale.US)
        val unitLower = unit.trim().lowercase(Locale.US)
        val allNetMarkers = listOf("كل الشبكات", "لجميع الشبكات", "all network", "all-net", "other network", "mared", "trio", "فليكس")
        if (allNetMarkers.any { lower.contains(it) } || flexWordRegex.containsMatchIn(lower)) return false
        val vfMarkers = listOf("onnet", "on-net", "on net", "فودافون", "vodafone", "010", "365 enhancements - voice")
        if (vfMarkers.any { lower.contains(it) }) return true
        return unitLower in setOf("min", "minutes", "دقيقة", "دقائق")
    }

    fun extractQuota(
        jsonString: String,
        jsonPath: String? = null,
        unit: IspValueUnit = IspValueUnit.AUTO,
        nowEpochSec: Long = Instant.now().epochSecond,
    ): IspSyncResult {
        val root = runCatching { Json.parseToJsonElement(jsonString) }.getOrNull()
        if (root !is JsonObject && root !is JsonArray) {
            throw IspQuotaSyncException.InvalidJsonResponse()
        }

        val leaves = mutableListOf<RawNumericLeaf>()
        collectNumericLeaves(root, "", 0, 8, 80, leaves)
        val candidates = leaves.map { leaf ->
            val effUnit = if (unit == IspValueUnit.AUTO) leaf.embeddedUnit ?: IspValueUnit.AUTO else unit
            JsonNumericCandidate(
                path = leaf.path,
                numericValue = leaf.value,
                embeddedUnit = leaf.embeddedUnit,
                previewBytes = effUnit.toBytes(leaf.value, leaf.path),
            )
        }

        jsonPath?.trim()?.takeIf { it.isNotEmpty() }?.let { explicit ->
            val exact = candidates.firstOrNull { it.path == explicit }
                ?: candidates.firstOrNull { it.path.endsWith(".$explicit") }
            if (exact != null) {
                return IspSyncResult(exact.previewBytes, findTotalCandidate(candidates, exact.previewBytes), exact.path, candidates, nowEpochSec)
            }
            val parsedVal = parseValueAtPath(root, explicit)
            if (parsedVal != null) {
                val eff = if (unit == IspValueUnit.AUTO) parsedVal.second ?: IspValueUnit.AUTO else unit
                val bytes = eff.toBytes(parsedVal.first, explicit)
                return IspSyncResult(bytes, findTotalCandidate(candidates, bytes), explicit, candidates, nowEpochSec)
            }
            throw IspQuotaSyncException.QuotaFieldNotFound(candidates)
        }

        var remPair = candidates.filter { scoreRemainingPath(it.path) > 0 }
            .maxByOrNull { scoreRemainingPath(it.path) }
            ?.let { it.previewBytes to it.path }

        val totalBytes = findTotalCandidate(candidates, remPair?.first ?: 0L)
        if (remPair == null && totalBytes != null) {
            val used = candidates.filter { scoreUsedPath(it.path) > 0 }.maxByOrNull { scoreUsedPath(it.path) }
            if (used != null && used.previewBytes <= totalBytes) {
                remPair = (totalBytes - used.previewBytes) to "${used.path} (computed remaining)"
            }
        }
        val finalRem = remPair ?: throw IspQuotaSyncException.QuotaFieldNotFound(candidates)
        return IspSyncResult(finalRem.first, totalBytes, finalRem.second, candidates, nowEpochSec)
    }

    fun extractQuotaFromVisibleText(rawText: String): Pair<Long, Long?>? {
        val compact = normalizeArabicNumerals(rawText).replace(",", "").replace(Regex("\\s+"), " ").trim()
        if (compact.isEmpty()) return null
        val re = Regex(
            "(?:remaining|remain|left|available|متبقي|باقي|رصيد)?\\s*(\\d+(?:\\.\\d+)?)\\s*(gb|gib|mb|mib|جيجا|ج\\.ب|غ\\.ب|ميجا|م\\.ب)\\s*(?:of|/|from|من(?:\\s*أصل)?\\s*(\\d+(?:\\.\\d+)?)\\s*(gb|gib|mb|mib|جيجا|ميجا)?)?",
            RegexOption.IGNORE_CASE,
        )
        val match = re.find(compact) ?: return null
        val remVal = match.groupValues[1].toDoubleOrNull() ?: return null
        val remBytes = convertDataValue(remVal, match.groupValues[2])
        val totVal = match.groupValues.getOrNull(3)?.toDoubleOrNull()
        val totUnit = match.groupValues.getOrNull(4)?.takeIf { it.isNotEmpty() } ?: match.groupValues[2]
        val totBytes = totVal?.let { convertDataValue(it, totUnit) }?.takeIf { it >= remBytes }
        return remBytes to totBytes
    }

    fun extractTelecomMetadata(jsonString: String, nowEpochSec: Long = Instant.now().epochSecond): TelecomAccountMetadata? {
        val root = runCatching { Json.parseToJsonElement(jsonString) }.getOrNull() ?: return null
        if (root !is JsonObject && root !is JsonArray) return null

        extractVodafoneDxlMetadata(root, nowEpochSec)?.let { return it }

        var meta = TelecomAccountMetadata()
        val dataBuckets = mutableListOf<RawDataBucket>()
        var voiceRemSum = 0.0
        var voiceTotalSum = 0.0
        var hasVoiceTotal = false
        var voiceCount = 0
        var isFlexVoice = false

        val giftTokens = setOf("gift", "gifts", "bonus", "bonuses", "promo", "promotion", "promotions", "reward", "rewards", "scratch", "wheel", "spin", "complimentary", "freebie")
        val giftArabic = listOf("هدية", "هديه", "هدايا", "بونص", "مكافأة", "مكافآت", "مجاني", "مجانية", "مجانا", "عجلة", "عرض")
        val pointsTokens = setOf("point", "points", "pts", "coin", "coins", "loyalty")
        val pointsArabic = listOf("نقطة", "نقاط", "كوينز")
        val dataTokens = setOf("gib", "gb", "mib", "mb", "kib", "kb", "byte", "bytes", "gprs", "internet", "mobiledata", "data")
        val voiceTokens = setOf("flex", "flexes", "minute", "minutes", "min", "mins", "voice", "call", "calls", "unit", "units", "sec", "second", "seconds")
        val smsTokens = setOf("sms", "textmessage")
        val moneyTokens = setOf("egp", "le", "mainbalance", "airtime", "monetary", "cash", "credit", "currency")
        val remKeys = setOf("remainedvalue", "remainingvalue", "remainedbalance", "remainingbalance", "remaining", "remain", "available", "freeamount", "leftvalue", "currentbalance", "balanceamount", "unusedvalue", "freeunitleft")
        val totKeys = setOf("totalvalue", "initialvalue", "maxvalue", "total", "allocatedvalue", "grantedvalue", "limit")

        fun walk(node: JsonElement, depth: Int, parentKey: String) {
            if (depth > 9) return
            if (node is JsonArray) {
                for (item in node) walk(item, depth + 1, parentKey)
                return
            }
            if (node !is JsonObject) return

            val validFor = node["validFor"] as? JsonObject
            val rawExpiry = nonEmptyStr(node, "expiryDate", "validTo", "renewalDate")
                ?: validFor?.let { nonEmptyStr(it, "endDateTime", "validTo") }
            val bucketExpiry = rawExpiry?.let(::cleanDatePrefix)

            if (meta.planName == null) {
                nonEmptyStr(node, "ratePlanName", "tariffName", "planName", "offerName", "packageName")
                    ?.takeIf { it.length in 2..60 && it.toDoubleOrNull() == null }
                    ?.let { meta = meta.copy(planName = it) }
            }
            if (meta.msisdn == null) {
                nonEmptyStr(node, "msisdn", "subscriberNumber", "mobileNumber", "serviceNumber")
                    ?.let { VodafoneShellAndCurl.normalizeValidMsisdn(it) }
                    ?.let { meta = meta.copy(msisdn = it) }
            }
            if (meta.renewalDateText == null) {
                nonEmptyStr(node, "renewalDate", "expiryDate", "expirationDate", "nextRenewalDate", "endDateTime", "validTo")
                    ?.let(::cleanDatePrefix)
                    ?.takeIf { it.isNotEmpty() && !it.contains('{') && !it.contains('}') }
                    ?.let { meta = meta.copy(renewalDateText = it) }
            }

            val remEntry = node.entries.firstNotNullOfOrNull { (k, v) ->
                if (k.lowercase(Locale.US) in remKeys) extractAmountAndUnit(v)?.let { k to it } else null
            }
            if (remEntry != null) {
                val (matchedRemKey, remPair) = remEntry
                val totPair = node.entries
                    .filter { it.key.lowercase(Locale.US) in totKeys }
                    .firstNotNullOfOrNull { extractAmountAndUnit(it.value) }

                val explicitUnit = nonEmptyStr(node, "unit", "units", "currency") ?: remPair.second.orEmpty()
                val title = nonEmptyStr(node, "name", "giftName", "offerName", "title", "bundleName", "bucketName", "label") ?: matchedRemKey
                val hints = listOfNotNull(
                    nonEmptyStr(node, "usageType", "usage_type", "bucketType", "type", "serviceType", "category"),
                    title,
                    nonEmptyStr(node, "description"),
                ).joinToString(" ")
                val combined = "$explicitUnit $hints $matchedRemKey"
                val combinedLower = combined.lowercase(Locale.US)
                val tokens = splitIdentifierTokens(combined).toSet()
                val contextLower = "$hints $title $parentKey".lowercase(Locale.US)
                val contextTokens = splitIdentifierTokens(contextLower).toSet()

                val isGift = optBool(node, "isGift") || optBool(node, "isBonus") || optBool(node, "isFree") ||
                    contextTokens.any { it in giftTokens } || giftArabic.any { contextLower.contains(it) }
                val isData = tokens.any { it in dataTokens } || listOf("جيجا", "ميجا", "غ.ب", "بايت").any { combinedLower.contains(it) }
                val isVoice = tokens.any { it in voiceTokens } || listOf("فليكس", "دقيق", "وحد").any { combinedLower.contains(it) }
                val isSec = tokens.any { it in setOf("sec", "second", "seconds") }
                val isSms = tokens.any { it in smsTokens } || listOf("رسالة", "رسائل").any { combinedLower.contains(it) }
                val isPoints = (tokens.any { it in pointsTokens } || pointsArabic.any { contextLower.contains(it) }) && !isData && !isVoice && !isSms
                val isMoney = (tokens.any { it in moneyTokens } || listOf("ج.م", "جنيه").any { combinedLower.contains(it) } ||
                    ("balance" in tokens && !isData && !isVoice && !isSms && !isPoints))

                when {
                    isGift -> {
                        val (valOut, totOut, uLabel) = formatGiftValues(remPair.first, totPair?.first, explicitUnit, combinedLower, isData, isVoice, isSec, isSms, isPoints, isMoney)
                        meta = meta.copy(gifts = meta.gifts + TelecomMetricBucket("gift_${meta.gifts.size}_$title", title, TelecomBucketCategory.GIFT, valOut, totOut, uLabel, bucketExpiry))
                    }
                    isPoints -> {
                        meta = meta.copy(dataBundles = meta.dataBundles + TelecomMetricBucket("pts_${meta.dataBundles.size}_$title", title, TelecomBucketCategory.POINTS, remPair.first, totPair?.first, "Pts", bucketExpiry))
                    }
                    isMoney && !isData && !isVoice && !isSms -> {
                        meta = meta.copy(balanceAmount = remPair.first, balanceCurrency = if (combinedLower.contains('ج')) "ج.م" else "EGP")
                    }
                    isVoice -> {
                        val div = if (isSec) 60.0 else 1.0
                        val remV = remPair.first / div
                        val totV = totPair?.first?.div(div)
                        val flexDetected = tokens.any { it in setOf("flex", "flexes", "unit", "units") } || combinedLower.contains("فليكس") || combinedLower.contains("وحد")
                        if (flexDetected) isFlexVoice = true
                        voiceRemSum += remV
                        if (totV != null) {
                            voiceTotalSum += totV
                            hasVoiceTotal = true
                        }
                        voiceCount++
                        meta = meta.copy(
                            dataBundles = meta.dataBundles + TelecomMetricBucket(
                                id = "voice_${meta.dataBundles.size}_$title",
                                title = title,
                                category = TelecomBucketCategory.VOICE,
                                remainingValue = remV,
                                totalValue = totV,
                                unitLabel = if (flexDetected) "Flex" else "Min",
                                expiryText = bucketExpiry,
                                isVodafoneOnly = isVodafoneOnlyBucket(title, explicitUnit),
                            )
                        )
                    }
                    isSms -> {
                        meta = meta.copy(
                            dataBundles = meta.dataBundles + TelecomMetricBucket("sms_${meta.dataBundles.size}_$title", title, TelecomBucketCategory.SMS, remPair.first, totPair?.first, "SMS", bucketExpiry)
                        )
                    }
                    isData -> {
                        val rBytes = convertDataValue(remPair.first, explicitUnit.ifEmpty { combinedLower })
                        val tBytes = totPair?.let { convertDataValue(it.first, (it.second ?: explicitUnit).ifEmpty { combinedLower }) }
                        if (rBytes >= 100_000L || (tBytes ?: 0L) >= 1_000_000L) {
                            dataBuckets += RawDataBucket(title, rBytes, tBytes, bucketExpiry)
                        }
                    }
                }
            }

            for ((k, child) in node.entries) {
                if (child is JsonObject || child is JsonArray) walk(child, depth + 1, k)
            }
        }

        walk(root, 0, "")
        if (voiceCount > 0) {
            meta = meta.copy(
                minutesRemaining = voiceRemSum,
                minutesTotal = if (hasVoiceTotal) voiceTotalSum else meta.minutesTotal,
                minutesUnitLabel = if (isFlexVoice) "Flex" else "Min",
            )
        }
        if (dataBuckets.isNotEmpty()) {
            val filtered = deduplicateAggregateBucket(dataBuckets)
            val sumRem = filtered.sumOf { it.remBytes }
            val allHaveTot = filtered.all { it.totBytes != null }
            val sumTot = if (allHaveTot) filtered.sumOf { it.totBytes ?: 0L } else null
            val bundles = filtered.mapIndexed { idx, b ->
                val useMb = b.remBytes < 1_000_000_000L && (b.totBytes ?: 0L) < 1_000_000_000L
                val div = if (useMb) 1_000_000.0 else 1_000_000_000.0
                TelecomMetricBucket(
                    id = "data_${idx}_${b.title}",
                    title = b.title,
                    category = TelecomBucketCategory.DATA,
                    remainingValue = b.remBytes / div,
                    totalValue = b.totBytes?.let { it / div },
                    unitLabel = if (useMb) "MB" else "GB",
                    expiryText = b.expiry,
                    remainingBytes = b.remBytes,
                    totalBytes = b.totBytes,
                )
            }
            meta = meta.copy(
                remainingDataBytes = sumRem,
                totalDataBytes = if (sumTot != null && sumTot >= sumRem) sumTot else meta.totalDataBytes,
                dataBundles = meta.dataBundles + bundles,
            )
        }
        return if (meta.hasAnyMetric()) meta else null
    }

    private fun extractVodafoneDxlMetadata(root: JsonElement, nowEpochSec: Long): TelecomAccountMetadata? {
        if (root !is JsonObject) return null
        val pathHint = (nonEmptyStr(root, "@type").orEmpty() + " " + nonEmptyStr(root, "href").orEmpty())
        var handled = false
        var meta = TelecomAccountMetadata()

        val buckets = (root["bucket"] as? JsonArray) ?: (root["usageConsumptionReport"] as? JsonArray)
        if (buckets != null || pathHint.contains("usageConsumption", ignoreCase = true)) {
            handled = true
            meta = parseDxlUsageBuckets(meta, buckets ?: JsonArray(emptyList()), nowEpochSec)
        }

        val balanceItems = (root["balanceDetails"] as? JsonArray)
            ?: (root["BalanceDetails"] as? JsonArray)
            ?: (root["bucketBalance"] as? JsonArray)
        if (balanceItems != null) {
            handled = true
            meta = parseDxlBalanceItems(meta, balanceItems)
        }

        val products = (root["product"] as? JsonArray)
            ?: if (pathHint.contains("productInventory", ignoreCase = true)) root["items"] as? JsonArray else null
        if (products != null) {
            handled = true
            meta = parseDxlProducts(meta, products)
        }

        val activities = (root["activities"] as? JsonArray) ?: (root["transactionHistory"] as? JsonArray)
        if (activities != null) {
            handled = true
            val list = activities.mapIndexedNotNull { idx, el ->
                val a = el as? JsonObject ?: return@mapIndexedNotNull null
                val title = nonEmptyStr(a, "title", "description", "type") ?: "Activity"
                val amount = optDouble(a, "amount") ?: 0.0
                val ts = nonEmptyStr(a, "date", "timestamp", "createdAt")
                TelecomBalanceActivity("act_$idx", title, amount, nonEmptyStr(a, "currency") ?: "ج.م", ts, nowEpochSec - idx)
            }
            meta = meta.copy(recentActivities = list)
        }

        return if (handled && meta.hasAnyMetric()) meta else null
    }

    private fun parseDxlUsageBuckets(
        initialMeta: TelecomAccountMetadata,
        arr: JsonArray,
        nowEpochSec: Long,
    ): TelecomAccountMetadata {
        var meta = initialMeta
        var dataRem = 0L
        var dataTot = 0L
        var hasDataTot = true
        var vfOnlyRem = 0.0
        var vfOnlyTot = 0.0
        var allNetRem = 0.0
        var allNetTot = 0.0
        val builtBundles = mutableListOf<TelecomMetricBucket>()

        arr.forEachIndexed { idx, el ->
            val b = el as? JsonObject ?: return@forEachIndexed
            val remObj = (b["remainingValue"] as? JsonObject) ?: (b["bucketCounter"] as? JsonObject)
            val remAmt = extractAmountAndUnit(remObj ?: b["remainingValue"]) ?: return@forEachIndexed
            val bName = nonEmptyStr(b, "name", "description", "usageType") ?: "Bundle"
            val totAmt = extractAmountAndUnit(b["initialValue"] ?: b["totalValue"])
            val unit = nonEmptyStr(remObj ?: b, "units", "unit") ?: remAmt.second.orEmpty()
            val usageType = nonEmptyStr(b, "usageType").orEmpty().lowercase(Locale.US)
            val validFor = b["validFor"] as? JsonObject
            val expiryRaw = nonEmptyStr(validFor, "endDateTime", "validTo") ?: nonEmptyStr(b, "expiryDate")
            val (dateTxt, remDays) = formatEpochOrDateString(expiryRaw, nowEpochSec)
            if (meta.renewalDateText == null && dateTxt != null) meta = meta.copy(renewalDateText = dateTxt)
            if (meta.remainingDays == null && remDays != null) meta = meta.copy(remainingDays = remDays)

            when {
                usageType.contains("data") || unit.lowercase(Locale.US) in setOf("mb", "gb", "mib", "gib", "bytes") || bName.contains("جيجا") || bName.contains("ميجا") -> {
                    val rBytes = convertDataValue(remAmt.first, unit)
                    val tBytes = totAmt?.let { convertDataValue(it.first, it.second ?: unit) }
                    dataRem += rBytes
                    if (tBytes != null) dataTot += tBytes else hasDataTot = false
                    val useMb = rBytes < 1_000_000_000L
                    val div = if (useMb) 1_000_000.0 else 1_000_000_000.0
                    builtBundles += TelecomMetricBucket("dxl_data_$idx", bName, TelecomBucketCategory.DATA, rBytes / div, tBytes?.let { it / div }, if (useMb) "MB" else "GB", dateTxt, rBytes, tBytes)
                }
                usageType.contains("sms") || unit.equals("sms", ignoreCase = true) -> {
                    builtBundles += TelecomMetricBucket("dxl_sms_$idx", bName, TelecomBucketCategory.SMS, remAmt.first, totAmt?.first, "SMS", dateTxt)
                }
                else -> {
                    val vfOnly = isVodafoneOnlyBucket(bName, unit)
                    if (vfOnly) {
                        vfOnlyRem += remAmt.first
                        vfOnlyTot += totAmt?.first ?: 0.0
                    } else {
                        allNetRem += remAmt.first
                        allNetTot += totAmt?.first ?: 0.0
                    }
                    val uLabel = if (bName.contains("فليكس") || flexWordRegex.containsMatchIn(bName.lowercase(Locale.US))) "Flex" else "Min"
                    builtBundles += TelecomMetricBucket("dxl_voice_$idx", bName, TelecomBucketCategory.VOICE, remAmt.first, totAmt?.first, uLabel, dateTxt, isVodafoneOnly = vfOnly)
                }
            }
        }
        val combinedVoice = vfOnlyRem + allNetRem
        val combinedTot = vfOnlyTot + allNetTot
        return meta.copy(
            remainingDataBytes = if (dataRem > 0L) dataRem else meta.remainingDataBytes,
            totalDataBytes = if (hasDataTot && dataTot >= dataRem && dataTot > 0L) dataTot else meta.totalDataBytes,
            minutesRemaining = if (combinedVoice > 0.0) combinedVoice else meta.minutesRemaining,
            minutesTotal = if (combinedTot > 0.0) combinedTot else meta.minutesTotal,
            vfOnlyMinutesRemaining = if (vfOnlyRem > 0.0) vfOnlyRem else meta.vfOnlyMinutesRemaining,
            vfOnlyMinutesTotal = if (vfOnlyTot > 0.0) vfOnlyTot else meta.vfOnlyMinutesTotal,
            allNetMinutesRemaining = if (allNetRem > 0.0) allNetRem else meta.allNetMinutesRemaining,
            allNetMinutesTotal = if (allNetTot > 0.0) allNetTot else meta.allNetMinutesTotal,
            dataBundles = meta.dataBundles + builtBundles,
        )
    }

    private fun parseDxlBalanceItems(initialMeta: TelecomAccountMetadata, arr: JsonArray): TelecomAccountMetadata {
        var meta = initialMeta
        arr.forEachIndexed { idx, el ->
            val obj = el as? JsonObject ?: return@forEachIndexed
            val amtObj = (obj["amount"] as? JsonObject) ?: (obj["balance"] as? JsonObject)
            val v = optDouble(amtObj, "amount") ?: optDouble(obj, "value") ?: return@forEachIndexed
            val balType = nonEmptyStr(obj, "balanceType", "name", "type") ?: "Main"
            val cur = nonEmptyStr(amtObj, "units", "currency") ?: "ج.م"
            meta = if (balType.contains("main", ignoreCase = true) || meta.balanceAmount == null) {
                meta.copy(balanceAmount = v, balanceCurrency = cur)
            } else {
                meta.copy(extraItems = meta.extraItems + TelecomMetricBucket("bal_$idx", balType, TelecomBucketCategory.OTHER, v, unitLabel = cur))
            }
        }
        return meta
    }

    private fun parseDxlProducts(initialMeta: TelecomAccountMetadata, products: JsonArray): TelecomAccountMetadata {
        var meta = initialMeta
        for (el in products) {
            val p = el as? JsonObject ?: continue
            val name = nonEmptyStr(p, "name", "description")
            if (name != null && meta.planName == null && (optBool(p, "isBundle") || nonEmptyStr(p, "status").equals("active", true))) {
                meta = meta.copy(planName = name)
            }
            nonEmptyStr(p, "msisdn", "publicIdentifier")?.let { VodafoneShellAndCurl.normalizeValidMsisdn(it) }?.let {
                meta = meta.copy(msisdn = it)
            }
        }
        return meta
    }

    fun extractTelecomMetadataFromVisibleText(rawText: String): TelecomAccountMetadata? {
        val compact = normalizeArabicNumerals(rawText).replace(",", "").replace(Regex("\\s+"), " ").trim()
        if (compact.isEmpty()) return null
        var meta = TelecomAccountMetadata()
        extractQuotaFromVisibleText(compact)?.let { (rem, tot) ->
            meta = meta.copy(remainingDataBytes = rem, totalDataBytes = tot)
        }
        val balRe = Regex("(?:الرصيد(?:\\s+الحالي|\\s+المتبقي)?|رصيدك|main\\s+balance|current\\s+balance|balance)\\s*[:\\-–]?\\s*(\\d+(?:\\.\\d+)?)\\s*(?:ج\\.م|جم|جنيه|egp|le)?", RegexOption.IGNORE_CASE)
        balRe.find(compact)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.takeIf { it in 0.0..99_999.0 }?.let { bal ->
            meta = meta.copy(balanceAmount = bal, balanceCurrency = if (compact.contains("ج.م") || compact.contains("جنيه")) "ج.م" else "EGP")
        }
        val voiceRe = Regex("(\\d+(?:\\.\\d+)?)\\s*(فليكسات|فليكس|وحدة|وحدات|دقيقة|دقائق|دقايق|flexes|flex|mins|minutes|min)(?:\\s*(?:من(?:\\s*أصل)?|/)\\s*(\\d+(?:\\.\\d+)?))?", RegexOption.IGNORE_CASE)
        voiceRe.find(compact)?.let { m ->
            val valD = m.groupValues[1].toDoubleOrNull()
            val unitStr = m.groupValues[2].lowercase(Locale.US)
            val totD = m.groupValues.getOrNull(3)?.toDoubleOrNull()
            if (valD != null) {
                val u = if (unitStr.contains("فليكس") || unitStr.contains("flex") || unitStr.contains("وحد")) "Flex" else "Min"
                meta = meta.copy(minutesRemaining = valD, minutesTotal = totD?.takeIf { it >= valD }, minutesUnitLabel = u)
            }
        }
        val daysRe = Regex("(?:يتجدد خلال|تتجدد خلال|باقي على التجديد|باقي|متبقي|renews in|expires in)\\s*(\\d{1,3})\\s*(?:يوم|أيام|ايام|days|day)", RegexOption.IGNORE_CASE)
        daysRe.find(compact)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it in 0..365 }?.let { d ->
            meta = meta.copy(remainingDays = d)
        }
        return if (meta.hasAnyMetric()) meta else null
    }

    private class HarImportAccumulator(val nowEpochSec: Long) {
        var bestOAuth: VodafoneOAuthSession? = null
        var bestRank: Int = -1
        var richestCookie: String = ""
        var discoveredMsisdn: String? = null
        var catalogMeta = TelecomAccountMetadata()
        var liveMeta = TelecomAccountMetadata()
        val requestMap = linkedMapOf<String, Triple<TelecomCapturedRequest, Boolean, String>>()

        fun clientRank(cid: String): Int = when (cid.lowercase(Locale.US)) {
            "website" -> 3
            "mini-apps" -> 2
            "vodafone-otp" -> 1
            else -> 0
        }
    }

    fun importVodafoneHar(harData: ByteArray, nowEpochSec: Long = Instant.now().epochSecond): VodafoneHarImportResult {
        val root = runCatching { Json.parseToJsonElement(String(harData, Charsets.UTF_8)) as? JsonObject }.getOrNull()
            ?: throw IspQuotaSyncException.InvalidJsonResponse()
        val entries = (root["log"] as? JsonObject)?.get("entries") as? JsonArray
            ?: throw IspQuotaSyncException.InvalidJsonResponse()

        val acc = HarImportAccumulator(nowEpochSec)
        entries.forEach { el ->
            (el as? JsonObject)?.let { processHarEntry(it, acc) }
        }

        val finalOAuth = acc.bestOAuth?.let {
            it.copy(
                cookiesHeader = acc.richestCookie.ifEmpty { it.cookiesHeader },
                msisdn = it.msisdn ?: acc.discoveredMsisdn,
            )
        }
        val capturedReqs = acc.requestMap.values.map { it.first }.sortedBy { it.endpointKey }
        val combined = acc.catalogMeta.mergeWith(acc.liveMeta).copy(
            capturedRequests = capturedReqs,
            msisdn = acc.liveMeta.msisdn ?: acc.catalogMeta.msisdn ?: acc.discoveredMsisdn,
        ).sanitized()
        return VodafoneHarImportResult(finalOAuth, capturedReqs, combined, acc.discoveredMsisdn, capturedReqs.size)
    }

    private fun processHarEntry(entry: JsonObject, acc: HarImportAccumulator) {
        val req = entry["request"] as? JsonObject ?: return
        val res = entry["response"] as? JsonObject ?: return
        val urlStr = nonEmptyStr(req, "url") ?: return
        val lowerUrl = urlStr.lowercase(Locale.US)
        if (!lowerUrl.contains("vodafone.com.eg")) return

        val method = (nonEmptyStr(req, "method") ?: "GET").uppercase(Locale.US)
        val status = (res["status"] as? JsonPrimitive)?.longOrNull?.toInt() ?: 0
        val contentText = (res["content"] as? JsonObject)?.let { nonEmptyStr(it, "text") }.orEmpty()
        val headersMap = linkedMapOf<String, String>()
        (req["headers"] as? JsonArray)?.forEach { hEl ->
            val h = hEl as? JsonObject ?: return@forEach
            val name = nonEmptyStr(h, "name").orEmpty()
            val value = nonEmptyStr(h, "value").orEmpty()
            if (name.isNotEmpty() && !name.startsWith(':')) headersMap[name] = value
        }

        headersMap.entries.firstOrNull { it.key.equals("cookie", true) }?.value?.let { ck ->
            if (lowerUrl.contains("/services/dxl/") && ck.length > acc.richestCookie.length) acc.richestCookie = ck
        }
        if (acc.discoveredMsisdn == null) {
            acc.discoveredMsisdn = headersMap.entries.firstOrNull { it.key.equals("msisdn", true) }?.value
                ?.let { VodafoneShellAndCurl.normalizeValidMsisdn(it) }
        }

        if (status == 200 && method == "POST" && lowerUrl.contains("/protocol/openid-connect/token") && contentText.isNotEmpty()) {
            val tokJson = runCatching { Json.parseToJsonElement(contentText) as? JsonObject }.getOrNull() ?: return
            val accessTok = nonEmptyStr(tokJson, "access_token") ?: return
            val refreshTok = nonEmptyStr(tokJson, "refresh_token").orEmpty()
            val postText = (req["postData"] as? JsonObject)?.let { nonEmptyStr(it, "text") }.orEmpty()
            val cid = parseUrlEncodedParams(postText)["client_id"] ?: "website"
            val rank = acc.clientRank(cid)
            val jwtMsisdn = extractMsisdnFromJwt(accessTok)
            if (acc.discoveredMsisdn == null) acc.discoveredMsisdn = jwtMsisdn
            if (rank >= acc.bestRank) {
                acc.bestRank = rank
                acc.bestOAuth = VodafoneOAuthSession(
                    tokenEndpoint = urlStr,
                    clientId = cid,
                    accessToken = accessTok,
                    refreshToken = refreshTok,
                    expiresAtEpochSec = jwtExpiryEpochSec(accessTok),
                    refreshExpiresAtEpochSec = refreshTok.takeIf { it.isNotEmpty() }?.let(::jwtExpiryEpochSec),
                    cookiesHeader = acc.richestCookie,
                    msisdn = acc.discoveredMsisdn ?: jwtMsisdn,
                )
            }
        } else if (status == 200 && method == "GET" && lowerUrl.contains("/services/dxl/") && contentText.isNotEmpty()) {
            val isCatalog = lowerUrl.contains("eligibleproductoffering")
            extractTelecomMetadata(contentText, acc.nowEpochSec)?.let { parsed ->
                if (isCatalog) acc.catalogMeta = acc.catalogMeta.mergeWith(parsed) else acc.liveMeta = acc.liveMeta.mergeWith(parsed)
            }
            if (!isCatalog && VodafoneShellAndCurl.isValidVodafoneApiEndpoint(urlStr)) {
                val endpointKey = VodafoneShellAndCurl.canonicalVodafoneEndpointKey(urlStr)
                val isPreferred = !lowerUrl.contains("until=") || lowerUrl.contains("until=&")
                val keepKeys = setOf("accept", "accept-language", "authorization", "clientid", "content-type", "cookie", "msisdn", "referer", "user-agent", "origin")
                val cleaned = headersMap.filterKeys { it.lowercase(Locale.US) in keepKeys }.toMutableMap()
                if (cleaned.keys.none { it.equals("user-agent", true) }) {
                    cleaned["User-Agent"] = VodafoneShellAndCurl.DEFAULT_BROWSER_UA
                }
                val cap = TelecomCapturedRequest(endpointKey, VodafoneShellAndCurl.buildCurlCommand(urlStr, "GET", cleaned, null), acc.nowEpochSec)
                val started = nonEmptyStr(entry, "startedDateTime").orEmpty()
                val existing = acc.requestMap[endpointKey]
                if (existing == null || (!existing.second && isPreferred) || (existing.second == isPreferred && started >= existing.third)) {
                    acc.requestMap[endpointKey] = Triple(cap, isPreferred, started)
                }
            }
        }
    }

    fun decodeJwtPayload(token: String): JsonObject? {
        val bare = token.removePrefix("Bearer ").trim()
        val parts = bare.split('.')
        if (parts.size < 2) return null
        val b64 = parts[1].replace('-', '+').replace('_', '/')
        val padded = b64 + "=".repeat((4 - b64.length % 4) % 4)
        return runCatching {
            val bytes = Base64.getDecoder().decode(padded)
            Json.parseToJsonElement(String(bytes, Charsets.UTF_8)) as? JsonObject
        }.getOrNull()
    }

    fun jwtExpiryEpochSec(token: String): Long? =
        (decodeJwtPayload(token)?.get("exp") as? JsonPrimitive)?.longOrNull?.takeIf { it > 0L }

    fun extractMsisdnFromJwt(token: String): String? {
        val p = decodeJwtPayload(token) ?: return null
        val userInfo = p["userInfo"] as? JsonObject
        val raw = listOfNotNull(
            nonEmptyStr(p, "preferred_username", "msisdn"),
            userInfo?.let { nonEmptyStr(it, "msisdn", "subscriberNumber") },
        )
        return raw.firstNotNullOfOrNull { VodafoneShellAndCurl.normalizeValidMsisdn(it) }
    }

    fun parseUrlEncodedParams(body: String): Map<String, String> =
        body.split('&').mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx <= 0) null
            else {
                val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                k to v
            }
        }.toMap()

    // MARK: - Internal Helpers

    private data class RawNumericLeaf(val path: String, val value: Double, val embeddedUnit: IspValueUnit?)
    private data class RawDataBucket(val title: String, val remBytes: Long, val totBytes: Long?, val expiry: String?)

    private fun collectNumericLeaves(
        node: JsonElement?,
        path: String,
        depth: Int,
        maxDepth: Int,
        maxLeaves: Int,
        out: MutableList<RawNumericLeaf>,
    ) {
        if (node == null || depth > maxDepth || out.size >= maxLeaves) return
        when (node) {
            is JsonObject -> {
                for ((k, child) in node.entries) {
                    if (out.size >= maxLeaves) break
                    val p = if (path.isEmpty()) k else "$path.$k"
                    parseNumericLeaf(child)?.let { (v, u) -> out += RawNumericLeaf(p, v, u) }
                    if (child is JsonObject || child is JsonArray) collectNumericLeaves(child, p, depth + 1, maxDepth, maxLeaves, out)
                }
            }
            is JsonArray -> {
                for (i in 0 until minOf(node.size, 16)) {
                    if (out.size >= maxLeaves) break
                    val child = node[i]
                    val p = "$path[$i]"
                    parseNumericLeaf(child)?.let { (v, u) -> out += RawNumericLeaf(p, v, u) }
                    if (child is JsonObject || child is JsonArray) collectNumericLeaves(child, p, depth + 1, maxDepth, maxLeaves, out)
                }
            }
            else -> Unit
        }
    }

    private fun parseNumericLeaf(value: JsonElement?): Pair<Double, IspValueUnit?>? {
        val prim = value as? JsonPrimitive ?: return null
        if (prim.booleanOrNull != null || prim is JsonNull) return null
        if (!prim.isString) {
            return prim.doubleOrNull?.takeIf { it.isFinite() && it >= 0.0 }?.to(null)
        }
        val clean = normalizeArabicNumerals(prim.content).trim().replace(",", "")
        val direct = clean.toDoubleOrNull()
        if (direct != null && direct.isFinite() && direct >= 0.0) return direct to null
        val re = Regex("^(\\d+(?:\\.\\d+)?)\\s*(gib|gb|mib|mb|kb|bytes|b)$", RegexOption.IGNORE_CASE)
        val m = re.matchEntire(clean) ?: return null
        val d = m.groupValues.getOrNull(1)?.toDoubleOrNull() ?: return null
        val u = when (m.groupValues[2].lowercase(Locale.US)) {
            "gib" -> IspValueUnit.GIB
            "gb" -> IspValueUnit.GB
            "mib", "mb" -> IspValueUnit.MB
            "kb" -> IspValueUnit.KB
            else -> IspValueUnit.BYTES
        }
        return d to u
    }

    private fun parseValueAtPath(root: JsonElement, path: String): Pair<Double, IspValueUnit?>? {
        var cur: JsonElement? = root
        for (part in path.split('.')) {
            val name = part.substringBefore('[')
            if (cur is JsonObject && name.isNotEmpty()) cur = cur[name]
            val bracketIdx = part.substringAfter('[', "").substringBefore(']', "").toIntOrNull()
            if (bracketIdx != null && cur is JsonArray) cur = cur.getOrNull(bracketIdx)
        }
        return parseNumericLeaf(cur)
    }

    private fun scoreRemainingPath(path: String): Int {
        val low = path.lowercase(Locale.US)
        if (listOf("used", "consumed", "spent").any { low.contains(it) }) return -50
        var s = 0
        if (low.contains("remain")) s += 40
        if (low.contains("avail") || low.contains("left") || low.contains("unused")) s += 30
        if (low.contains("data") || low.contains("quota") || low.contains("internet") || low.contains("gb") || low.contains("mb")) s += 20
        return s
    }

    private fun scoreUsedPath(path: String): Int {
        val low = path.lowercase(Locale.US)
        var s = 0
        if (low.contains("used") || low.contains("consumed") || low.contains("spent")) s += 35
        if (low.contains("data") || low.contains("quota")) s += 15
        return s
    }

    private fun findTotalCandidate(candidates: List<JsonNumericCandidate>, remainingBytes: Long): Long? =
        candidates.filter { p ->
            val low = p.path.lowercase(Locale.US)
            listOf("total", "limit", "max", "initial", "granted", "allocated").any { low.contains(it) } && p.previewBytes >= remainingBytes
        }.maxByOrNull { it.previewBytes }?.previewBytes

    private fun nonEmptyStr(obj: JsonObject?, vararg keys: String): String? {
        obj ?: return null
        return keys.firstNotNullOfOrNull { k ->
            val prim = obj[k] as? JsonPrimitive ?: return@firstNotNullOfOrNull null
            val s = prim.contentOrNull?.trim() ?: return@firstNotNullOfOrNull null
            if (s.isNotEmpty() && !s.equals("null", ignoreCase = true)) s else null
        }
    }

    private fun optDouble(obj: JsonObject?, key: String): Double? =
        (obj?.get(key) as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() }

    private fun optBool(obj: JsonObject?, key: String): Boolean =
        (obj?.get(key) as? JsonPrimitive)?.booleanOrNull == true

    private fun extractAmountAndUnit(value: JsonElement?): Pair<Double, String?>? {
        parseNumericLeaf(value)?.let { return it.first to it.second?.wireValue }
        if (value is JsonObject) {
            val n = listOf("amount", "value", "val", "count", "quantity").firstNotNullOfOrNull { k ->
                parseNumericLeaf(value[k])?.first
            } ?: return null
            val u = nonEmptyStr(value, "units", "unit", "currency")
            return n to u
        }
        return null
    }

    private fun convertDataValue(value: Double, hint: String): Long {
        val low = hint.lowercase(Locale.US)
        return when {
            low.contains("gib") -> IspValueUnit.GIB.toBytes(value)
            low.contains("gb") || low.contains("giga") || low.contains("جيجا") || low.contains("غ.ب") || low.contains("ج.ب") -> IspValueUnit.GB.toBytes(value)
            low.contains("mib") || low.contains("mb") || low.contains("mega") || low.contains("ميجا") || low.contains("م.ب") -> IspValueUnit.MB.toBytes(value)
            low.contains("kib") || low.contains("kb") || low.contains("kilo") -> IspValueUnit.KB.toBytes(value)
            low.contains("byte") -> IspValueUnit.BYTES.toBytes(value)
            else -> IspValueUnit.AUTO.toBytes(value, hint)
        }
    }

    private fun splitIdentifierTokens(text: String): List<String> {
        val tokens = mutableListOf<String>()
        val cur = StringBuilder()
        var prevLowerOrDigit = false
        for (ch in text) {
            if (ch.isLetterOrDigit()) {
                if (ch.isUpperCase() && prevLowerOrDigit && cur.isNotEmpty()) {
                    tokens += cur.toString().lowercase(Locale.US)
                    cur.setLength(0)
                }
                cur.append(ch)
                prevLowerOrDigit = ch.isLowerCase() || ch.isDigit()
            } else {
                if (cur.isNotEmpty()) {
                    tokens += cur.toString().lowercase(Locale.US)
                    cur.setLength(0)
                }
                prevLowerOrDigit = false
            }
        }
        if (cur.isNotEmpty()) tokens += cur.toString().lowercase(Locale.US)
        return tokens
    }

    private fun cleanDatePrefix(raw: String): String {
        val t = raw.trim()
        return if (t.length >= 10 && 'T' in t) t.substringBefore('T') else t.take(24)
    }

    private fun formatEpochOrDateString(raw: String?, nowEpochSec: Long): Pair<String?, Int?> {
        raw ?: return null to null
        val epochSec = raw.trim().toDoubleOrNull()?.let { d -> if (d > 10_000_000_000.0) (d / 1000.0).roundToLong() else d.roundToLong() }
        if (epochSec == null) {
            val clean = cleanDatePrefix(raw)
            return clean.ifEmpty { null } to null
        }
        val dateStr = DateTimeFormatter.ISO_LOCAL_DATE.withZone(ZoneOffset.UTC).format(Instant.ofEpochSecond(epochSec))
        val diffDays = ceil((epochSec - nowEpochSec) / 86_400.0)
        val validDays = if (diffDays.isFinite() && diffDays > 0.0 && diffDays <= 365.0) diffDays.toInt() else null
        return dateStr to validDays
    }

    private fun formatGiftValues(
        rem: Double,
        tot: Double?,
        explicitUnit: String,
        combinedLower: String,
        isData: Boolean,
        isVoice: Boolean,
        isSec: Boolean,
        isSms: Boolean,
        isPoints: Boolean,
        isMoney: Boolean,
    ): Triple<Double, Double?, String> = when {
        isData -> {
            val rBytes = convertDataValue(rem, explicitUnit.ifEmpty { combinedLower })
            val tBytes = tot?.let { convertDataValue(it, explicitUnit.ifEmpty { combinedLower }) }
            val useMb = rBytes < 1_000_000_000L && (tBytes ?: 0L) < 1_000_000_000L
            val div = if (useMb) 1_000_000.0 else 1_000_000_000.0
            Triple(rBytes / div, tBytes?.let { it / div }, if (useMb) "MB" else "GB")
        }
        isVoice -> {
            val div = if (isSec) 60.0 else 1.0
            val flex = combinedLower.contains("flex") || combinedLower.contains("فليكس") || combinedLower.contains("وحد")
            Triple(rem / div, tot?.div(div), if (flex) "Flex" else "Min")
        }
        isSms -> Triple(rem, tot, "SMS")
        isPoints -> Triple(rem, tot, "Pts")
        isMoney -> Triple(rem, tot, if (combinedLower.contains('ج')) "ج.م" else "EGP")
        else -> Triple(rem, tot, explicitUnit.ifEmpty { "هدية" })
    }

    private fun deduplicateAggregateBucket(raw: List<RawDataBucket>): List<RawDataBucket> {
        if (raw.size < 3) return raw
        val sorted = raw.sortedByDescending { it.remBytes }
        val restSum = sorted.drop(1).sumOf { it.remBytes }
        val diff = abs(sorted[0].remBytes - restSum)
        return if (restSum > 0L && diff <= (restSum / 100L + 1_000_000L)) sorted.drop(1) else raw
    }
}
