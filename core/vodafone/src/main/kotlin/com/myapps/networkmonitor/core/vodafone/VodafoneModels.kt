package com.myapps.networkmonitor.core.vodafone

import com.myapps.networkmonitor.core.model.TelecomAccountMetadata
import com.myapps.networkmonitor.core.model.TelecomBalanceActivity
import com.myapps.networkmonitor.core.model.TelecomBucketCategory
import com.myapps.networkmonitor.core.model.TelecomCapturedRequest
import com.myapps.networkmonitor.core.model.TelecomMetricBucket
import com.myapps.networkmonitor.core.model.VodafoneOAuthSession
import java.util.Locale
import kotlin.math.roundToLong

enum class IspValueUnit(val wireValue: String, val label: String) {
    AUTO("auto", "Auto-Detect"),
    GB("GB", "GB (1000^3)"),
    GIB("GiB", "GiB (1024^3)"),
    MB("MB", "MB"),
    KB("KB", "KB"),
    BYTES("Bytes", "Bytes"),
    ;

    fun toBytes(value: Double, keyHint: String = ""): Long {
        if (!value.isFinite() || value < 0.0) return 0L
        return when (this) {
            GB -> safeClampedBytes(value * 1_000_000_000.0)
            GIB -> safeClampedBytes(value * 1_073_741_824.0)
            MB -> safeClampedBytes(value * 1_000_000.0)
            KB -> safeClampedBytes(value * 1_000.0)
            BYTES -> safeClampedBytes(value)
            AUTO -> autoToBytes(value, keyHint.lowercase(Locale.US))
        }
    }

    companion object {
        private const val MAX_SAFE_BYTES = 100_000_000_000_000_000.0

        fun safeClampedBytes(raw: Double): Long {
            if (!raw.isFinite() || raw <= 0.0) return 0L
            val rounded = Math.rint(raw)
            return if (rounded >= MAX_SAFE_BYTES) 0L else rounded.roundToLong()
        }

        private fun autoToBytes(value: Double, lowerHint: String): Long {
            val multiplier = when {
                lowerHint.contains("gib") -> 1_073_741_824.0
                lowerHint.contains("gb") || lowerHint.contains("giga") -> 1_000_000_000.0
                lowerHint.contains("mib") -> 1_048_576.0
                lowerHint.contains("mb") || lowerHint.contains("mega") -> 1_000_000.0
                lowerHint.contains("kb") || lowerHint.contains("kilo") -> 1_000.0
                lowerHint.contains("byte") -> 1.0
                value < 2_000.0 -> 1_000_000_000.0
                value < 1_000_000.0 -> 1_000_000.0
                else -> 1.0
            }
            return safeClampedBytes(value * multiplier)
        }
    }
}

data class ParsedHttpRequest(
    val url: String,
    val method: String,
    val headers: Map<String, String>,
    val body: ByteArray?,
)

data class JsonNumericCandidate(
    val path: String,
    val numericValue: Double,
    val embeddedUnit: IspValueUnit?,
    val previewBytes: Long,
)

data class IspSyncResult(
    val remainingBytes: Long,
    val detectedTotalQuotaBytes: Long?,
    val matchedPath: String,
    val candidates: List<JsonNumericCandidate>,
    val fetchedAtEpochSec: Long,
)

data class VodafoneSyncOutcome(
    val metadata: TelecomAccountMetadata,
    val succeededRequestCount: Int,
    val totalRequestCount: Int,
    val authFailureCount: Int,
    val lastErrorMessage: String?,
    val syncedAtEpochSec: Long,
    val updatedOAuthSession: VodafoneOAuthSession? = null,
)

data class VodafoneHarImportResult(
    val oauthSession: VodafoneOAuthSession?,
    val capturedRequests: List<TelecomCapturedRequest>,
    val parsedMetadata: TelecomAccountMetadata,
    val msisdn: String?,
    val importedEndpointCount: Int,
)

sealed class IspQuotaSyncException(message: String) : Exception(message) {
    class EmptyRequest : IspQuotaSyncException("Please paste an API URL or cURL command first.")
    class InvalidUrl : IspQuotaSyncException("Could not find a valid HTTP/HTTPS URL.")
    class UnsupportedScheme(scheme: String) : IspQuotaSyncException("Unsupported URL scheme: $scheme")
    class HttpError(val statusCode: Int, message: String) : IspQuotaSyncException(message)
    class InvalidJsonResponse : IspQuotaSyncException("ISP endpoint did not return a valid JSON object or array.")
    class QuotaFieldNotFound(val candidates: List<JsonNumericCandidate>) :
        IspQuotaSyncException("Could not auto-detect remaining quota field in JSON.")
}

private val KNOWN_CMS_FAKES = setOf(
    "GiftCelebration", "Watchit", "Watch it", "Shahid", "Anghami", "Disney+",
    "تأكيد", "مع {plan}", "رقم الهاتف", "valid for {hours} hours",
)

fun TelecomAccountMetadata.hasAnyMetric(): Boolean =
    remainingDataBytes != null ||
        minutesRemaining != null ||
        vfOnlyMinutesRemaining != null ||
        allNetMinutesRemaining != null ||
        balanceAmount != null ||
        planName != null ||
        gifts.isNotEmpty() ||
        dataBundles.isNotEmpty() ||
        extraItems.isNotEmpty() ||
        recentActivities.isNotEmpty()

fun TelecomAccountMetadata.mergeWith(newer: TelecomAccountMetadata): TelecomAccountMetadata {
    val mergedUnit = if (newer.minutesUnitLabel.isNotEmpty() && (newer.minutesRemaining != null || newer.minutesUnitLabel == "Flex")) {
        newer.minutesUnitLabel
    } else {
        minutesUnitLabel
    }
    val mergedCurrency = if (newer.balanceCurrency.isNotEmpty() && newer.balanceAmount != null) {
        newer.balanceCurrency
    } else {
        balanceCurrency
    }
    val mergedBundles = mergeBuckets(dataBundles, newer.dataBundles, 32)
    val mergedGifts = mergeBuckets(gifts, newer.gifts, 24)
    val mergedExtras = mergeBuckets(extraItems, newer.extraItems, 32)
    val mergedActivities = mergeActivities(recentActivities, newer.recentActivities, 15)
    val mergedReqs = mergeCapturedRequests(capturedRequests, newer.capturedRequests, 20)

    return copy(
        msisdn = newer.msisdn?.takeIf { it.isNotEmpty() } ?: msisdn,
        planName = newer.planName?.takeIf { it.isNotEmpty() } ?: planName,
        balanceAmount = newer.balanceAmount ?: balanceAmount,
        balanceCurrency = mergedCurrency,
        remainingDataBytes = newer.remainingDataBytes ?: remainingDataBytes,
        totalDataBytes = newer.totalDataBytes ?: totalDataBytes,
        minutesRemaining = newer.minutesRemaining ?: minutesRemaining,
        minutesTotal = newer.minutesTotal ?: minutesTotal,
        minutesUnitLabel = mergedUnit,
        vfOnlyMinutesRemaining = newer.vfOnlyMinutesRemaining ?: vfOnlyMinutesRemaining,
        vfOnlyMinutesTotal = newer.vfOnlyMinutesTotal ?: vfOnlyMinutesTotal,
        allNetMinutesRemaining = newer.allNetMinutesRemaining ?: allNetMinutesRemaining,
        allNetMinutesTotal = newer.allNetMinutesTotal ?: allNetMinutesTotal,
        renewalDateText = newer.renewalDateText?.takeIf { it.isNotEmpty() } ?: renewalDateText,
        remainingDays = newer.remainingDays ?: remainingDays,
        dataBundles = mergedBundles,
        gifts = mergedGifts,
        extraItems = mergedExtras,
        recentActivities = mergedActivities,
        capturedRequests = mergedReqs,
    )
}

fun TelecomAccountMetadata.sanitized(): TelecomAccountMetadata {
    val validMsisdn = VodafoneShellAndCurl.normalizeValidMsisdn(msisdn)
    val validPlan = planName?.takeUnless { it.contains('{') || it.contains('}') }
    val validRenewal = renewalDateText?.takeUnless { it.contains('{') || it.contains('}') }
    val cleanGifts = gifts.filter { g ->
        !g.title.contains('{') && !g.title.contains('}') &&
            !g.unitLabel.contains('{') && !g.unitLabel.contains('}') &&
            !(g.remainingValue <= 0.0 && g.totalValue == null && g.expiryText == null)
    }
    val cleanExtras = extraItems.filter { e ->
        !e.title.contains('{') && !e.title.contains('}') &&
            !e.unitLabel.contains('{') && !e.unitLabel.contains('}') &&
            e.title !in KNOWN_CMS_FAKES
    }
    val cleanReqs = capturedRequests.filter { cap ->
        val raw = cap.curlCommand.trim()
        val urlCandidate = if (raw.lowercase(Locale.US).startsWith("curl ")) {
            VodafoneShellAndCurl.tokenizeShell(raw).firstOrNull { it.startsWith("http") }
                ?: runCatching { VodafoneShellAndCurl.parseCurlOrUrl(raw).url }.getOrNull()
                ?: ""
        } else {
            raw
        }
        VodafoneShellAndCurl.isValidVodafoneApiEndpoint(urlCandidate)
    }
    return copy(
        msisdn = validMsisdn,
        planName = validPlan,
        renewalDateText = validRenewal,
        gifts = cleanGifts,
        extraItems = cleanExtras,
        capturedRequests = cleanReqs,
    )
}

fun TelecomAccountMetadata.smsRemainingCount(): Int? {
    val sms = dataBundles.filter { it.category == TelecomBucketCategory.SMS }
    return if (sms.isEmpty()) null else sms.sumOf { it.remainingValue.roundToLong().toInt() }
}

fun TelecomAccountMetadata.pointsBalanceValue(): Double? =
    dataBundles.firstOrNull { it.category == TelecomBucketCategory.POINTS }?.remainingValue

private fun mergeBuckets(
    current: List<TelecomMetricBucket>,
    incoming: List<TelecomMetricBucket>,
    limit: Int,
): List<TelecomMetricBucket> {
    val map = LinkedHashMap<String, TelecomMetricBucket>()
    for (item in current) map[item.id] = item
    for (item in incoming) map[item.id] = item
    return map.values.take(limit)
}

private fun mergeActivities(
    current: List<TelecomBalanceActivity>,
    incoming: List<TelecomBalanceActivity>,
    limit: Int,
): List<TelecomBalanceActivity> {
    val map = LinkedHashMap<String, TelecomBalanceActivity>()
    for (item in current) map[item.id] = item
    for (item in incoming) map[item.id] = item
    return map.values.sortedByDescending { it.epochSec ?: 0L }.take(limit)
}

private fun mergeCapturedRequests(
    current: List<TelecomCapturedRequest>,
    incoming: List<TelecomCapturedRequest>,
    limit: Int,
): List<TelecomCapturedRequest> {
    val map = LinkedHashMap<String, TelecomCapturedRequest>()
    for (item in current) map[item.endpointKey] = item
    for (item in incoming) map[item.endpointKey] = item
    return map.values.sortedByDescending { it.capturedAtEpochSec }.take(limit)
}
