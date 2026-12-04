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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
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
) {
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
                    }
                }
            }
        }
    }
}
