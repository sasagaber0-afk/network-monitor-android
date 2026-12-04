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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.myapps.networkmonitor.core.model.BandwidthHistoryRange
import com.myapps.networkmonitor.core.model.NetworkDisplayNameResolver
import com.myapps.networkmonitor.core.model.SpeedFormatter
import com.myapps.networkmonitor.service.DashboardUiState
import com.myapps.networkmonitor.ui.theme.CrimsonAlert
import com.myapps.networkmonitor.ui.theme.ElectricBlue
import com.myapps.networkmonitor.ui.theme.EmeraldGreen
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AnalyticsScreen(
    state: DashboardUiState,
    onSelectNetwork: (String, Int) -> Unit,
    onSetMonthlyQuota: (networkId: String, quotaGb: Long?, billingDay: Int) -> Unit,
    onDeleteNetwork: (String) -> Unit,
    onExportCsv: () -> Unit,
    onExportSqlite: () -> Unit,
) {
    var selectedNetId by remember(state.activeNetwork?.fingerprintId, state.knownNetworks) {
        mutableStateOf(state.activeNetwork?.fingerprintId ?: state.knownNetworks.firstOrNull()?.id)
    }
    var selectedRange by remember { mutableStateOf(BandwidthHistoryRange.DAYS_30) }
    val selectedEntity = state.knownNetworks.firstOrNull { it.id == selectedNetId }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (state.knownNetworks.isNotEmpty()) {
            item {
                Card {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Select Network Profile", style = MaterialTheme.typography.titleMedium)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            state.knownNetworks.forEach { net ->
                                val activeMatch = state.activeNetwork?.takeIf { it.fingerprintId == net.id }
                                val label = activeMatch?.resolvedDisplayName()
                                    ?: NetworkDisplayNameResolver.resolveForStored(
                                        userFriendlyName = net.userFriendlyName,
                                        ssid = net.ssid,
                                        transportWireValue = net.transportType,
                                        isHotspot = net.isHotspot,
                                    )
                                FilterChip(
                                    selected = net.id == selectedNetId,
                                    onClick = {
                                        selectedNetId = net.id
                                        onSelectNetwork(net.id, selectedRange.days ?: 1)
                                    },
                                    label = { Text(label) },
                                )
                            }
                        }
                        selectedEntity?.let { net ->
                            var quotaGb by remember(net.id, net.monthlyQuotaBytes) {
                                mutableStateOf(((net.monthlyQuotaBytes ?: 0L) / 1_000_000_000L).takeIf { it > 0L }?.toString().orEmpty())
                            }
                            var billingDay by remember(net.id, net.billingCycleDay) {
                                mutableStateOf(net.billingCycleDay.toString())
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = quotaGb,
                                    onValueChange = { quotaGb = it },
                                    label = { Text("Monthly Quota (GB)") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                                OutlinedTextField(
                                    value = billingDay,
                                    onValueChange = { billingDay = it },
                                    label = { Text("Reset Day (1..31)") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = {
                                    onSetMonthlyQuota(net.id, quotaGb.toLongOrNull(), billingDay.toIntOrNull() ?: 1)
                                }) { Text("Save Network Quota") }
                                OutlinedButton(onClick = { onDeleteNetwork(net.id) }) { Text("Delete Profile") }
                            }
                        }
                    }
                }
            }
        }

        item {
            Card {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Daily Data Usage (${selectedRange.label})", style = MaterialTheme.typography.titleMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        BandwidthHistoryRange.entries.forEach { range ->
                            FilterChip(
                                selected = selectedRange == range,
                                onClick = {
                                    selectedRange = range
                                    selectedNetId?.let { id -> onSelectNetwork(id, range.days ?: 1) }
                                },
                                label = { Text(range.label) },
                            )
                        }
                    }
                    val points = state.dailyUsageSeries
                    if (points.isEmpty()) {
                        Text("No daily usage buckets recorded yet for this network.", style = MaterialTheme.typography.bodySmall)
                    } else {
                        val barColor = ElectricBlue
                        val axisColor = MaterialTheme.colorScheme.outlineVariant
                        Canvas(modifier = Modifier.fillMaxWidth().height(140.dp)) {
                            val maxVal = points.maxOf { it.totalBytes }.coerceAtLeast(1024L).toFloat()
                            val count = points.size.coerceAtLeast(1)
                            val slotW = size.width / count.toFloat()
                            val barW = (slotW * 0.7f).coerceAtLeast(4f)
                            points.forEachIndexed { idx, pt ->
                                val barH = (pt.totalBytes.toFloat() / maxVal) * (size.height - 8f)
                                val x = idx * slotW + (slotW - barW) / 2f
                                drawRect(
                                    color = barColor,
                                    topLeft = Offset(x, size.height - barH),
                                    size = Size(barW, barH),
                                )
                            }
                            drawLine(
                                color = axisColor,
                                start = Offset(0f, size.height),
                                end = Offset(size.width, size.height),
                                strokeWidth = 2f,
                            )
                        }
                        Text(
                            "${points.first().dayLabel} → ${points.last().dayLabel} • Peak Day: " +
                                SpeedFormatter.formatDataVolume(points.maxOf { it.totalBytes }),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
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
