package com.myapps.networkmonitor.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.myapps.networkmonitor.core.model.AppQuotaAction
import com.myapps.networkmonitor.core.model.AppRuleRecord
import com.myapps.networkmonitor.core.model.LiveAppTraffic
import com.myapps.networkmonitor.core.model.SpeedFormatter
import com.myapps.networkmonitor.core.model.VodafoneGatewayMode
import com.myapps.networkmonitor.service.DashboardUiState

private data class MergedAppRow(
    val appId: String,
    val displayName: String,
    val live: LiveAppTraffic?,
    val rule: AppRuleRecord?,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AppsAndVpnScreen(
    state: DashboardUiState,
    onToggleVpn: (Boolean) -> Unit,
    onToggleProxy: (Boolean) -> Unit,
    onSetGuardMode: (VodafoneGatewayMode) -> Unit,
    onAddBlockedDomain: (String) -> Unit,
    onRemoveBlockedDomain: (String) -> Unit,
    onToggleAppBlocked: (appId: String, displayName: String, blocked: Boolean) -> Unit,
    onSetAppLimit: (appId: String, displayName: String, limitBps: Long?) -> Unit,
    onSetGlobalLimit: (Long?) -> Unit,
    onSetAppQuota: (
        appId: String,
        displayName: String,
        quotaMb: Long?,
        period: String,
        action: AppQuotaAction,
        slowBps: Long?,
    ) -> Unit,
) {
    var quotaTarget by remember { mutableStateOf<MergedAppRow?>(null) }
    val unit = state.preferences.speedDisplayUnit
    val vpn = state.vpnSnapshot
    val mergedApps = remember(state.liveApps, state.appRules) {
        val rulesMap = state.appRules.associateBy { it.appId }
        val seen = linkedSetOf<String>()
        val list = mutableListOf<MergedAppRow>()
        for (app in state.liveApps) {
            seen += app.appId
            list += MergedAppRow(app.appId, app.displayName, app, rulesMap[app.appId])
        }
        for (rule in state.appRules) {
            if (rule.appId !in seen) {
                list += MergedAppRow(rule.appId, rule.displayName, null, rule)
            }
        }
        list
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Card {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f).padding(end = 8.dp)) {
                            Text("Local VPN Firewall & Traffic Guard", style = MaterialTheme.typography.titleMedium)
                            Text(
                                if (vpn.isRunning) "VPN Active • Blocked ${vpn.blockedPacketsCount} pkts"
                                else "VPN Stopped (enable for per-app block, throttle & SNI filter)",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Switch(checked = vpn.isRunning, onCheckedChange = onToggleVpn)
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            if (vpn.proxyPort != null) "Local HTTP Proxy Active (127.0.0.1:${vpn.proxyPort})"
                            else "Local HTTP Proxy (:18890)",
                            modifier = Modifier.weight(1f).padding(end = 8.dp),
                        )
                        Switch(checked = vpn.proxyPort != null, onCheckedChange = onToggleProxy)
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        VodafoneGatewayMode.entries.forEach { mode ->
                            FilterChip(
                                selected = state.vodafoneState.gatewayConfig.mode == mode,
                                onClick = { onSetGuardMode(mode) },
                                label = { Text(mode.arabicLabel) },
                            )
                        }
                    }
                }
            }
        }

        item {
            Card {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Global Speed Limiter (local VPN relay)", fontWeight = FontWeight.Bold)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf<Pair<String, Long?>>(
                            "Off" to null,
                            "256 KB/s" to 256_000L,
                            "512 KB/s" to 512_000L,
                            "1 MB/s" to 1_000_000L,
                            "2 MB/s" to 2_000_000L,
                        ).forEach { (label, bps) ->
                            FilterChip(
                                selected = vpn.globalSpeedLimitBps == bps,
                                onClick = { onSetGlobalLimit(bps) },
                                label = { Text(label) },
                            )
                        }
                    }
                    if (vpn.isRunning && (vpn.globalSpeedLimitBps != null || vpn.packageRateLimitsBps.isNotEmpty() || vpn.blockedPackages.isNotEmpty())) {
                        Text(
                            "Relay ↓ ${SpeedFormatter.format(vpn.tunnelDownloadBps.toDouble(), unit)} • " +
                                "↑ ${SpeedFormatter.format(vpn.tunnelUploadBps.toDouble(), unit)} • " +
                                "TCP ${vpn.activeTcpFlows} / UDP ${vpn.activeUdpFlows} • QUIC drops ${vpn.quicDrops}" +
                                (if (vpn.isDraining) " • Draining…" else ""),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }

        item {
            var domainInput by remember { mutableStateOf("") }
            val customDomains = state.vodafoneState.gatewayConfig.customBlockedDomains
            Card {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Custom VPN Blocked Domains (${customDomains.size})", fontWeight = FontWeight.Bold)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = domainInput,
                            onValueChange = { domainInput = it },
                            label = { Text("Domain (e.g. youtube.com)") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        Button(onClick = {
                            if (domainInput.isNotBlank()) {
                                onAddBlockedDomain(domainInput.trim())
                                domainInput = ""
                            }
                        }) { Text("Block") }
                    }
                    if (customDomains.isNotEmpty()) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            customDomains.forEach { dom ->
                                InputChip(
                                    selected = true,
                                    onClick = { onRemoveBlockedDomain(dom) },
                                    label = { Text("$dom ×") },
                                )
                            }
                        }
                    }
                }
            }
        }

        item {
            Text(
                "Per-App Network Activity & Controls (${mergedApps.size})",
                style = MaterialTheme.typography.titleMedium,
            )
        }

        if (mergedApps.isEmpty()) {
            item {
                Card {
                    Column(Modifier.fillMaxWidth().padding(16.dp)) {
                        Text(
                            "No per-app stats collected yet. Grant Usage Access permission or start Local VPN Guard to capture per-app traffic.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        } else {
            items(mergedApps, key = { it.appId }) { row ->
                val isBlocked = row.rule?.hotspotShieldBlocked == true
                val curLimit = row.rule?.downloadLimitBps
                Card {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Column(Modifier.weight(1f)) {
                                Text(row.displayName, fontWeight = FontWeight.Bold)
                                Text(row.appId, style = MaterialTheme.typography.bodySmall)
                            }
                            Switch(
                                checked = isBlocked,
                                onCheckedChange = { checked -> onToggleAppBlocked(row.appId, row.displayName, checked) },
                            )
                        }
                        row.live?.let { live ->
                            val sessTotal = SpeedFormatter.formatDataVolume(live.sessionBytesIn + live.sessionBytesOut)
                            Text(
                                "↓ ${SpeedFormatter.format(live.downloadRateBps, unit)} • " +
                                    "↑ ${SpeedFormatter.format(live.uploadRateBps, unit)} • Total $sessTotal",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        val presets = listOf<Pair<String, Long?>>(
                            "Unlimited" to null,
                            "256 KB/s" to 256_000L,
                            "512 KB/s" to 512_000L,
                            "1 MB/s" to 1_000_000L,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            presets.forEach { (label, capBps) ->
                                FilterChip(
                                    selected = curLimit == capBps,
                                    onClick = { onSetAppLimit(row.appId, row.displayName, capBps) },
                                    label = { Text(label) },
                                )
                            }
                        }
                        row.rule?.quotaBytes?.let { qb ->
                            Text(
                                "Quota: ${qb / 1_048_576L} MB (${row.rule?.quotaPeriod})",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        OutlinedButton(onClick = { quotaTarget = row }) { Text("Set Quota") }
                    }
                }
            }
        }
    }

    quotaTarget?.let { target ->
        var mbText by remember(target.appId) {
            mutableStateOf(target.rule?.quotaBytes?.let { (it / 1_048_576L).toString() }.orEmpty())
        }
        var monthly by remember(target.appId) { mutableStateOf(target.rule?.quotaPeriod == "monthly") }
        AlertDialog(
            onDismissRequest = { quotaTarget = null },
            title = { Text("Quota: ${target.displayName}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = mbText,
                        onValueChange = { mbText = it.filter { c -> c.isDigit() } },
                        label = { Text("Quota (MB)") },
                        singleLine = true,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(selected = !monthly, onClick = { monthly = false }, label = { Text("Daily") })
                        FilterChip(selected = monthly, onClick = { monthly = true }, label = { Text("Monthly") })
                    }
                    Text("When the quota is reached the app is blocked until the period resets.", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val mb = mbText.toLongOrNull()
                    onSetAppQuota(
                        target.appId,
                        target.displayName,
                        mb,
                        if (monthly) "monthly" else "daily",
                        AppQuotaAction.QUIT,
                        null,
                    )
                    quotaTarget = null
                }) { Text("Save") }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = {
                        onSetAppQuota(target.appId, target.displayName, null, "daily", AppQuotaAction.NOTIFY, null)
                        quotaTarget = null
                    }) { Text("Clear") }
                    TextButton(onClick = { quotaTarget = null }) { Text("Cancel") }
                }
            },
        )
    }
}
