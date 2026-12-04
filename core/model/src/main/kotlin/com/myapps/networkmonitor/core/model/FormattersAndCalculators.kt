package com.myapps.networkmonitor.core.model

import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object SpeedFormatter {
    fun format(bytesPerSec: Double, format: SpeedUnitFormat = SpeedUnitFormat.DECIMAL): String {
        if (!bytesPerSec.isFinite() || bytesPerSec < 0.0) return "-- B/s"
        if (bytesPerSec == 0.0) return "0 B/s"

        val divisor = if (format == SpeedUnitFormat.DECIMAL) 1000.0 else 1024.0
        val kUnit = if (format == SpeedUnitFormat.DECIMAL) "KB/s" else "KiB/s"
        val mUnit = if (format == SpeedUnitFormat.DECIMAL) "MB/s" else "MiB/s"
        val gUnit = if (format == SpeedUnitFormat.DECIMAL) "GB/s" else "GiB/s"

        return when {
            bytesPerSec < divisor -> "${bytesPerSec.toLong()} B/s"
            bytesPerSec < divisor * divisor -> String.format(Locale.US, "%.1f %s", bytesPerSec / divisor, kUnit)
            bytesPerSec < divisor * divisor * divisor ->
                String.format(Locale.US, "%.1f %s", bytesPerSec / (divisor * divisor), mUnit)
            else -> String.format(Locale.US, "%.2f %s", bytesPerSec / (divisor * divisor * divisor), gUnit)
        }
    }

    fun format(bytesPerSec: Double, displayUnit: SpeedDisplayUnit): String = when (displayUnit) {
        SpeedDisplayUnit.BYTES_PER_SECOND -> format(bytesPerSec, SpeedUnitFormat.DECIMAL)
        SpeedDisplayUnit.BITS_PER_SECOND -> {
            if (!bytesPerSec.isFinite() || bytesPerSec < 0.0) {
                "-- bps"
            } else {
                val bits = bytesPerSec * 8.0
                when {
                    bits == 0.0 -> "0 bps"
                    bits < 1_000.0 -> "${bits.toLong()} bps"
                    bits < 1_000_000.0 -> String.format(Locale.US, "%.1f Kbps", bits / 1_000.0)
                    bits < 1_000_000_000.0 -> String.format(Locale.US, "%.1f Mbps", bits / 1_000_000.0)
                    else -> String.format(Locale.US, "%.2f Gbps", bits / 1_000_000_000.0)
                }
            }
        }
    }

    fun formatFixedSlot(
        bytesPerSec: Double,
        displayUnit: SpeedDisplayUnit = SpeedDisplayUnit.BYTES_PER_SECOND,
    ): String = when (displayUnit) {
        SpeedDisplayUnit.BYTES_PER_SECOND -> formatFixedSlotRate(bytesPerSec, "B/s", "KB/s", "MB/s", "GB/s")
        SpeedDisplayUnit.BITS_PER_SECOND -> {
            val bits = if (bytesPerSec.isFinite() && bytesPerSec >= 0.0) bytesPerSec * 8.0 else -1.0
            formatFixedSlotRate(bits, "bps", "Kbps", "Mbps", "Gbps")
        }
    }

    private fun formatFixedSlotRate(
        value: Double,
        unit0: String,
        unitK: String,
        unitM: String,
        unitG: String,
    ): String {
        val raw = when {
            !value.isFinite() || value < 0.0 -> "-- $unit0"
            value < 999.5 -> String.format(Locale.US, "%.0f %s", value, unit0)
            value < 99_950.0 -> String.format(Locale.US, "%.1f %s", value / 1_000.0, unitK)
            value < 999_500.0 -> String.format(Locale.US, "%.0f %s", value / 1_000.0, unitK)
            value < 99_950_000.0 -> String.format(Locale.US, "%.1f %s", value / 1_000_000.0, unitM)
            value < 999_500_000.0 -> String.format(Locale.US, "%.0f %s", value / 1_000_000.0, unitM)
            value < 9_995_000_000.0 -> String.format(Locale.US, "%.2f %s", value / 1_000_000_000.0, unitG)
            value < 99_950_000_000.0 -> String.format(Locale.US, "%.1f %s", value / 1_000_000_000.0, unitG)
            else -> String.format(Locale.US, "%.0f %s", min(999.0, value / 1_000_000_000.0), unitG)
        }
        return if (raw.length >= 9) raw else raw.padStart(9, ' ')
    }

    fun formatFixedQuotaSlot(percentage: Double): String {
        val clamped = percentage.roundToInt().coerceIn(0, 999)
        return "(${clamped.toString().padStart(3, ' ')})"
    }

    fun formatFixedPingSlot(milliseconds: Double?): String {
        if (milliseconds == null || !milliseconds.isFinite() || milliseconds < 0.0) return " -- ms"
        val clamped = milliseconds.roundToInt().coerceIn(0, 999)
        val raw = "${clamped}ms"
        return if (raw.length >= 6) raw else raw.padStart(6, ' ')
    }

    fun formatFixedRemainingSlot(bytes: Long?): String {
        if (bytes == null) return "  -- G"
        val d = bytes.coerceAtLeast(0L).toDouble()
        val raw = when {
            bytes <= 0L -> "0B"
            d < 999.5 -> "${bytes}B"
            d < 999_500.0 -> String.format(Locale.US, "%.0fK", d / 1_000.0)
            d < 999_500_000.0 -> String.format(Locale.US, "%.0fM", d / 1_000_000.0)
            d < 99_950_000_000.0 -> String.format(Locale.US, "%.1fG", d / 1_000_000_000.0)
            d < 999_500_000_000.0 -> String.format(Locale.US, "%.0fG", d / 1_000_000_000.0)
            else -> {
                val tb = d / 1_000_000_000_000.0
                if (tb < 99.95) String.format(Locale.US, "%.1fT", tb)
                else String.format(Locale.US, "%.0fT", min(999.0, tb))
            }
        }
        return if (raw.length >= 6) raw.take(6) else raw.padStart(6, ' ')
    }

    fun formatDataVolume(bytes: Long, format: SpeedUnitFormat = SpeedUnitFormat.DECIMAL): String {
        val safeBytes = bytes.coerceAtLeast(0L)
        val divisor = if (format == SpeedUnitFormat.DECIMAL) 1000.0 else 1024.0
        val doubleBytes = safeBytes.toDouble()
        val kUnit = if (format == SpeedUnitFormat.DECIMAL) "KB" else "KiB"
        val mUnit = if (format == SpeedUnitFormat.DECIMAL) "MB" else "MiB"
        val gUnit = if (format == SpeedUnitFormat.DECIMAL) "GB" else "GiB"
        return when {
            doubleBytes < divisor -> "$safeBytes B"
            doubleBytes < divisor * divisor -> String.format(Locale.US, "%.1f %s", doubleBytes / divisor, kUnit)
            doubleBytes < divisor * divisor * divisor ->
                String.format(Locale.US, "%.1f %s", doubleBytes / (divisor * divisor), mUnit)
            else -> String.format(Locale.US, "%.2f %s", doubleBytes / (divisor * divisor * divisor), gUnit)
        }
    }
}

object BillingCycleCalculator {
    fun cycleStartEpochSec(nowEpochSec: Long, billingDay: Int, zoneId: ZoneId = ZoneId.systemDefault()): Long {
        val clampedDay = billingDay.coerceIn(1, 31)
        val zdt = Instant.ofEpochSecond(nowEpochSec).atZone(zoneId)
        val currYm = YearMonth.of(zdt.year, zdt.month)
        val effectiveThisMonth = min(clampedDay, currYm.lengthOfMonth())

        val startDate: LocalDate = if (zdt.dayOfMonth >= effectiveThisMonth) {
            currYm.atDay(effectiveThisMonth)
        } else {
            val prevYm = currYm.minusMonths(1)
            prevYm.atDay(min(clampedDay, prevYm.lengthOfMonth()))
        }
        return startDate.atStartOfDay(zoneId).toEpochSecond()
    }

    fun nextResetEpochSec(nowEpochSec: Long, billingDay: Int, zoneId: ZoneId = ZoneId.systemDefault()): Long {
        val clampedDay = billingDay.coerceIn(1, 31)
        val startEpoch = cycleStartEpochSec(nowEpochSec, clampedDay, zoneId)
        val startDate = Instant.ofEpochSecond(startEpoch).atZone(zoneId).toLocalDate()
        val nextYm = YearMonth.from(startDate).plusMonths(1)
        return nextYm.atDay(min(clampedDay, nextYm.lengthOfMonth())).atStartOfDay(zoneId).toEpochSecond()
    }
}

data class BurnForecast(
    val dailyBurnBytesPerDay: Double,
    val daysUntilDepletion: Double?,
    val daysUntilReset: Int,
    val willExceedBeforeReset: Boolean,
)

object BurnForecastCalculator {
    fun calculate(
        effectiveCycleUsedBytes: Long,
        monthlyQuotaBytes: Long,
        cycleStartEpochSec: Long,
        nextResetEpochSec: Long,
        nowEpochSec: Long,
    ): BurnForecast {
        val daysUntilReset = max(1, ceil(max(0L, nextResetEpochSec - nowEpochSec) / 86_400.0).toInt())
        val elapsedDays = max(1.0 / 24.0, (nowEpochSec - cycleStartEpochSec) / 86_400.0)
        val dailyBurn = effectiveCycleUsedBytes.coerceAtLeast(0L) / elapsedDays

        if (monthlyQuotaBytes > 0 && effectiveCycleUsedBytes >= monthlyQuotaBytes) {
            return BurnForecast(dailyBurn, 0.0, daysUntilReset, willExceedBeforeReset = true)
        }
        if (effectiveCycleUsedBytes <= 0 || dailyBurn <= 0.0 || monthlyQuotaBytes <= 0) {
            return BurnForecast(dailyBurn, null, daysUntilReset, willExceedBeforeReset = false)
        }
        val remaining = (monthlyQuotaBytes - effectiveCycleUsedBytes).coerceAtLeast(0L)
        val daysLeft = remaining / dailyBurn
        return BurnForecast(
            dailyBurnBytesPerDay = dailyBurn,
            daysUntilDepletion = daysLeft,
            daysUntilReset = daysUntilReset,
            willExceedBeforeReset = daysLeft < daysUntilReset.toDouble(),
        )
    }
}

data class DailyQuotaBudget(
    val dailyAllowanceBytes: Long,
    val todayUsedBytes: Long,
    val daysRemaining: Int,
    val isWithinBudget: Boolean,
    val varianceBytes: Long,
    val summaryText: String,
)

data class EffectiveQuotaSnapshot(
    val effectiveQuotaBytes: Long?,
    val effectiveUsedBytes: Long,
    val effectiveRemainingBytes: Long?,
    val usageRatio: Double,
    val macCycleUsedBytes: Long,
    val routerCycleUsedBytes: Long,
    val isUsingIspBalance: Boolean,
    val isUsingRouterUpnp: Boolean,
    val dailyBudget: DailyQuotaBudget?,
    val shouldActivateAutoSaver: Boolean,
    val autoSaverThresholdPercent: Int,
    val ispSyncEnabled: Boolean,
    val ispLastSyncAtEpochSec: Long?,
    val ispLastStatus: String?,
    val todayDeviceBytesIn: Long,
    val todayDeviceBytesOut: Long,
)

object EffectiveQuotaCalculator {
    fun compute(
        monthlyQuotaBytes: Long?,
        billingDay: Int,
        deviceCycleUsedBytes: Long,
        deviceTodayInBytes: Long,
        deviceTodayOutBytes: Long,
        routerAccumulatedCycleBytes: Long,
        routerCycleStartEpochSec: Long?,
        upnpEnabled: Boolean,
        calibratedRemainingBytes: Long?,
        calibratedAtEpochSec: Long?,
        baselineDeviceCycleBytes: Long,
        baselineRouterCycleBytes: Long,
        autoSaverEnabled: Boolean,
        autoSaverThresholdPct: Int,
        ispSyncEnabled: Boolean,
        ispLastSyncAtEpochSec: Long?,
        ispLastStatus: String?,
        routerTodayUsedBytes: Long? = null,
        nowEpochSec: Long = Instant.now().epochSecond,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): EffectiveQuotaSnapshot {
        val cycleStartEpoch = BillingCycleCalculator.cycleStartEpochSec(nowEpochSec, billingDay, zoneId)
        val routerCycleUsed = if (routerCycleStartEpochSec == cycleStartEpoch) {
            routerAccumulatedCycleBytes.coerceAtLeast(0L)
        } else {
            0L
        }
        val isUsingRouterUpnp = upnpEnabled && routerCycleUsed > 0L

        val effectiveQuota: Long?
        val effectiveUsed: Long
        val effectiveRemaining: Long?
        val isUsingIsp: Boolean

        if (calibratedRemainingBytes != null && calibratedAtEpochSec != null && calibratedAtEpochSec >= cycleStartEpoch) {
            val deviceDelta = (deviceCycleUsedBytes - baselineDeviceCycleBytes).coerceAtLeast(0L)
            val routerDelta = (routerCycleUsed - baselineRouterCycleBytes).coerceAtLeast(0L)
            val liveDelta = max(deviceDelta, routerDelta)
            val rem = (calibratedRemainingBytes - liveDelta).coerceAtLeast(0L)
            val quota = max(monthlyQuotaBytes ?: (calibratedRemainingBytes + liveDelta), rem)
            effectiveQuota = quota
            effectiveRemaining = rem
            effectiveUsed = (quota - rem).coerceAtLeast(0L)
            isUsingIsp = true
        } else {
            isUsingIsp = false
            effectiveUsed = max(deviceCycleUsedBytes.coerceAtLeast(0L), routerCycleUsed)
            effectiveQuota = monthlyQuotaBytes
            effectiveRemaining = monthlyQuotaBytes?.let { (it - effectiveUsed).coerceAtLeast(0L) }
        }

        val usageRatio = if (effectiveQuota != null && effectiveQuota > 0L) {
            min(1.2, effectiveUsed.toDouble() / effectiveQuota.toDouble())
        } else {
            0.0
        }

        val deviceTodayTotal = (deviceTodayInBytes + deviceTodayOutBytes).coerceAtLeast(0L)
        val dailyBudget = if (effectiveRemaining != null && effectiveQuota != null && effectiveQuota > 0L) {
            val nextResetEpoch = BillingCycleCalculator.nextResetEpochSec(nowEpochSec, billingDay, zoneId)
            val todayDate = Instant.ofEpochSecond(nowEpochSec).atZone(zoneId).toLocalDate()
            val resetDate = Instant.ofEpochSecond(nextResetEpoch).atZone(zoneId).toLocalDate()
            val daysRemaining = max(1, ChronoUnit.DAYS.between(todayDate, resetDate).toInt())
            val budgetTodayUsed = if (isUsingRouterUpnp && (routerTodayUsedBytes ?: 0L) > 0L) {
                max(deviceTodayTotal, routerTodayUsedBytes ?: 0L)
            } else {
                deviceTodayTotal
            }
            val allowance = (effectiveRemaining + budgetTodayUsed) / daysRemaining.toLong()
            val within = budgetTodayUsed <= allowance
            val variance = if (within) allowance - budgetTodayUsed else budgetTodayUsed - allowance
            val allowanceStr = SpeedFormatter.formatDataVolume(allowance)
            val todayStr = SpeedFormatter.formatDataVolume(budgetTodayUsed)
            val summary = if (within) {
                "Daily Budget: $allowanceStr • Today: $todayStr (Safe ✅)"
            } else {
                "Daily Budget: $allowanceStr • Today: $todayStr (+${SpeedFormatter.formatDataVolume(variance)} Over ⚠️)"
            }
            DailyQuotaBudget(allowance, budgetTodayUsed, daysRemaining, within, variance, summary)
        } else {
            null
        }

        val clampedPct = autoSaverThresholdPct.coerceIn(5, 50)
        val shouldActivateAutoSaver = autoSaverEnabled &&
            effectiveQuota != null &&
            effectiveQuota > 0L &&
            effectiveRemaining != null &&
            ((effectiveRemaining.toDouble() / effectiveQuota.toDouble()) * 100.0) <= clampedPct.toDouble()

        return EffectiveQuotaSnapshot(
            effectiveQuotaBytes = effectiveQuota,
            effectiveUsedBytes = effectiveUsed,
            effectiveRemainingBytes = effectiveRemaining,
            usageRatio = usageRatio,
            macCycleUsedBytes = deviceCycleUsedBytes,
            routerCycleUsedBytes = routerCycleUsed,
            isUsingIspBalance = isUsingIsp,
            isUsingRouterUpnp = isUsingRouterUpnp,
            dailyBudget = dailyBudget,
            shouldActivateAutoSaver = shouldActivateAutoSaver,
            autoSaverThresholdPercent = clampedPct,
            ispSyncEnabled = ispSyncEnabled,
            ispLastSyncAtEpochSec = ispLastSyncAtEpochSec,
            ispLastStatus = ispLastStatus,
            todayDeviceBytesIn = deviceTodayInBytes,
            todayDeviceBytesOut = deviceTodayOutBytes,
        )
    }
}
