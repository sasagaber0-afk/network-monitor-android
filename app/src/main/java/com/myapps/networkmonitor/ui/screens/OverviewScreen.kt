package com.myapps.networkmonitor.ui.screens

import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.myapps.networkmonitor.core.model.NetworkDisplayNameResolver
import com.myapps.networkmonitor.core.model.NetworkNameAvailabilityReason
import com.myapps.networkmonitor.core.model.SpeedFormatter
import com.myapps.networkmonitor.core.model.StatusTint
import com.myapps.networkmonitor.service.DashboardUiState
import com.myapps.networkmonitor.ui.theme.AmberWarning
import com.myapps.networkmonitor.ui.theme.CrimsonAlert
import com.myapps.networkmonitor.ui.theme.ElectricBlue
import com.myapps.networkmonitor.ui.theme.EmeraldGreen
import com.myapps.networkmonitor.ui.theme.TabularNumberStyle
import java.util.Locale

@Composable
fun OverviewScreen(
    state: DashboardUiState,
    onRequestPermissions: () -> Unit,
    onToggleHotspotOverride: (String, Boolean?) -> Unit,
    onOpenVodafoneTab: () -> Unit,
    onOpenRouterTab: () -> Unit,
    onOpenSetup: () -> Unit = {},
    onOpenUserGuide: () -> Unit = {},
) {
    val unit = state.preferences.speedDisplayUnit
    val net = state.activeNetwork
    val context = LocalContext.current
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!state.hasUsageStatsPermission || !state.hasNotificationsPermission || !state.hasLocationPermission) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Setup Permissions", fontWeight = FontWeight.Bold)
                        Text(
                            "Grant Usage Access (per-app traffic), Notifications (live speed alert), and Location (Wi-Fi SSID) for full parity.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Button(onClick = onRequestPermissions) { Text("Grant Missing Permissions") }
                        OutlinedButton(onClick = onOpenSetup) { Text("Permissions & Setup") }
                    }
                }
            }
        }

        state.visualAlertState.bannerTitle?.let { bannerTitle ->
            item {
                val bg = when (state.visualAlertState.statusTint) {
                    StatusTint.RED -> CrimsonAlert.copy(alpha = 0.2f)
                    StatusTint.ORANGE -> AmberWarning.copy(alpha = 0.2f)
                    StatusTint.NONE -> MaterialTheme.colorScheme.surfaceVariant
                }
                Card(colors = CardDefaults.cardColors(containerColor = bg)) {
                    Column(Modifier.padding(14.dp)) {
                        Text(bannerTitle, fontWeight = FontWeight.Bold)
                        state.visualAlertState.bannerBody?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
        }

        item {
            Card {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Live Throughput", style = MaterialTheme.typography.titleMedium)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Column {
                            Text("Download ↓", style = MaterialTheme.typography.labelMedium, color = EmeraldGreen)
                            Text(
                                SpeedFormatter.format(state.currentDownloadBps, unit),
                                style = TabularNumberStyle.copy(fontSize = 24.sp, color = EmeraldGreen),
                            )
                        }
                        Column {
                            Text("Upload ↑", style = MaterialTheme.typography.labelMedium, color = ElectricBlue)
                            Text(
                                SpeedFormatter.format(state.currentUploadBps, unit),
                                style = TabularNumberStyle.copy(fontSize = 24.sp, color = ElectricBlue),
                            )
                        }
                    }
                    if (state.speedHistory.size >= 2) {
                        val outlineColor = MaterialTheme.colorScheme.outlineVariant
                        Canvas(modifier = Modifier.fillMaxWidth().height(72.dp)) {
                            val maxRate = state.speedHistory.maxOf { maxOf(it.downloadBps, it.uploadBps) }.coerceAtLeast(1024.0)
                            val dlPath = Path()
                            val ulPath = Path()
                            val stepX = size.width / (state.speedHistory.size - 1).coerceAtLeast(1)
                            state.speedHistory.forEachIndexed { idx, s ->
                                val x = idx * stepX
                                val yDl = size.height - ((s.downloadBps / maxRate).toFloat() * size.height)
                                val yUl = size.height - ((s.uploadBps / maxRate).toFloat() * size.height)
                                if (idx == 0) {
                                    dlPath.moveTo(x, yDl)
                                    ulPath.moveTo(x, yUl)
                                } else {
                                    dlPath.lineTo(x, yDl)
                                    ulPath.lineTo(x, yUl)
                                }
                            }
                            drawPath(dlPath, color = EmeraldGreen, style = Stroke(width = 4f))
                            drawPath(ulPath, color = ElectricBlue, style = Stroke(width = 3f))
                            drawLine(
                                color = outlineColor,
                                start = Offset(0f, size.height),
                                end = Offset(size.width, size.height),
                                strokeWidth = 1f,
                            )
                        }
                    }
                }
            }
        }

        item {
            Card {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Active Network & Quota", style = MaterialTheme.typography.titleMedium)
                    val networkDisplay = net?.resolvedDisplayName() ?: "Disconnected"
                    Text("Network: $networkDisplay (${net?.transportType?.name ?: "—"})")
                    Text("Gateway: ${net?.gatewayIp ?: "—"} • Subnet: ${net?.subnetCidr ?: "—"}")
                    if (net != null) {
                        val hint = NetworkDisplayNameResolver.unavailabilityHint(net.nameUnavailableReason, Build.VERSION.SDK_INT)
                        if (hint != null) {
                            Text(
                                text = hint,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.secondary,
                            )
                            if (net.nameUnavailableReason == NetworkNameAvailabilityReason.LOCATION_SERVICES_DISABLED) {
                                OutlinedButton(onClick = {
                                    runCatching {
                                        context.startActivity(
                                            Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
                                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                        )
                                    }
                                }) { Text("Enable Location Services") }
                            } else if (net.nameUnavailableReason == NetworkNameAvailabilityReason.PERMISSION_DENIED) {
                                OutlinedButton(onClick = onOpenSetup) { Text("Open Permissions & Setup") }
                            }
                        }
                    }
                    Text("Today: ↓ ${SpeedFormatter.formatDataVolume(state.todayBytesIn)}  ↑ ${SpeedFormatter.formatDataVolume(state.todayBytesOut)}")
                    Text("Cycle Used: ${SpeedFormatter.formatDataVolume(state.cycleUsedBytes)}" +
                        (state.cycleQuotaLimitBytes?.let { " / ${SpeedFormatter.formatDataVolume(it)}" } ?: ""))
                    state.cycleQuotaLimitBytes?.takeIf { it > 0L }?.let { lim ->
                        val frac = (state.cycleUsedBytes.toFloat() / lim.toFloat()).coerceIn(0f, 1f)
                        Spacer(Modifier.height(4.dp))
                        LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth())
                    }
                    if (net != null) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            AssistChip(
                                onClick = {
                                    val nextOverride = if (net.isHotspot) false else true
                                    onToggleHotspotOverride(net.fingerprintId, nextOverride)
                                },
                                label = { Text(if (net.isHotspot) "Hotspot: ${net.confidence.name}" else "Fixed LAN / Wi-Fi") },
                            )
                            AssistChip(
                                onClick = {},
                                label = { Text("VPN Guard: ${state.vodafoneState.gatewayConfig.mode.arabicLabel}") },
                            )
                        }
                    }
                }
            }
        }

        item {
            Card {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Ana Vodafone & Router Quick Summary", style = MaterialTheme.typography.titleMedium)
                    val remData = (state.vodafoneEffectiveDataBytes ?: state.vodafoneState.metadata.remainingDataBytes)
                        ?.let { SpeedFormatter.formatDataVolume(it) } ?: "Not synced"
                    val bal = state.vodafoneState.metadata.balanceAmount
                        ?.let { "${String.format(Locale.US, "%.2f", it)} ${state.vodafoneState.metadata.balanceCurrency}" } ?: "—"
                    Text("Vodafone Data: $remData • Balance: $bal")
                    state.routerSnapshot?.let { r ->
                        Text("Router ${r.modelName} (${r.networkTypeLabel}): ${r.wifiClientCount} clients • RSRP ${r.rsrpDbm ?: "—"} dBm")
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onOpenVodafoneTab, modifier = Modifier.weight(1f)) { Text("Open Vodafone") }
                        OutlinedButton(onClick = onOpenRouterTab, modifier = Modifier.weight(1f)) { Text("Open Router") }
                    }
                    OutlinedButton(onClick = onOpenUserGuide, modifier = Modifier.fillMaxWidth()) {
                        Text("User Guide • دليل الاستخدام")
                    }
                }
            }
        }
    }
}
