package com.myapps.networkmonitor.core.model

import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.floor
import kotlin.math.roundToLong

@Serializable
enum class TelecomBucketCategory { DATA, VOICE, SMS, POINTS, GIFT, SERVICE_FLAG, OTHER }

@Serializable
data class TelecomMetricBucket(
    val id: String,
    val title: String,
    val category: TelecomBucketCategory = TelecomBucketCategory.DATA,
    val remainingValue: Double,
    val totalValue: Double? = null,
    val unitLabel: String,
    val expiryText: String? = null,
    val remainingBytes: Long? = null,
    val totalBytes: Long? = null,
    val isVodafoneOnly: Boolean = false,
)

@Serializable
data class TelecomBalanceActivity(
    val id: String,
    val title: String,
    val amount: Double,
    val currency: String = "EGP",
    val timestampText: String? = null,
    val epochSec: Long? = null,
)

@Serializable
data class TelecomCapturedRequest(
    val endpointKey: String,
    val curlCommand: String,
    val capturedAtEpochSec: Long,
)

@Serializable
data class VodafoneOAuthSession(
    val tokenEndpoint: String = "https://web.vodafone.com.eg/auth/realms/vf-realm/protocol/openid-connect/token",
    val clientId: String = "website",
    val accessToken: String = "",
    val refreshToken: String = "",
    val expiresAtEpochSec: Long? = null,
    val refreshExpiresAtEpochSec: Long? = null,
    val cookiesHeader: String = "",
    val msisdn: String? = null,
)

@Serializable
data class TelecomAccountMetadata(
    val providerName: String = "Ana Vodafone",
    val msisdn: String? = null,
    val planName: String? = null,
    val balanceAmount: Double? = null,
    val balanceCurrency: String = "EGP",
    val remainingDataBytes: Long? = null,
    val totalDataBytes: Long? = null,
    val minutesRemaining: Double? = null,
    val minutesTotal: Double? = null,
    val minutesUnitLabel: String = "وحدة",
    val vfOnlyMinutesRemaining: Double? = null,
    val vfOnlyMinutesTotal: Double? = null,
    val allNetMinutesRemaining: Double? = null,
    val allNetMinutesTotal: Double? = null,
    val renewalDateText: String? = null,
    val remainingDays: Int? = null,
    val dataBundles: List<TelecomMetricBucket> = emptyList(),
    val gifts: List<TelecomMetricBucket> = emptyList(),
    val extraItems: List<TelecomMetricBucket> = emptyList(),
    val recentActivities: List<TelecomBalanceActivity> = emptyList(),
    val capturedRequests: List<TelecomCapturedRequest> = emptyList(),
)

@Serializable
enum class VodafoneGatewayMode(val wireValue: String, val arabicLabel: String, val workerModeValue: String) {
    BYPASS("bypass", "مباشر (إيقاف)", "monitor"),
    MONITOR("monitor", "مراقبة", "monitor"),
    DATA_SAVER("dataSaver", "توفير", "saver"),
    KILL_SWITCH("killSwitch", "قطع النت", "killswitch"),
}

@Serializable
data class VodafoneGuardConfig(
    val alertsEnabled: Boolean = true,
    val dataWarningMB: Int = 100,
    val dataUrgentMB: Int = 50,
    val dataCountdownStepMB: Int = 10,
    val dataCutoffMB: Int = 20,
    val macHotspotCutoffEnabled: Boolean = true,
    val voiceWarningMinutes: Int = 50,
    val voiceUrgentMinutes: Int = 25,
    val voiceCriticalMinutes: Int = 10,
    val voiceFinalMinutes: Int = 5,
    val balanceDropAlertsEnabled: Boolean = true,
    val giftExpiryAlertsEnabled: Boolean = true,
    val adaptiveSyncEnabled: Boolean = true,
)

@Serializable
data class VodafoneAlertTrackerState(
    val triggeredDataMarksMB: List<Int> = emptyList(),
    val triggeredVoiceMarksMin: List<Int> = emptyList(),
    val lastKnownBalance: Double? = null,
    val cutoffExecutedForCycle: Boolean = false,
    val alertedExpiringGiftKeys: List<String> = emptyList(),
)

@Serializable
data class VodafoneCompanionConfig(
    val telegramEnabled: Boolean = false,
    val telegramBotToken: String = "",
    val telegramChatId: String = "",
    val telegramPollingEnabled: Boolean = true,
    val telegramLastUpdateId: Int = 0,
    val cloudflareEnabled: Boolean = false,
    val cloudflareWorkerUrl: String = "",
    val cloudflareApiSecret: String = "",
    val cloudflareSyncBundleCredentials: Boolean = false,
    val lastCloudPushAtEpochSec: Long? = null,
    val lastCloudPushStatus: String? = null,
) {
    val isTelegramConfigured: Boolean
        get() = telegramEnabled && telegramBotToken.isNotBlank() && telegramChatId.isNotBlank()

    val isCloudflareConfigured: Boolean
        get() = cloudflareEnabled && cloudflareWorkerUrl.isNotBlank() && cloudflareApiSecret.isNotBlank()
}

@Serializable
data class VodafoneGatewayConfig(
    val enabled: Boolean = false,
    val autoEnableOnHotspot: Boolean = true,
    val port: Int = 18890,
    val listenOnLan: Boolean = false,
    val mode: VodafoneGatewayMode = VodafoneGatewayMode.MONITOR,
    val autoKillSwitchOnCutoff: Boolean = true,
    val syncKillSwitchToCloudflare: Boolean = true,
    val customBlockedDomains: List<String> = emptyList(),
)

@Serializable
data class VodafoneAccountState(
    val accountKey: String = "vodafone_egypt",
    val syncEnabled: Boolean = false,
    val syncIntervalMinutes: Int = 15,
    val lastSyncAtEpochSec: Long? = null,
    val lastStatus: String? = null,
    val lastSyncHadAuthError: Boolean = false,
    val metadata: TelecomAccountMetadata = TelecomAccountMetadata(),
    val oauthSession: VodafoneOAuthSession? = null,
    val guardConfig: VodafoneGuardConfig = VodafoneGuardConfig(),
    val trackerState: VodafoneAlertTrackerState = VodafoneAlertTrackerState(),
    val companionConfig: VodafoneCompanionConfig = VodafoneCompanionConfig(),
    val gatewayConfig: VodafoneGatewayConfig = VodafoneGatewayConfig(),
)

enum class VodafoneGuardAlertKind { DATA_THRESHOLD, CUTOFF_TRIGGERED, VOICE_THRESHOLD, BALANCE_DROP, GIFT_EXPIRING }

data class VodafoneGuardAlert(
    val id: String,
    val kind: VodafoneGuardAlertKind,
    val severity: QuotaAlertSeverity,
    val title: String,
    val body: String,
    val telegramMessage: String,
    val shouldTriggerKillSwitchCutoff: Boolean = false,
    val thresholdValue: Int? = null,
)

data class VodafoneGuardEvaluationResult(
    val alerts: List<VodafoneGuardAlert>,
    val shouldTriggerCutoff: Boolean,
    val recommendedSyncIntervalMinutes: Int,
    val recommendedSyncIntervalSeconds: Int,
    val updatedTracker: VodafoneAlertTrackerState,
    val effectiveDataMB: Int?,
    val remainingMinutes: Int?,
)

object VodafoneGuardEvaluator {
    private const val DECIMAL_BYTES_PER_MB = 1_000_000.0
    private const val DATA_HYSTERESIS_MB = 5
    private const val VOICE_HYSTERESIS_MIN = 3
    private val cairoZone: ZoneId = ZoneId.of("Africa/Cairo")

    fun liveAdjustedRemainingBytes(reportedRemainingBytes: Long?, bytesConsumedSinceSync: Long): Long? {
        reportedRemainingBytes ?: return null
        return (reportedRemainingBytes - bytesConsumedSinceSync.coerceAtLeast(0L)).coerceAtLeast(0L)
    }

    fun buildDataMarksMB(config: VodafoneGuardConfig): List<Int> {
        val warning = maxOf(1, config.dataWarningMB)
        val urgent = config.dataUrgentMB.coerceIn(1, warning)
        val step = maxOf(1, config.dataCountdownStepMB)
        val cutoff = maxOf(1, config.dataCutoffMB)
        val marks = linkedSetOf(warning, urgent, cutoff)
        var cursor = urgent - step
        while (cursor >= step) {
            marks += cursor
            cursor -= step
        }
        return marks.sortedDescending()
    }

    fun buildVoiceMarksMin(config: VodafoneGuardConfig): List<Int> =
        listOf(config.voiceWarningMinutes, config.voiceUrgentMinutes, config.voiceCriticalMinutes, config.voiceFinalMinutes)
            .filter { it > 0 }
            .distinct()
            .sortedDescending()

    fun evaluate(
        metadata: TelecomAccountMetadata,
        config: VodafoneGuardConfig,
        tracker: VodafoneAlertTrackerState,
        configuredIntervalMinutes: Int,
        liveEstimatedRemainingBytes: Long? = null,
        isProtectedConnectionActive: Boolean = true,
        nowEpochSec: Long = Instant.now().epochSecond,
        zoneId: ZoneId = cairoZone,
    ): VodafoneGuardEvaluationResult {
        var nextTracker = tracker
        val alerts = mutableListOf<VodafoneGuardAlert>()
        var cutoffTriggered = false

        val rawDataBytes = liveEstimatedRemainingBytes ?: metadata.remainingDataBytes
        val effectiveDataMB = rawDataBytes?.let { floor(it.toDouble() / DECIMAL_BYTES_PER_MB).toInt().coerceAtLeast(0) }
        val remainingMinutes = metadata.minutesRemaining?.let { floor(it).toInt().coerceAtLeast(0) }

        val baseInterval = maxOf(1, configuredIntervalMinutes)
        var recMin = baseInterval
        var recSec = baseInterval * 60
        if (config.adaptiveSyncEnabled && effectiveDataMB != null) {
            val watchThreshold = maxOf(1, config.dataCutoffMB + 10)
            when {
                effectiveDataMB <= watchThreshold -> { recMin = 1; recSec = 30 }
                effectiveDataMB <= maxOf(1, config.dataUrgentMB) -> { recMin = 1; recSec = 60 }
                effectiveDataMB <= maxOf(1, config.dataWarningMB) -> {
                    recMin = minOf(baseInterval, 2)
                    recSec = minOf(baseInterval * 60, 120)
                }
            }
        }

        val prevBalance = tracker.lastKnownBalance
        if (metadata.balanceAmount != null) {
            nextTracker = nextTracker.copy(lastKnownBalance = metadata.balanceAmount)
        }

        if (!config.alertsEnabled) {
            return VodafoneGuardEvaluationResult(emptyList(), false, recMin, recSec, nextTracker, effectiveDataMB, remainingMinutes)
        }

        if (effectiveDataMB != null) {
            val cutoff = maxOf(1, config.dataCutoffMB)
            val warning = maxOf(1, config.dataWarningMB)
            val urgent = config.dataUrgentMB.coerceIn(1, warning)
            val marks = buildDataMarksMB(config)

            var triggeredSet = nextTracker.triggeredDataMarksMB
                .filter { effectiveDataMB <= it + DATA_HYSTERESIS_MB }
                .toMutableSet()
            var cycleCut = if (effectiveDataMB > cutoff + DATA_HYSTERESIS_MB) false else nextTracker.cutoffExecutedForCycle

            val newlyCrossed = marks.filter { effectiveDataMB <= it && it !in triggeredSet }
            val cutoffNow = config.macHotspotCutoffEnabled && effectiveDataMB <= cutoff && !cycleCut

            if (newlyCrossed.isNotEmpty() || cutoffNow) {
                triggeredSet.addAll(newlyCrossed)
                nextTracker = nextTracker.copy(triggeredDataMarksMB = triggeredSet.sortedDescending())

                val msisdnSafe = metadata.msisdn?.let { " (${escapeHtml(it)})" } ?: ""
                if (cutoffNow) {
                    cycleCut = true
                    nextTracker = nextTracker.copy(cutoffExecutedForCycle = true)
                    cutoffTriggered = isProtectedConnectionActive
                    val actionText = if (isProtectedConnectionActive) {
                        "تم تفعيل قاطع الحماية تلقائياً لحماية رصيدك"
                    } else {
                        "وصلت لحد الأمان ($cutoff MB) — فعّل Kill-Switch فوراً"
                    }
                    alerts += VodafoneGuardAlert(
                        id = "vf-cutoff-$cutoff",
                        kind = VodafoneGuardAlertKind.CUTOFF_TRIGGERED,
                        severity = QuotaAlertSeverity.CRITICAL,
                        title = "🛑 قطع أمان فودافون — باقي $effectiveDataMB MB",
                        body = "$actionText${metadata.msisdn?.let { " ($it)" } ?: ""}.",
                        telegramMessage = "🛑 <b>تحذير حرج — حماية باقة فودافون</b>$msisdnSafe\n" +
                            "📉 المتبقي: <b>$effectiveDataMB MB</b> (حد القطع $cutoff MB)\n" +
                            "💰 الرصيد: <b>${formatBalance(metadata.balanceAmount, metadata.balanceCurrency)}</b>",
                        shouldTriggerKillSwitchCutoff = isProtectedConnectionActive,
                        thresholdValue = cutoff,
                    )
                } else {
                    val lowestMark = newlyCrossed.minOrNull()
                    if (lowestMark != null) {
                        val (sev, emoji) = when {
                            lowestMark <= cutoff -> QuotaAlertSeverity.CRITICAL to "🚨"
                            lowestMark <= urgent -> QuotaAlertSeverity.URGENT to "🟠"
                            else -> QuotaAlertSeverity.CAUTION to "🟡"
                        }
                        alerts += VodafoneGuardAlert(
                            id = "vf-data-$lowestMark",
                            kind = VodafoneGuardAlertKind.DATA_THRESHOLD,
                            severity = sev,
                            title = "$emoji تنبيه إنترنت فودافون — باقي $effectiveDataMB MB",
                            body = "المتبقي $effectiveDataMB MB (عند عتبة $lowestMark MB).",
                            telegramMessage = "$emoji <b>تنبيه إنترنت فودافون</b>\n" +
                                "📶 المتبقي: <b>$effectiveDataMB MB</b> (العتبة: $lowestMark MB)\n" +
                                "💰 الرصيد: <b>${formatBalance(metadata.balanceAmount, metadata.balanceCurrency)}</b>",
                            thresholdValue = lowestMark,
                        )
                    }
                }
            }
            nextTracker = nextTracker.copy(cutoffExecutedForCycle = cycleCut)
        }

        if (remainingMinutes != null) {
            val marks = buildVoiceMarksMin(config)
            val triggeredVoice = nextTracker.triggeredVoiceMarksMin
                .filter { remainingMinutes <= it + VOICE_HYSTERESIS_MIN }
                .toMutableSet()
            val newlyCrossed = marks.filter { remainingMinutes <= it && it !in triggeredVoice }
            val lowest = newlyCrossed.minOrNull()
            if (lowest != null) {
                triggeredVoice.addAll(newlyCrossed)
                nextTracker = nextTracker.copy(triggeredVoiceMarksMin = triggeredVoice.sortedDescending())
                val sev = when {
                    lowest <= config.voiceCriticalMinutes -> QuotaAlertSeverity.CRITICAL
                    lowest <= config.voiceUrgentMinutes -> QuotaAlertSeverity.URGENT
                    else -> QuotaAlertSeverity.CAUTION
                }
                val emoji = when (sev) {
                    QuotaAlertSeverity.CRITICAL -> "🚨"
                    QuotaAlertSeverity.URGENT -> "🟠"
                    else -> "🟡"
                }
                val unit = metadata.minutesUnitLabel
                alerts += VodafoneGuardAlert(
                    id = "vf-voice-$lowest",
                    kind = VodafoneGuardAlertKind.VOICE_THRESHOLD,
                    severity = sev,
                    title = "$emoji تنبيه دقائق فودافون — باقي $remainingMinutes $unit",
                    body = "المتبقي $remainingMinutes $unit (عتبة $lowest $unit).",
                    telegramMessage = "$emoji <b>تنبيه الدقائق / الفليكسات</b>\n📞 المتبقي: <b>$remainingMinutes ${escapeHtml(unit)}</b>",
                    thresholdValue = lowest,
                )
            }
        }

        if (config.balanceDropAlertsEnabled && prevBalance != null && metadata.balanceAmount != null) {
            val delta = prevBalance - metadata.balanceAmount
            if (delta >= 0.01) {
                val deltaStr = String.format(Locale.US, "%.2f", delta)
                val currStr = String.format(Locale.US, "%.2f", metadata.balanceAmount)
                val cur = metadata.balanceCurrency
                val reasonRaw = metadata.recentActivities.firstOrNull { it.amount < 0.0 }?.title
                val reasonPlain = reasonRaw?.let { " ($it)" } ?: ""
                val reasonHtml = reasonRaw?.let { " (${escapeHtml(it)})" } ?: ""
                alerts += VodafoneGuardAlert(
                    id = "vf-balance-$currStr-$deltaStr",
                    kind = VodafoneGuardAlertKind.BALANCE_DROP,
                    severity = if (delta >= 5.0) QuotaAlertSeverity.URGENT else QuotaAlertSeverity.CAUTION,
                    title = "💸 خصم رصيد فودافون: -$deltaStr $cur",
                    body = "تم خصم $deltaStr $cur$reasonPlain • المتبقي $currStr $cur.",
                    telegramMessage = "💸 <b>خصم رصيد فودافون</b>\n➖ المخصوم: <b>$deltaStr ${escapeHtml(cur)}</b>$reasonHtml\n💰 المتبقي: <b>$currStr ${escapeHtml(cur)}</b>",
                )
            }
        }

        if (config.giftExpiryAlertsEnabled) {
            val dayStamp = localDateKey(nowEpochSec, zoneId)
            val seen = nextTracker.alertedExpiringGiftKeys.filter { it.endsWith("|$dayStamp") }.toMutableSet()
            val expiringTodayGifts = metadata.gifts.filter {
                it.remainingValue > 0.0 && isExpiringToday(it.expiryText, nowEpochSec, zoneId)
            }
            for (gift in expiringTodayGifts) {
                val key = "${gift.title}|$dayStamp"
                if (!seen.add(key)) continue
                val valStr = if (gift.remainingValue == gift.remainingValue.roundToLong().toDouble()) {
                    "${gift.remainingValue.toLong()}"
                } else {
                    String.format(Locale.US, "%.1f", gift.remainingValue)
                }
                val expiry = gift.expiryText ?: "اليوم"
                alerts += VodafoneGuardAlert(
                    id = "vf-gift-${gift.title}",
                    kind = VodafoneGuardAlertKind.GIFT_EXPIRING,
                    severity = QuotaAlertSeverity.CAUTION,
                    title = "🎁 هدية فودافون تنتهي اليوم: ${gift.title}",
                    body = "متبقي $valStr ${gift.unitLabel} — تنتهي $expiry.",
                    telegramMessage = "🎁 <b>هدية فودافون قاربت على الانتهاء</b>\n• <b>${escapeHtml(gift.title)}</b>: $valStr ${escapeHtml(gift.unitLabel)}\n⏳ ${escapeHtml(expiry)}",
                )
            }
            nextTracker = nextTracker.copy(alertedExpiringGiftKeys = seen.sorted())
        }

        return VodafoneGuardEvaluationResult(alerts, cutoffTriggered, recMin, recSec, nextTracker, effectiveDataMB, remainingMinutes)
    }

    fun escapeHtml(text: String): String =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun formatBalance(balance: Double?, currency: String): String =
        if (balance == null) "—" else "${String.format(Locale.US, "%.2f", balance)} ${escapeHtml(currency)}"

    private fun localDateKey(epochSec: Long, zoneId: ZoneId): String =
        DateTimeFormatter.ISO_LOCAL_DATE.withZone(zoneId).format(Instant.ofEpochSecond(epochSec))

    fun isExpiringToday(expiryText: String?, nowEpochSec: Long, zoneId: ZoneId = cairoZone): Boolean {
        val raw = expiryText?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val lower = raw.lowercase(Locale.US)
        val zdt = Instant.ofEpochSecond(nowEpochSec).atZone(zoneId)
        val isoToday = zdt.toLocalDate().toString()
        if (lower.contains(isoToday)) return true
        val todayMarkers = listOf("today", "اليوم", "expires in 0", "0 day", "0 يوم")
        if (todayMarkers.any { lower.contains(it) }) {
            return true
        }
        val hasSubDayUnit = listOf("hour", "hr", "ساعة", "دقيقة").any { lower.contains(it) }
        val hasDayUnit = lower.contains("day") || lower.contains("أيام")
        if (hasSubDayUnit && !hasDayUnit) {
            return true
        }
        val dmySlash = zdt.format(DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.US))
        val dmyDash = zdt.format(DateTimeFormatter.ofPattern("dd-MM-yyyy", Locale.US))
        return lower.contains(dmySlash) || lower.contains(dmyDash)
    }
}

// MARK: - Huawei B535-933 HiLink Models

@Serializable
enum class CleanBrowsingPreset(
    val title: String,
    val subtitle: String,
    val primaryV4: String,
    val secondaryV4: String,
    val primaryV6: String = "",
    val secondaryV6: String = "",
) {
    ISP_AUTOMATIC("ISP / Orange Automatic DNS", "يحصل على DNS الشركة الافتراضي تلقائياً", "", ""),
    CUSTOM("Custom DNS", "إدخال عنوان DNS مخصص يدوياً", "", ""),
    CLOUDFLARE_FAMILY("Cloudflare Family (Malware + Adult)", "حظر البرمجيات الخبيثة والمواقع الإباحية + SafeSearch", "1.1.1.3", "1.0.0.3", "2606:4700:4700::1113", "2606:4700:4700::1003"),
    CLEANBROWSING_FAMILY("CleanBrowsing Family Filter", "أقوى فلتر عائلي + SafeSearch إجباري على جوجل ويوتيوب", "185.228.168.168", "185.228.169.168", "2a0d:2a00:1::", "2a0d:2a00:2::"),
    CLEANBROWSING_ADULT("CleanBrowsing Adult Filter", "حظر المواقع الإباحية فقط مع إبقاء باقي المواقع", "185.228.168.10", "185.228.169.11", "2a0d:2a00:1::1", "2a0d:2a00:2::1"),
    CLEANBROWSING_SECURITY("CleanBrowsing Security Filter", "حظر التصيد والبرمجيات الضارة فقط", "185.228.168.9", "185.228.169.9", "2a0d:2a00:1::2", "2a0d:2a00:2::2");

    companion object {
        fun detect(primary: String, secondary: String = ""): CleanBrowsingPreset {
            val p = primary.trim()
            val s = secondary.trim()
            if (p.isEmpty() && s.isEmpty()) return ISP_AUTOMATIC
            return entries.firstOrNull {
                it != ISP_AUTOMATIC && it != CUSTOM && (it.primaryV4 == p || it.primaryV6 == p)
            } ?: CUSTOM
        }

        val protectedDnsIps: Set<String> = setOf(
            "185.228.168.168", "185.228.169.168", "185.228.168.10", "185.228.169.11",
            "185.228.168.9", "185.228.169.9", "1.1.1.3", "1.0.0.3",
            "2a0d:2a00:1::", "2a0d:2a00:2::", "2a0d:2a00:1::1", "2a0d:2a00:2::1",
            "2a0d:2a00:1::2", "2a0d:2a00:2::2", "2606:4700:4700::1113", "2606:4700:4700::1003",
        )
    }
}

@Serializable
enum class RouterScheduleMode(val wireValue: String, val arabicLabel: String) {
    ALLOW_ONLY_DURING_WINDOW("allowOnlyDuringWindow", "السماح فقط خلال الفترة المحددة"),
    BLOCK_DURING_WINDOW("blockDuringWindow", "حظر خلال الفترة المحددة"),
}

@Serializable
data class RouterDevicePolicyRecord(
    val id: String,
    val networkId: String,
    val macAddress: String,
    val nickname: String? = null,
    val isManuallyBlocked: Boolean = false,
    val dailyQuotaBytes: Long? = null,
    val monthlyQuotaBytes: Long? = null,
    val downloadLimitKbps: Int? = null,
    val uploadLimitKbps: Int? = null,
    val scheduleEnabled: Boolean = false,
    val scheduleMode: RouterScheduleMode = RouterScheduleMode.ALLOW_ONLY_DURING_WINDOW,
    val scheduleDaysMask: Int = 127,
    val scheduleStartMin: Int = 480,
    val scheduleEndMin: Int = 1320,
    val todayUsedBytes: Long = 0L,
    val monthUsedBytes: Long = 0L,
    val lastRawRxBytes: Long? = null,
    val lastRawTxBytes: Long? = null,
    val usageDayKey: String? = null,
    val usageMonthKey: String? = null,
    val autoBlockedReason: String? = null,
) {
    fun shouldBlockBySchedule(nowEpochSec: Long = Instant.now().epochSecond, zoneId: ZoneId = ZoneId.systemDefault()): Boolean {
        if (!scheduleEnabled) return false
        val zdt = Instant.ofEpochSecond(nowEpochSec).atZone(zoneId)
        // Sunday=0 .. Saturday=6 bitmask matching Swift Calendar.weekday - 1
        val dayBit = zdt.dayOfWeek.value % 7
        val minuteOfDay = zdt.hour * 60 + zdt.minute

        val inWindow: Boolean
        val activeDayMask: Int
        if (scheduleStartMin <= scheduleEndMin) {
            activeDayMask = 1 shl dayBit
            inWindow = minuteOfDay in scheduleStartMin until scheduleEndMin
        } else {
            // Overnight schedule (e.g., 22:00 to 06:00)
            if (minuteOfDay >= scheduleStartMin) {
                activeDayMask = 1 shl dayBit
                inWindow = true
            } else if (minuteOfDay < scheduleEndMin) {
                val prevDayBit = (dayBit + 6) % 7
                activeDayMask = 1 shl prevDayBit
                inWindow = true
            } else {
                activeDayMask = 1 shl dayBit
                inWindow = false
            }
        }
        val isScheduledDay = (scheduleDaysMask and activeDayMask) != 0
        if (!isScheduledDay) {
            return scheduleMode == RouterScheduleMode.ALLOW_ONLY_DURING_WINDOW
        }
        return when (scheduleMode) {
            RouterScheduleMode.ALLOW_ONLY_DURING_WINDOW -> !inWindow
            RouterScheduleMode.BLOCK_DURING_WINDOW -> inWindow
        }
    }
}

@Serializable
data class RouterPerDeviceSiteBlock(
    val id: String,
    val deviceMac: String,
    val deviceName: String,
    val deviceIp: String,
    val domain: String,
    val blockedIps: List<String>,
)

data class RouterLTEBandInfo(
    val id: String,
    val name: String,
    val bitMask: Long,
    val frequencyLabel: String,
) {
    companion object {
        const val ALL_SUPPORTED_MASK: Long = 0x1A008080085L
        val b535SupportedBands = listOf(
            RouterLTEBandInfo("B1", "B1 (2100 MHz)", 0x1L, "FDD 2100"),
            RouterLTEBandInfo("B3", "B3 (1800 MHz)", 0x4L, "FDD 1800"),
            RouterLTEBandInfo("B8", "B8 (900 MHz)", 0x80L, "FDD 900"),
            RouterLTEBandInfo("B20", "B20 (800 MHz)", 0x80000L, "FDD 800"),
            RouterLTEBandInfo("B28", "B28 (700 MHz)", 0x8000000L, "FDD 700"),
            RouterLTEBandInfo("B38", "B38 (2600 TDD)", 0x2000000000L, "TDD 2600"),
            RouterLTEBandInfo("B40", "B40 (2300 TDD)", 0x8000000000L, "TDD 2300"),
            RouterLTEBandInfo("B41", "B41 (2500 TDD)", 0x10000000000L, "TDD 2500"),
        )

        fun combineBitmaskHex(bands: Collection<RouterLTEBandInfo>): String {
            var mask = 0L
            for (b in bands) mask = mask or b.bitMask
            return mask.toString(16)
        }
    }
}

enum class RouterNetworkModeOption(val wireCode: String, val label: String) {
    AUTO("00", "Auto (4G/3G/2G)"),
    LTE_ONLY("03", "4G LTE Only"),
    UMTS_ONLY("02", "3G Only"),
}

enum class RouterAntennaMode(val wireCode: String, val label: String) {
    AUTO("0", "تلقائي (Auto)"),
    EXTERNAL("1", "خارجي (External)"),
    INTERNAL("2", "داخلي (Internal)"),
    MIXED("3", "مختلط (Mixed)"),
}

data class RouterHardwareTimeRule(
    val index: String,
    val ruleName: String = "",
    val macAddress: String,
    val enabled: Boolean,
    val startTime: String,
    val endTime: String,
    val weekEnable: String, // 7-char Mon..Sun e.g. "1111111"
)

data class RouterStaticDhcpLease(
    val index: String,
    val hostname: String,
    val macAddress: String,
    val ipAddress: String,
)

data class RouterSMSMessage(
    val index: String,
    val phone: String,
    val content: String,
    val date: String,
    val isUnread: Boolean,
    val extractedOtp: String? = OtpExtractor.extract(content),
)

object OtpExtractor {
    private val keywordRegex = Regex("(otp|code|verification|verify|pin|passcode|كود|رمز|تفعيل|تحقق|كلمة)", RegexOption.IGNORE_CASE)
    private val digitsRegex = Regex("(?<!\\d)(\\d{4,8})(?!\\d)")

    fun extract(content: String): String? {
        if (!keywordRegex.containsMatchIn(content)) return null
        return digitsRegex.find(content)?.groupValues?.get(1)
    }
}

data class RouterConnectedDevice(
    val macAddress: String,
    val ipAddress: String,
    val hostName: String,
    val interfaceType: String = "Wi-Fi",
    val isActive: Boolean = true,
    val isBlocked: Boolean = false,
    val rssiDbm: Int? = null,
    val rateMbps: Int? = null,
    val rxBytes: Long = 0L,
    val txBytes: Long = 0L,
    val connectedSeconds: Int? = null,
    val inferredType: String = "Device",
    val isRandomMac: Boolean = MacAddressUtils.isRandomizedMac(macAddress),
    val isStaticIpPinned: Boolean = false,
)

data class RouterTelemetrySnapshot(
    val gatewayIp: String,
    val modelName: String = "Huawei HiLink",
    val carrierName: String? = null,
    val connectionStatus: String = "",
    val networkTypeLabel: String = "",
    val signalBars: Int = 0,
    val maxSignalBars: Int = 5,
    val rsrpDbm: Int? = null,
    val rsrqDb: Int? = null,
    val sinrDb: Int? = null,
    val rssiDbm: Int? = null,
    val band: String? = null,
    val dlBandwidth: String? = null,
    val ulBandwidth: String? = null,
    val cellId: String? = null,
    val enodebId: String? = null,
    val pci: String? = null,
    val earfcn: String? = null,
    val txPower: String? = null,
    val wanIp: String? = null,
    val imei: String? = null,
    val hardwareVersion: String? = null,
    val softwareVersion: String? = null,
    val todayUsedBytes: Long = 0L,
    val monthDownloadBytes: Long = 0L,
    val monthUploadBytes: Long = 0L,
    val monthTotalBytes: Long = 0L,
    val currentDownloadRateBps: Long = 0L,
    val currentUploadRateBps: Long = 0L,
    val sessionDurationSec: Long = 0L,
    val totalConnectTimeSec: Long = 0L,
    val wifiClientCount: Int = 0,
    val unreadSmsCount: Int = 0,
    val mobileDataEnabled: Boolean = true,
    val primaryDns: String = "",
    val secondaryDns: String = "",
    val routerStartDay: Int? = null,
    val routerMonthLimitBytes: Long? = null,
    val routerAlertThresholdPct: Int? = null,
    val routerAutoCutoffData: Boolean = false,
    val antennaMode: RouterAntennaMode = RouterAntennaMode.AUTO,
    val antenna1Inserted: Boolean = false,
    val antenna2Inserted: Boolean = false,
    val isAuthenticated: Boolean = false,
    val devices: List<RouterConnectedDevice> = emptyList(),
)

val DOH_BYPASS_IPS = listOf("8.8.8.8", "8.8.4.4", "1.1.1.1", "1.0.0.1")
