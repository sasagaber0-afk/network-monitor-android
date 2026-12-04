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
        if (cleanSsid.contains("iphone") || cleanSsid.contains("hotspot") ||
            cleanSsid.contains("galaxy") || cleanSsid.contains("pixel")
        ) {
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
    private val lastCycleStarts = mutableMapOf<String, Long>()
    private val lastQuotaLimits = mutableMapOf<String, Long>()
    private val rolloverReminderSent = mutableSetOf<String>()
    private val surgeBuffers = mutableMapOf<String, SurgeRingBuffer>()
    private val sustainedHighRateSeconds = mutableMapOf<String, Int>()
    private val lastSurgeAlertEpochSec = mutableMapOf<String, Long>()

    data class EvaluationResult(
        val emittedAlerts: List<QuotaNotificationEvent>,
        val visualState: VisualAlertState,
    )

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
    ): EvaluationResult {
        val prevCycleStart = lastCycleStarts[networkId]
        if (prevCycleStart != null && cycleStartEpochSec > prevCycleStart) {
            notifiedThresholds[networkId]?.clear()
        }
        lastCycleStarts[networkId] = cycleStartEpochSec

        val alerts = mutableListOf<QuotaNotificationEvent>()
        var surgeFiredNow = false

        // Reset threshold marks if user increased monthly quota
        val prevQuota = lastQuotaLimits[networkId]
        if (monthlyQuotaBytes != null && prevQuota != null && monthlyQuotaBytes > prevQuota) {
            notifiedThresholds[networkId]?.clear()
        }
        if (monthlyQuotaBytes != null) {
            lastQuotaLimits[networkId] = monthlyQuotaBytes
        }

        // 1. 4-Tier Cycle Thresholds (50 / 80 / 90 / 100%)
        val pct = if (monthlyQuotaBytes != null && monthlyQuotaBytes > 0L) {
            (cycleUsedBytes.toDouble() / monthlyQuotaBytes.toDouble()) * 100.0
        } else {
            0.0
        }
        if (monthlyQuotaBytes != null && monthlyQuotaBytes > 0L) {
            val fired = notifiedThresholds.getOrPut(networkId) { mutableSetOf() }
            val tiers = listOf(
                100 to QuotaAlertSeverity.CRITICAL,
                90 to QuotaAlertSeverity.URGENT,
                80 to QuotaAlertSeverity.CAUTION,
                50 to QuotaAlertSeverity.INFORMATIONAL,
            )
            for ((mark, sev) in tiers) {
                if (pct >= mark && mark !in fired) {
                    fired += mark
                    alerts += QuotaNotificationEvent(
                        id = "quota_${mark}_$networkId",
                        title = "$networkName: Quota ${mark}% Reached",
                        body = "Used ${SpeedFormatter.formatDataVolume(cycleUsedBytes)} of ${SpeedFormatter.formatDataVolume(monthlyQuotaBytes)} (${pct.roundToInt()}%).",
                        severity = sev,
                        threshold = mark,
                    )
                    break // highest crossed threshold per tick
                }
            }

            // 2. 24-Hour Pre-Reset Rollover Reminder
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

        // 3. Hotspot / Quota Surge Anomaly Detector
        if (isHotspot || (monthlyQuotaBytes != null && monthlyQuotaBytes > 0L)) {
            val buf = surgeBuffers.getOrPut(networkId) { SurgeRingBuffer(300) }
            val windowSum = buf.push(tickBytesDelta)
            val highSec = if (tickRateBps >= surgeRateThresholdBps) {
                (sustainedHighRateSeconds[networkId] ?: 0) + 1
            } else {
                0
            }
            sustainedHighRateSeconds[networkId] = highSec

            val triggered = windowSum >= surgeVolumeThreshold || highSec >= surgeSustainedSeconds
            val lastSurge = lastSurgeAlertEpochSec[networkId] ?: 0L
            if (triggered && (nowEpochSec - lastSurge) >= surgeCooldownSec) {
                lastSurgeAlertEpochSec[networkId] = nowEpochSec
                sustainedHighRateSeconds[networkId] = 0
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

        // 4. Visual Banner & Status Tint Fallback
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
                bannerBody = if (!notificationsAllowed) "Monthly cycle quota exhausted." else null,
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
                bannerBody = if (!notificationsAllowed) "Reached 80% of monthly quota." else null,
                severity = QuotaAlertSeverity.CAUTION,
            )
            else -> VisualAlertState()
        }

        return EvaluationResult(if (notificationsAllowed) alerts else emptyList(), visual)
    }

    fun resetQuotaState(networkId: String) {
        notifiedThresholds.remove(networkId)
        lastQuotaLimits.remove(networkId)
    }
}
