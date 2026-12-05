package com.myapps.networkmonitor.core.monitoring

import android.app.ActivityManager
import android.app.AppOpsManager
import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Build
import android.os.Process
import com.myapps.networkmonitor.core.model.AppQuotaAction
import com.myapps.networkmonitor.core.model.AppRuleRecord
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

data class AppQuotaStatusSnapshot(
    val rule: AppRuleRecord,
    val usedBytes: Long,
    val isOverQuota: Boolean,
)

data class AppQuotaTriggeredEvent(
    val rule: AppRuleRecord,
    val usedBytes: Long,
    val isLimitReached: Boolean,
)

class AppQuotaEvaluator(
    private val context: Context,
) {
    private val statsManager: NetworkStatsManager? =
        context.getSystemService(Context.NETWORK_STATS_SERVICE) as? NetworkStatsManager
    private val appOps: AppOpsManager? =
        context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
    private val activityManager: ActivityManager? =
        context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager

    private val notifiedLevels = ConcurrentHashMap<String, Pair<String, Int>>()
    private val lastActivePeriodKeys = ConcurrentHashMap<String, String>()
    @Volatile
    private var lastEvalMs: Long = 0L

    fun appsToUnblockOnPeriodRollover(
        rules: List<AppRuleRecord>,
        nowMs: Long = System.currentTimeMillis(),
    ): List<AppRuleRecord> {
        val toUnblock = mutableListOf<AppRuleRecord>()
        for (rule in rules) {
            val isMonthly = rule.quotaPeriod.equals("monthly", ignoreCase = true)
            val currentKey = periodKey(isMonthly, nowMs)
            val prevKey = lastActivePeriodKeys.put(rule.appId, currentKey)
            if (prevKey != null && prevKey != currentKey && rule.hotspotShieldBlocked && (rule.quotaBytes ?: 0L) > 0L) {
                toUnblock += rule.copy(hotspotShieldBlocked = false)
            }
        }
        return toUnblock
    }

    fun hasUsageAccess(): Boolean {
        val ops = appOps ?: return false
        return runCatching {
            val mode = if (Build.VERSION.SDK_INT >= 29) {
                ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
            } else {
                @Suppress("DEPRECATION")
                ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
            }
            mode == AppOpsManager.MODE_ALLOWED
        }.getOrDefault(false)
    }

    @Suppress("DEPRECATION")
    fun evaluateIfDue(
        rules: List<AppRuleRecord>,
        isHotspotActive: Boolean,
        isCellularActive: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        force: Boolean = false,
    ): Pair<List<AppQuotaStatusSnapshot>, List<AppQuotaTriggeredEvent>> {
        if (!force && nowMs - lastEvalMs < 15_000L) return emptyList<AppQuotaStatusSnapshot>() to emptyList()
        lastEvalMs = nowMs
        val quotaRules = rules.filter { (it.quotaBytes ?: 0L) > 0L }
        if (quotaRules.isEmpty() || !hasUsageAccess()) return emptyList<AppQuotaStatusSnapshot>() to emptyList()

        val uidUsageByPeriod = HashMap<String, Map<Int, Long>>()
        val snapshots = ArrayList<AppQuotaStatusSnapshot>(quotaRules.size)
        val events = ArrayList<AppQuotaTriggeredEvent>()

        for (rule in quotaRules) {
            evaluateSingleRule(
                rule = rule,
                isHotspotActive = isHotspotActive,
                isCellularActive = isCellularActive,
                nowMs = nowMs,
                uidUsageByPeriod = uidUsageByPeriod,
                snapshots = snapshots,
                events = events,
            )
        }
        return snapshots to events
    }

    private fun evaluateSingleRule(
        rule: AppRuleRecord,
        isHotspotActive: Boolean,
        isCellularActive: Boolean,
        nowMs: Long,
        uidUsageByPeriod: HashMap<String, Map<Int, Long>>,
        snapshots: MutableList<AppQuotaStatusSnapshot>,
        events: MutableList<AppQuotaTriggeredEvent>,
    ) {
        if (rule.quotaHotspotOnly && !isHotspotActive) return
        val quotaBytes = rule.quotaBytes ?: return
        val isMonthly = rule.quotaPeriod.equals("monthly", ignoreCase = true)
        val key = periodKey(isMonthly, nowMs)
        lastActivePeriodKeys[rule.appId] = key
        val scope = if (rule.quotaHotspotOnly) {
            if (isCellularActive) "hotspot_mobile" else "hotspot_wifi"
        } else {
            "all_transports"
        }
        val usageMap = uidUsageByPeriod.getOrPut("${key}_$scope") {
            if (rule.quotaHotspotOnly) {
                queryUidBytes(periodStartMs(isMonthly, nowMs), nowMs, mobileOnly = isCellularActive)
            } else {
                queryCombinedUidBytes(periodStartMs(isMonthly, nowMs), nowMs)
            }
        }
        val uid = resolveUid(rule.appId) ?: return
        val usedBytes = usageMap[uid] ?: 0L
        val level = when {
            usedBytes >= quotaBytes -> 2
            usedBytes >= (quotaBytes * 0.8).toLong() -> 1
            else -> 0
        }
        snapshots += AppQuotaStatusSnapshot(rule = rule, usedBytes = usedBytes, isOverQuota = level == 2)

        val prev = notifiedLevels[rule.appId]
        val prevLevel = if (prev?.first == key) prev.second else 0
        if (level > prevLevel) {
            events += AppQuotaTriggeredEvent(rule = rule, usedBytes = usedBytes, isLimitReached = level == 2)
            if (level == 2 && rule.quotaAction == AppQuotaAction.QUIT) {
                runCatching { activityManager?.killBackgroundProcesses(rule.appId) }
            }
        }
        notifiedLevels[rule.appId] = key to level
    }

    private fun periodStartMs(monthly: Boolean, nowMs: Long = System.currentTimeMillis()): Long {
        val base = Instant.ofEpochMilli(nowMs).atZone(ZoneId.systemDefault()).toLocalDate()
        val date = if (monthly) base.withDayOfMonth(1) else base
        return date.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }

    private fun periodKey(monthly: Boolean, nowMs: Long = System.currentTimeMillis()): String {
        val base = Instant.ofEpochMilli(nowMs).atZone(ZoneId.systemDefault()).toLocalDate()
        return if (monthly) base.withDayOfMonth(1).toString() else base.toString()
    }

    private fun resolveUid(pkg: String): Int? = runCatching {
        if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0)).uid
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getApplicationInfo(pkg, 0).uid
        }
    }.getOrNull()

    @Suppress("DEPRECATION")
    private fun queryCombinedUidBytes(fromMs: Long, toMs: Long): Map<Int, Long> {
        val wifiMap = queryUidBytes(fromMs, toMs, mobileOnly = false)
        val mobileMap = queryUidBytes(fromMs, toMs, mobileOnly = true)
        if (mobileMap.isEmpty()) return wifiMap
        if (wifiMap.isEmpty()) return mobileMap
        val merged = HashMap<Int, Long>(wifiMap)
        for ((uid, bytes) in mobileMap) {
            merged[uid] = (merged[uid] ?: 0L) + bytes
        }
        return merged
    }

    @Suppress("DEPRECATION")
    private fun queryUidBytes(fromMs: Long, toMs: Long, mobileOnly: Boolean): Map<Int, Long> {
        val mgr = statsManager ?: return emptyMap()
        val netType = if (mobileOnly) ConnectivityManager.TYPE_MOBILE else ConnectivityManager.TYPE_WIFI
        val map = HashMap<Int, Long>()
        runCatching {
            val stats = mgr.querySummary(netType, null, fromMs, toMs)
            val bk = NetworkStats.Bucket()
            while (stats.hasNextBucket()) {
                stats.getNextBucket(bk)
                map[bk.uid] = (map[bk.uid] ?: 0L) + bk.rxBytes + bk.txBytes
            }
            stats.close()
        }
        return map
    }
}
