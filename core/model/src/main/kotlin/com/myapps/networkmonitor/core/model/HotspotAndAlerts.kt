package com.myapps.networkmonitor.core.model

import java.util.Locale
import kotlin.math.roundToInt

data class HotspotEnvironmentSnapshot(
    val isMetered: Boolean = false,
    val isConstrained: Boolean = false,
    val interfaceName: String,
    val transportHint: NetworkTransportType? = null,
    val isBluetoothPan: Boolean = false,
    val isUsbTethered: Boolean = false,
    val isCellular: Boolean = false,
    val gatewayIp: String? = null,
    val subnetCidr: String? = null,
    val ssid: String? = null,
    val userOverride: Boolean? = null,
)

data class HotspotClassification(
    val isHotspot: Boolean,
    val confidence: HotspotConfidence,
    val score: Int,
    val reasons: List<String>,
    val transportType: NetworkTransportType,
)

class HotspotClassifier {
    fun classify(snapshot: HotspotEnvironmentSnapshot): HotspotClassification {
        val transport = resolveTransportType(snapshot)

        if (snapshot.userOverride != null) {
            val forced = snapshot.userOverride
            val reason = if (forced) "Tier 4: User override (Forced Metered Hotspot)" else "Tier 4: User override (Forced Unmetered)"
            return HotspotClassification(
                isHotspot = forced,
                confidence = HotspotConfidence.USER_OVERRIDDEN,
                score = if (forced) 100 else 0,
                reasons = listOf(reason),
                transportType = transport,
            )
        }

        var score = 0
        val reasons = mutableListOf<String>()

        if (snapshot.isMetered || snapshot.isCellular) {
            score += 45
            reasons += "Tier 1: Metered / Cellular capability flag"
        }
        if (snapshot.isConstrained) {
            score += 20
            reasons += "Tier 1: Constrained / Low-Data Mode active"
        }
        if (snapshot.isUsbTethered) {
            score += 40
            reasons += "Tier 2: USB tethered interface (${snapshot.interfaceName})"
        }
        if (snapshot.isBluetoothPan || snapshot.interfaceName.lowercase(Locale.US).startsWith("bnep")) {
            score += 35
            reasons += "Tier 2: Bluetooth PAN interface"
        }
        if (SubnetCalculator.isCanonicalIosHotspot(snapshot.gatewayIp, snapshot.subnetCidr)) {
            score += 40
            reasons += "Tier 3: Canonical Apple iOS Hotspot subnet (172.20.10.0/28)"
        }
        if (SubnetCalculator.isCanonicalAndroidHotspot(snapshot.gatewayIp, snapshot.subnetCidr)) {
            score += 35
            reasons += "Tier 3: Canonical Android Hotspot subnet (192.168.43.x / 192.168.225.x)"
        }
        val cleanSsid = snapshot.ssid?.lowercase(Locale.US) ?: ""
        val hotspotKeywords = listOf("iphone", "hotspot", "galaxy", "pixel")
        if (hotspotKeywords.any { cleanSsid.contains(it) }) {
            score += 25
            reasons += "Tier 3: SSID matches hotspot keyword (${snapshot.ssid})"
        }

        val (isHotspot, confidence) = when {
            score >= 75 -> true to HotspotConfidence.CONFIRMED
            score >= 50 -> true to HotspotConfidence.PROBABLE
            else -> false to HotspotConfidence.UNMETERED
        }

        return HotspotClassification(isHotspot, confidence, score, reasons, transport)
    }

    private fun resolveTransportType(s: HotspotEnvironmentSnapshot): NetworkTransportType {
        s.transportHint?.let { return it }
        val iface = s.interfaceName.lowercase(Locale.US)
        return when {
            s.isBluetoothPan || iface.startsWith("bnep") -> NetworkTransportType.BLUETOOTH_PAN
            s.isUsbTethered || iface.startsWith("rndis") || iface.startsWith("usb") -> NetworkTransportType.USB_TETHERED
            s.isCellular || iface.startsWith("rmnet") || iface.startsWith("ccmni") -> NetworkTransportType.CELLULAR
            iface.startsWith("wlan") || iface.startsWith("en") -> NetworkTransportType.WIFI
            iface.startsWith("eth") -> NetworkTransportType.ETHERNET
            else -> NetworkTransportType.OTHER
        }
    }
}

class TimestampedSurgeWindow(private val windowSeconds: Long = 300L) {
    private data class Sample(val epochSec: Long, val bytes: Long)
    private val window = ArrayDeque<Sample>()
    var rollingSumBytes: Long = 0L
        private set

    fun push(bytes: Long, nowEpochSec: Long): Long {
        val safe = bytes.coerceAtLeast(0L)
        val cutoff = nowEpochSec - windowSeconds
        while (window.isNotEmpty() && window.first().epochSec < cutoff) {
            val evicted = window.removeFirst()
            rollingSumBytes = (rollingSumBytes - evicted.bytes).coerceAtLeast(0L)
        }
        window.addLast(Sample(nowEpochSec, safe))
        rollingSumBytes += safe
        return rollingSumBytes
    }

    fun clear() {
        window.clear()
        rollingSumBytes = 0L
    }
}

class SurgeRingBuffer(private val capacity: Int = 300) {
    private val window = ArrayDeque<Long>(capacity)
    var rollingSumBytes: Long = 0L
        private set

    fun push(bytes: Long): Long {
        val safe = bytes.coerceAtLeast(0L)
        if (window.size >= capacity) {
            val evicted = window.removeFirst()
            rollingSumBytes = (rollingSumBytes - evicted).coerceAtLeast(0L)
        }
        window.addLast(safe)
        rollingSumBytes += safe
        return rollingSumBytes
    }

    fun clear() {
        window.clear()
        rollingSumBytes = 0L
    }
}

class QuotaAlertEvaluator(
    private val surgeVolumeThreshold: Long = 500L * 1024L * 1024L,
    private val surgeRateThresholdBps: Double = 5.0 * 1024.0 * 1024.0,
    private val surgeSustainedSeconds: Int = 60,
    private val surgeCooldownSec: Long = 15L * 60L,
) {
    private val notifiedThresholds = mutableMapOf<String, MutableSet<Int>>()
    private val lastPeriodKeys = mutableMapOf<String, String>()
    private val lastQuotaLimits = mutableMapOf<String, Long>()
    private val rolloverReminderSent = mutableSetOf<String>()
    private val surgeWindows = mutableMapOf<String, TimestampedSurgeWindow>()
    private val highRateStartedAtSec = mutableMapOf<String, Long?>()
    private val lastSurgeAlertEpochSec = mutableMapOf<String, Long>()

    data class EvaluationResult(
        val emittedAlerts: List<QuotaNotificationEvent>,
        val visualState: VisualAlertState,
    )

    fun seedFiredThresholds(networkId: String, periodKey: String, thresholds: Set<Int>) {
        lastPeriodKeys["${networkId}_$periodKey"] = periodKey
        notifiedThresholds.getOrPut("${networkId}_$periodKey") { mutableSetOf() }.addAll(thresholds)
    }

    fun getFiredThresholds(networkId: String, periodKey: String): Set<Int> =
        notifiedThresholds["${networkId}_$periodKey"]?.toSet().orEmpty()

    fun evaluateNetworkQuotaStatus(
        config: NetworkQuotaConfig,
        measuredUsageBytes: Long,
        measurementQuality: MeasurementQuality = MeasurementQuality.MEASURED,
    ): NetworkQuotaStatus {
        val quota = config.quotaBytes?.takeIf { config.enabled && it > 0L }
        val used = measuredUsageBytes.coerceAtLeast(0L)
        val remaining = quota?.let { (it - used).coerceAtLeast(0L) }
        val ratio = if (quota != null && quota > 0L) (used.toDouble() / quota.toDouble()).coerceIn(0.0, 2.0) else 0.0
        val reliable = measurementQuality == MeasurementQuality.MEASURED || measurementQuality == MeasurementQuality.ESTIMATED
        return NetworkQuotaStatus(
            networkId = config.networkId,
            configuredQuotaBytes = quota,
            measuredUsageBytes = used,
            remainingBytes = remaining,
            usageRatio = ratio,
            periodType = config.periodType,
            isReliable = reliable,
            measurementQuality = measurementQuality,
        )
    }

    fun evaluate(
        networkId: String,
        networkName: String,
        isHotspot: Boolean,
        cycleUsedBytes: Long,
        monthlyQuotaBytes: Long?,
        cycleStartEpochSec: Long,
        nextResetEpochSec: Long,
        tickBytesDelta: Long,
        tickRateBps: Double,
        culpritAppId: String? = null,
        culpritDisplayName: String? = null,
        notificationsAllowed: Boolean = true,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
        warningThresholdsPct: List<Int> = listOf(50, 80, 90, 100),
        periodType: QuotaPeriodType = QuotaPeriodType.MONTHLY,
        periodKey: String = "${periodType.wireValue}_$cycleStartEpochSec",
    ): EvaluationResult {
        val stateKey = "${networkId}_$periodKey"
        val prevPeriodKey = lastPeriodKeys[networkId]
        if (prevPeriodKey != null && prevPeriodKey != periodKey) {
            notifiedThresholds.remove("${networkId}_$prevPeriodKey")
        }
        lastPeriodKeys[networkId] = periodKey

        val alerts = mutableListOf<QuotaNotificationEvent>()
        var surgeFiredNow = false

        val prevQuota = lastQuotaLimits[networkId]
        if (monthlyQuotaBytes != null && prevQuota != null && monthlyQuotaBytes > prevQuota) {
            notifiedThresholds[stateKey]?.clear()
        }
        if (monthlyQuotaBytes != null) {
            lastQuotaLimits[networkId] = monthlyQuotaBytes
        }

        val pct = if (monthlyQuotaBytes != null && monthlyQuotaBytes > 0L) {
            (cycleUsedBytes.toDouble() / monthlyQuotaBytes.toDouble()) * 100.0
        } else {
            0.0
        }
        val normalizedThresholds = warningThresholdsPct
            .filter { it in 1..100 }
            .distinct()
            .sortedDescending()
            .ifEmpty { listOf(100, 90, 80, 50) }

        if (monthlyQuotaBytes != null && monthlyQuotaBytes > 0L) {
            val fired = notifiedThresholds.getOrPut(stateKey) { mutableSetOf() }
            val hitMark = normalizedThresholds.firstOrNull { mark -> pct >= mark && mark !in fired }
            if (hitMark != null) {
                fired += hitMark
                val sev = when {
                    hitMark >= 100 -> QuotaAlertSeverity.CRITICAL
                    hitMark >= 90 -> QuotaAlertSeverity.URGENT
                    hitMark >= 80 -> QuotaAlertSeverity.CAUTION
                    else -> QuotaAlertSeverity.INFORMATIONAL
                }
                val periodLabel = if (periodType == QuotaPeriodType.DAILY) "Daily" else "Monthly"
                alerts += QuotaNotificationEvent(
                    id = "quota_${hitMark}_${networkId}_$periodKey",
                    title = "$networkName: $periodLabel Quota ${hitMark}% Reached",
                    body = "Used ${SpeedFormatter.formatDataVolume(cycleUsedBytes)} of ${SpeedFormatter.formatDataVolume(monthlyQuotaBytes)} (${pct.roundToInt()}%).",
                    severity = sev,
                    threshold = hitMark,
                )
            }

            if (periodType == QuotaPeriodType.MONTHLY) {
                val secLeft = nextResetEpochSec - nowEpochSec
                val cycleKey = "${networkId}_$cycleStartEpochSec"
                if (secLeft in 1..86_400 && cycleKey !in rolloverReminderSent) {
                    rolloverReminderSent += cycleKey
                    val rem = (monthlyQuotaBytes - cycleUsedBytes).coerceAtLeast(0L)
                    alerts += QuotaNotificationEvent(
                        id = "quota_rollover_$cycleKey",
                        title = "$networkName Resets Within 24h",
                        body = "Remaining this cycle: ${SpeedFormatter.formatDataVolume(rem)}.",
                        severity = QuotaAlertSeverity.INFORMATIONAL,
                        threshold = -2,
                    )
                }
            }
        }

        // Timestamp-based 300s surge detector decoupled from adaptive polling intervals
        if (isHotspot || (monthlyQuotaBytes != null && monthlyQuotaBytes > 0L)) {
            val buf = surgeWindows.getOrPut(networkId) { TimestampedSurgeWindow(300L) }
            val windowSum = buf.push(tickBytesDelta, nowEpochSec)
            val highElapsedSec = if (tickRateBps >= surgeRateThresholdBps) {
                val start = highRateStartedAtSec[networkId] ?: nowEpochSec.also { highRateStartedAtSec[networkId] = it }
                (nowEpochSec - start).toInt()
            } else {
                highRateStartedAtSec[networkId] = null
                0
            }

            val triggered = windowSum >= surgeVolumeThreshold || highElapsedSec >= surgeSustainedSeconds
            val lastSurge = lastSurgeAlertEpochSec[networkId] ?: 0L
            if (triggered && (nowEpochSec - lastSurge) >= surgeCooldownSec) {
                lastSurgeAlertEpochSec[networkId] = nowEpochSec
                highRateStartedAtSec[networkId] = null
                surgeFiredNow = true
                val culpritText = if (!culpritDisplayName.isNullOrBlank()) {
                    " Top consumer: $culpritDisplayName (${SpeedFormatter.format(tickRateBps)})."
                } else {
                    ""
                }
                alerts += QuotaNotificationEvent(
                    id = "hotspot_surge_${networkId}_$nowEpochSec",
                    title = "Data Surge on $networkName",
                    body = "${SpeedFormatter.formatDataVolume(windowSum)} consumed rapidly.$culpritText",
                    severity = QuotaAlertSeverity.CRITICAL,
                    threshold = -1,
                    culpritAppId = culpritAppId,
                    culpritDisplayName = culpritDisplayName,
                )
            }
        }

        val visual = when {
            surgeFiredNow -> VisualAlertState(
                statusTint = StatusTint.RED,
                bannerTitle = if (!notificationsAllowed) "Critical Data Surge on $networkName" else null,
                bannerBody = if (!notificationsAllowed) alerts.lastOrNull()?.body else null,
                severity = QuotaAlertSeverity.CRITICAL,
            )
            pct >= 100.0 -> VisualAlertState(
                statusTint = StatusTint.RED,
                bannerTitle = if (!notificationsAllowed) "$networkName Quota Exceeded (100%)" else null,
                bannerBody = if (!notificationsAllowed) "Configured network quota exhausted." else null,
                severity = QuotaAlertSeverity.CRITICAL,
            )
            pct >= 90.0 -> VisualAlertState(
                statusTint = StatusTint.RED,
                bannerTitle = if (!notificationsAllowed) "$networkName Quota Urgent (${pct.roundToInt()}%)" else null,
                bannerBody = if (!notificationsAllowed) "Less than 10% quota remaining." else null,
                severity = QuotaAlertSeverity.URGENT,
            )
            pct >= 80.0 -> VisualAlertState(
                statusTint = StatusTint.ORANGE,
                bannerTitle = if (!notificationsAllowed) "$networkName Quota Warning (${pct.roundToInt()}%)" else null,
                bannerBody = if (!notificationsAllowed) "Reached 80% of configured quota." else null,
                severity = QuotaAlertSeverity.CAUTION,
            )
            else -> VisualAlertState()
        }

        return EvaluationResult(if (notificationsAllowed) alerts else emptyList(), visual)
    }

    fun resetQuotaState(networkId: String) {
        val keys = notifiedThresholds.keys.filter { it.startsWith("${networkId}_") }
        keys.forEach { notifiedThresholds.remove(it) }
        lastQuotaLimits.remove(networkId)
        lastPeriodKeys.remove(networkId)
    }
}
