package com.myapps.networkmonitor.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.myapps.networkmonitor.R
import com.myapps.networkmonitor.core.analytics.AnalyticsPeriodReport
import com.myapps.networkmonitor.core.analytics.AnalyticsQuery
import com.myapps.networkmonitor.core.database.NetworkEntity
import com.myapps.networkmonitor.core.database.toQuotaConfig
import com.myapps.networkmonitor.core.model.AnalyticsTimeRange
import com.myapps.networkmonitor.core.model.ConnectionType
import com.myapps.networkmonitor.core.model.NetworkDisplayNameResolver
import com.myapps.networkmonitor.core.model.NetworkQuotaConfig
import com.myapps.networkmonitor.core.model.QuotaPeriodType
import com.myapps.networkmonitor.core.model.SpeedFormatter
import com.myapps.networkmonitor.service.DashboardUiState
import com.myapps.networkmonitor.ui.theme.CrimsonAlert
import com.myapps.networkmonitor.ui.theme.ElectricBlue
import com.myapps.networkmonitor.ui.theme.EmeraldGreen
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

private val ANALYTICS_CONNECTION_FILTERS = listOf(
    ConnectionType.WIFI,
    ConnectionType.MOBILE_DATA,
    ConnectionType.HOTSPOT_CLIENT,
    ConnectionType.ETHERNET,
    ConnectionType.USB_TETHERED,
    ConnectionType.BLUETOOTH_PAN,
)

private val AmberPercentTint = Color(0xFFD97706)

@Composable
fun AnalyticsScreen(
    state: DashboardUiState,
    onQueryAnalytics: (AnalyticsQuery) -> Unit,
    onSaveQuotaConfig: (NetworkQuotaConfig) -> Unit,
    onDeleteNetwork: (String) -> Unit,
    onExportCsv: () -> Unit,
    onExportSqlite: () -> Unit,
) {
    val isAr = state.preferences.appLanguage == "ar"
    val curQuery = state.analyticsQuery
    val selectedNetId = curQuery.networkId
    val selectedEntity = selectedNetId?.let { id -> state.knownNetworks.firstOrNull { it.id == id } }
    val report = state.analyticsReport

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            AnalyticsFilterCard(state, curQuery, isAr, onQueryAnalytics)
        }
        selectedEntity?.let { net ->
            item {
                NetworkQuotaEditorCard(net, onSaveQuotaConfig, onDeleteNetwork)
            }
        }
        item {
            AnalyticsSummaryAndChartCard(state, curQuery, report, isAr, onQueryAnalytics)
        }
        if (report != null && report.networkBreakdown.isNotEmpty() && selectedNetId == null) {
            item {
                NetworkBreakdownCard(report, isAr)
            }
        }
        state.quotaForecast?.let { f ->
            item {
                Card {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Cycle Burn Forecast", style = MaterialTheme.typography.titleMedium)
                        Text("Daily Average: ${SpeedFormatter.formatDataVolume(f.dailyAverageBytes.toLong())}/day")
                        Text("Projected Cycle End: ${SpeedFormatter.formatDataVolume(f.projectedCycleEndBytes)}")
                        f.estimatedDaysUntilExhaustion?.let { days ->
                            Text("Estimated Days Until Quota Limit: ${String.format(Locale.US, "%.1f days", days)}")
                        }
                        Text(
                            if (f.willExceedQuota) "Projected to exceed monthly quota" else "On pace within monthly quota",
                            color = if (f.willExceedQuota) CrimsonAlert else EmeraldGreen,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
        }
        item {
            Card {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Export & Backup", style = MaterialTheme.typography.titleMedium)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onExportCsv, modifier = Modifier.weight(1f)) { Text("Export CSV") }
                        OutlinedButton(onClick = onExportSqlite, modifier = Modifier.weight(1f)) { Text("Backup SQLite") }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AnalyticsFilterCard(
    state: DashboardUiState,
    curQuery: AnalyticsQuery,
    isAr: Boolean,
    onQueryAnalytics: (AnalyticsQuery) -> Unit,
) {
    val selectedNetId = curQuery.networkId
    Card {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Select Network Profile", style = MaterialTheme.typography.titleMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(
                    selected = selectedNetId == null,
                    onClick = { onQueryAnalytics(curQuery.copy(networkId = null)) },
                    label = { Text(stringResource(R.string.analytics_all_networks)) },
                )
                state.knownNetworks.forEach { net ->
                    val activeMatch = state.activeNetwork?.takeIf { it.fingerprintId == net.id }
                    val label = activeMatch?.resolvedDisplayName()
                        ?: NetworkDisplayNameResolver.resolveForStored(
                            userFriendlyName = net.userFriendlyName,
                            ssid = net.ssid,
                            transportWireValue = net.transportType,
                            isHotspot = net.isHotspot,
                            carrierName = net.carrierName,
                        )
                    FilterChip(
                        selected = net.id == selectedNetId,
                        onClick = { onQueryAnalytics(curQuery.copy(networkId = net.id)) },
                        label = { Text(label) },
                    )
                }
            }
            Text("Connection Type", style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(
                    selected = curQuery.connectionType == null,
                    onClick = { onQueryAnalytics(curQuery.copy(connectionType = null)) },
                    label = { Text(stringResource(R.string.analytics_all_types)) },
                )
                ANALYTICS_CONNECTION_FILTERS.forEach { connType ->
                    FilterChip(
                        selected = curQuery.connectionType == connType,
                        onClick = { onQueryAnalytics(curQuery.copy(connectionType = connType)) },
                        label = { Text(if (isAr) connType.displayLabelAr else connType.displayLabelEn) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NetworkQuotaEditorCard(
    net: NetworkEntity,
    onSaveQuotaConfig: (NetworkQuotaConfig) -> Unit,
    onDeleteNetwork: (String) -> Unit,
) {
    val existingCfg = remember(net.id, net.dailyQuotaBytes, net.monthlyQuotaBytes, net.quotaPeriod, net.quotaEnabled, net.billingCycleDay, net.quotaUnit, net.warningThresholdsCsv) {
        net.toQuotaConfig()
    }
    var enabled by remember(net.id, existingCfg.enabled) { mutableStateOf(existingCfg.enabled) }
    var periodType by remember(net.id, existingCfg.periodType) { mutableStateOf(existingCfg.periodType) }
    var unit by remember(net.id, existingCfg.unit) { mutableStateOf(existingCfg.unit) }
    val initialAmount = remember(existingCfg.quotaBytes, unit) {
        val divisor = if (unit == "MB") 1_000_000L else 1_000_000_000L
        ((existingCfg.quotaBytes ?: 0L) / divisor).takeIf { it > 0L }?.toString().orEmpty()
    }
    var amountText by remember(net.id, initialAmount) { mutableStateOf(initialAmount) }
    var billingDay by remember(net.id, existingCfg.billingCycleDay) {
        mutableStateOf(existingCfg.billingCycleDay.toString())
    }
    var thresholdsCsv by remember(net.id, existingCfg.warningThresholdsPct) {
        mutableStateOf(existingCfg.warningThresholdsPct.joinToString(","))
    }

    Card {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.analytics_network_quota_config), style = MaterialTheme.typography.titleMedium)
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.analytics_quota_enabled))
                Switch(checked = enabled, onCheckedChange = { enabled = it })
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(
                    selected = periodType == QuotaPeriodType.DAILY,
                    onClick = { periodType = QuotaPeriodType.DAILY },
                    label = { Text(stringResource(R.string.analytics_quota_period_daily)) },
                )
                FilterChip(
                    selected = periodType == QuotaPeriodType.MONTHLY,
                    onClick = { periodType = QuotaPeriodType.MONTHLY },
                    label = { Text(stringResource(R.string.analytics_quota_period_monthly)) },
                )
                FilterChip(selected = unit == "MB", onClick = { unit = "MB" }, label = { Text("MB") })
                FilterChip(selected = unit == "GB", onClick = { unit = "GB" }, label = { Text("GB") })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = amountText,
                    onValueChange = { amountText = it },
                    label = { Text("Quota ($unit)") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                if (periodType == QuotaPeriodType.MONTHLY) {
                    OutlinedTextField(
                        value = billingDay,
                        onValueChange = { billingDay = it },
                        label = { Text("Reset Day (1..31)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            OutlinedTextField(
                value = thresholdsCsv,
                onValueChange = { thresholdsCsv = it },
                label = { Text(stringResource(R.string.analytics_quota_thresholds)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    val rawVal = amountText.trim().toLongOrNull()
                    val mult = if (unit == "MB") 1_000_000L else 1_000_000_000L
                    val bytes = rawVal?.takeIf { it > 0L }?.times(mult)
                    val parsedThresholds = thresholdsCsv.split(',')
                        .mapNotNull { it.trim().toIntOrNull() }
                        .filter { it in 1..100 }
                        .distinct()
                        .sorted()
                        .ifEmpty { listOf(50, 80, 90, 100) }
                    onSaveQuotaConfig(
                        NetworkQuotaConfig(
                            networkId = net.id,
                            enabled = enabled && bytes != null,
                            quotaBytes = bytes,
                            periodType = periodType,
                            billingCycleDay = (billingDay.toIntOrNull() ?: 1).coerceIn(1, 31),
                            unit = unit,
                            warningThresholdsPct = parsedThresholds,
                        )
                    )
                }) { Text("Save Network Quota") }
                OutlinedButton(onClick = { onDeleteNetwork(net.id) }) { Text("Delete Profile") }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AnalyticsSummaryAndChartCard(
    state: DashboardUiState,
    curQuery: AnalyticsQuery,
    report: AnalyticsPeriodReport?,
    isAr: Boolean,
    onQueryAnalytics: (AnalyticsQuery) -> Unit,
) {
    var customStartStr by remember { mutableStateOf(LocalDate.now().minusDays(7).toString()) }
    var customEndStr by remember { mutableStateOf(LocalDate.now().toString()) }

    Card {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.analytics_period_summary), style = MaterialTheme.typography.titleMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                AnalyticsTimeRange.entries.forEach { range ->
                    FilterChip(
                        selected = curQuery.timeRange == range,
                        onClick = {
                            if (range == AnalyticsTimeRange.CUSTOM) {
                                val (sEpoch, eEpoch) = parseCustomDateBounds(customStartStr, customEndStr)
                                onQueryAnalytics(
                                    curQuery.copy(
                                        timeRange = range,
                                        customStartEpochSec = sEpoch,
                                        customEndEpochSec = eEpoch,
                                    )
                                )
                            } else {
                                onQueryAnalytics(curQuery.copy(timeRange = range))
                            }
                        },
                        label = { Text(if (isAr) range.labelAr else range.labelEn) },
                    )
                }
            }

            if (curQuery.timeRange == AnalyticsTimeRange.CUSTOM) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = customStartStr,
                        onValueChange = { customStartStr = it },
                        label = { Text("Start YYYY-MM-DD") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = customEndStr,
                        onValueChange = { customEndStr = it },
                        label = { Text("End YYYY-MM-DD") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                Button(onClick = {
                    val (sEpoch, eEpoch) = parseCustomDateBounds(customStartStr, customEndStr)
                    onQueryAnalytics(
                        curQuery.copy(
                            timeRange = AnalyticsTimeRange.CUSTOM,
                            customStartEpochSec = sEpoch,
                            customEndEpochSec = eEpoch,
                        )
                    )
                }) { Text(stringResource(R.string.analytics_apply_custom_range)) }
            }

            if (report != null) {
                ReportTotalsHeader(report)
            }

            val bars: List<Triple<String, Long, Long>> = if (report?.preferHourlyGranularity == true && report.hourlySeries.isNotEmpty()) {
                report.hourlySeries.map { Triple(it.hourLabel, it.bytesIn, it.bytesOut) }
            } else {
                val points = report?.dailySeries ?: state.dailyUsageSeries
                points.map { Triple(it.dayLabel, it.bytesIn, it.bytesOut) }
            }

            if (bars.isEmpty()) {
                Text(stringResource(R.string.analytics_no_data), style = MaterialTheme.typography.bodySmall)
            } else {
                StackedUsageBarChart(bars)
                val peak = bars.maxByOrNull { it.second + it.third }
                val peakLabel = if (report?.preferHourlyGranularity == true) "Peak Hour" else "Peak Day"
                Text(
                    "${bars.first().first} → ${bars.last().first}" +
                        (peak?.let { " • $peakLabel: ${SpeedFormatter.formatDataVolume(it.second + it.third)}" } ?: ""),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun ReportTotalsHeader(report: AnalyticsPeriodReport) {
    Text(
        "Total: ${SpeedFormatter.formatDataVolume(report.totalBytes)} • " +
            "↓ ${SpeedFormatter.formatDataVolume(report.totalBytesIn)} • " +
            "↑ ${SpeedFormatter.formatDataVolume(report.totalBytesOut)}",
        fontWeight = FontWeight.SemiBold,
    )
    val deltaBytes = report.deltaVsPreviousBytes
    val deltaPct = report.deltaVsPreviousPct
    if (deltaBytes != null) {
        val sign = if (deltaBytes >= 0L) "+" else "-"
        val pctText = deltaPct?.let { " (${sign}${String.format(Locale.US, "%.1f", kotlin.math.abs(it))}%)" }.orEmpty()
        Text(
            "vs Previous Period: $sign${SpeedFormatter.formatDataVolume(kotlin.math.abs(deltaBytes))}$pctText",
            style = MaterialTheme.typography.bodySmall,
            color = if (deltaBytes > 0L) AmberPercentTint else EmeraldGreen,
        )
    }
    Text(
        "Daily Avg: ${SpeedFormatter.formatDataVolume(report.dailyAverageBytes.toLong())}/day • Quality: ${report.measurementQuality.wireValue}",
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
private fun StackedUsageBarChart(bars: List<Triple<String, Long, Long>>) {
    val dlColor = EmeraldGreen
    val ulColor = ElectricBlue
    val axisColor = MaterialTheme.colorScheme.outlineVariant
    Canvas(modifier = Modifier.fillMaxWidth().height(140.dp)) {
        val maxVal = bars.maxOf { it.second + it.third }.coerceAtLeast(1024L).toFloat()
        val count = bars.size.coerceAtLeast(1)
        val slotW = size.width / count.toFloat()
        val barW = (slotW * 0.7f).coerceAtLeast(4f)
        bars.forEachIndexed { idx, (_, bytesIn, bytesOut) ->
            val total = bytesIn + bytesOut
            val totalH = (total.toFloat() / maxVal) * (size.height - 8f)
            val dlH = if (total > 0L) (bytesIn.toFloat() / total.toFloat()) * totalH else 0f
            val ulH = (totalH - dlH).coerceAtLeast(0f)
            val x = idx * slotW + (slotW - barW) / 2f
            drawRect(dlColor, Offset(x, size.height - dlH), Size(barW, dlH))
            drawRect(ulColor, Offset(x, size.height - dlH - ulH), Size(barW, ulH))
        }
        drawLine(axisColor, Offset(0f, size.height), Offset(size.width, size.height), strokeWidth = 2f)
    }
}

@Composable
private fun NetworkBreakdownCard(report: AnalyticsPeriodReport, isAr: Boolean) {
    Card {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.analytics_top_networks), style = MaterialTheme.typography.titleMedium)
            report.networkBreakdown.forEach { item ->
                val typeLabel = if (isAr) item.connectionType.displayLabelAr else item.connectionType.displayLabelEn
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("${item.displayName} ($typeLabel)", modifier = Modifier.weight(1f))
                    Text(
                        "${SpeedFormatter.formatDataVolume(item.totalBytes)} (${String.format(Locale.US, "%.1f", item.sharePct)}%)",
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
    }
}

private fun parseCustomDateBounds(startStr: String, endStr: String): Pair<Long?, Long?> {
    val zone = ZoneId.systemDefault()
    val sEpoch = runCatching { LocalDate.parse(startStr.trim()).atStartOfDay(zone).toEpochSecond() }.getOrNull()
    val eEpoch = runCatching { LocalDate.parse(endStr.trim()).plusDays(1).atStartOfDay(zone).toEpochSecond() - 1L }.getOrNull()
    return sEpoch to eEpoch
}
