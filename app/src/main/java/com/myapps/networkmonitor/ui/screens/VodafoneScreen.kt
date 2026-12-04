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
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.myapps.networkmonitor.core.model.SpeedFormatter
import com.myapps.networkmonitor.core.model.VodafoneCompanionConfig
import com.myapps.networkmonitor.core.model.VodafoneGatewayMode
import com.myapps.networkmonitor.core.model.VodafoneGuardConfig
import com.myapps.networkmonitor.service.DashboardUiState
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VodafoneScreen(
    state: DashboardUiState,
    onOpenWebPortalLogin: () -> Unit,
    onImportCurlText: (String) -> Unit,
    onLaunchHarPicker: () -> Unit,
    onSyncNow: () -> Unit,
    onUpdateGuardConfig: (VodafoneGuardConfig) -> Unit,
    onSetGatewayMode: (VodafoneGatewayMode) -> Unit,
    onSaveCompanionConfig: (VodafoneCompanionConfig) -> Unit,
    onTestTelegram: () -> Unit,
    onPushCloudflare: (Boolean) -> Unit,
) {
    val vf = state.vodafoneState
    val meta = vf.metadata
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Card {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Ana Vodafone Account (${meta.msisdn ?: "No Line"})", style = MaterialTheme.typography.titleMedium)
                    Text("Plan: ${meta.planName ?: "—"} • Last Status: ${vf.lastStatus ?: "Idle"}")
                    val bal = meta.balanceAmount?.let { "${String.format(Locale.US, "%.2f", it)} ${meta.balanceCurrency}" } ?: "—"
                    val dataRem = (state.vodafoneEffectiveDataBytes ?: meta.remainingDataBytes)?.let { SpeedFormatter.formatDataVolume(it) } ?: "—"
                    val dataTot = meta.totalDataBytes?.let { SpeedFormatter.formatDataVolume(it) } ?: "—"
                    Text("Balance: $bal • Data: $dataRem / $dataTot", fontWeight = FontWeight.Bold)
                    val totalData = meta.totalDataBytes
                    if (totalData != null && totalData > 0L) {
                        val rem = (state.vodafoneEffectiveDataBytes ?: meta.remainingDataBytes ?: 0L).toFloat()
                        LinearProgressIndicator(progress = { (rem / totalData.toFloat()).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                    }
                    meta.vfOnlyMinutesRemaining?.let { Text("Vodafone-Only Minutes: ${it.toInt()} / ${meta.vfOnlyMinutesTotal?.toInt() ?: "—"}") }
                    meta.allNetMinutesRemaining?.let { Text("All-Network Flex/Units: ${it.toInt()} / ${meta.allNetMinutesTotal?.toInt() ?: "—"}") }
                    if (meta.vfOnlyMinutesRemaining == null && meta.allNetMinutesRemaining == null) {
                        meta.minutesRemaining?.let { Text("Voice / Flex Remaining: ${it.toInt()} ${meta.minutesUnitLabel}") }
                    }
                    meta.remainingDays?.let { Text("Renewal: in $it days (${meta.renewalDateText ?: ""})") }
                    if (meta.gifts.isNotEmpty()) {
                        Text("Active Gifts: " + meta.gifts.joinToString { "${it.title} (${it.remainingValue} ${it.unitLabel})" }, style = MaterialTheme.typography.bodySmall)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onSyncNow, enabled = !state.vodafoneSyncInProgress) {
                            Text(if (state.vodafoneSyncInProgress) "Syncing..." else "Sync Now (${meta.capturedRequests.size} APIs)")
                        }
                        OutlinedButton(onClick = onOpenWebPortalLogin) { Text("WebView Portal Login") }
                    }
                }
            }
        }

        item {
            var curlInput by remember { mutableStateOf("") }
            Card {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Import Session (cURL / HAR File)", fontWeight = FontWeight.Bold)
                    OutlinedTextField(
                        value = curlInput,
                        onValueChange = { curlInput = it },
                        label = { Text("Paste Ana Vodafone API URL or Copy-as-cURL") },
                        minLines = 3,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { if (curlInput.isNotBlank()) { onImportCurlText(curlInput); curlInput = "" } }) {
                            Text("Import cURL(s)")
                        }
                        OutlinedButton(onClick = onLaunchHarPicker) { Text("Pick .har File") }
                    }
                }
            }
        }

        item {
            var cutoffMb by remember(vf.guardConfig) { mutableStateOf(vf.guardConfig.dataCutoffMB.toString()) }
            var warnMb by remember(vf.guardConfig) { mutableStateOf(vf.guardConfig.dataWarningMB.toString()) }
            var autoKill by remember(vf.guardConfig) { mutableStateOf(vf.guardConfig.macHotspotCutoffEnabled) }
            Card {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Vodafone Guard & Local VPN Firewall Mode", fontWeight = FontWeight.Bold)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        VodafoneGatewayMode.entries.forEach { mode ->
                            FilterChip(
                                selected = vf.gatewayConfig.mode == mode,
                                onClick = { onSetGatewayMode(mode) },
                                label = { Text(mode.arabicLabel) },
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(warnMb, { warnMb = it }, label = { Text("Warning MB") }, modifier = Modifier.weight(1f))
                        OutlinedTextField(cutoffMb, { cutoffMb = it }, label = { Text("Auto-Cutoff MB") }, modifier = Modifier.weight(1f))
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "Trigger Kill-Switch at Cutoff Threshold",
                            modifier = Modifier.weight(1f).padding(end = 8.dp),
                        )
                        Switch(checked = autoKill, onCheckedChange = { autoKill = it })
                    }
                    Button(onClick = {
                        onUpdateGuardConfig(
                            vf.guardConfig.copy(
                                dataWarningMB = warnMb.toIntOrNull() ?: 100,
                                dataCutoffMB = cutoffMb.toIntOrNull() ?: 20,
                                macHotspotCutoffEnabled = autoKill,
                            )
                        )
                    }) { Text("Save Guard Thresholds") }
                }
            }
        }

        item {
            var tgToken by remember(vf.accountKey) { mutableStateOf(vf.companionConfig.telegramBotToken) }
            var tgChat by remember(vf.accountKey) { mutableStateOf(vf.companionConfig.telegramChatId) }
            var cfUrl by remember(vf.accountKey) { mutableStateOf(vf.companionConfig.cloudflareWorkerUrl) }
            var cfSecret by remember(vf.accountKey) { mutableStateOf(vf.companionConfig.cloudflareApiSecret) }
            var syncBundle by remember(vf.accountKey) { mutableStateOf(vf.companionConfig.cloudflareSyncBundleCredentials) }
            Card {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Telegram Bot & Cloudflare Worker Sync", fontWeight = FontWeight.Bold)
                    OutlinedTextField(tgToken, { tgToken = it }, label = { Text("Telegram Bot Token") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(tgChat, { tgChat = it }, label = { Text("Allowed Telegram Chat ID") }, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(cfUrl, { cfUrl = it }, label = { Text("Cloudflare Worker URL") }, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(cfSecret, { cfSecret = it }, label = { Text("Cloudflare API Secret") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "Sync OAuth Bundle for 24/7 Cloud Refresh",
                            modifier = Modifier.weight(1f).padding(end = 8.dp),
                        )
                        Switch(checked = syncBundle, onCheckedChange = { syncBundle = it })
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            onSaveCompanionConfig(
                                vf.companionConfig.copy(
                                    telegramEnabled = tgToken.isNotBlank() && tgChat.isNotBlank(),
                                    telegramBotToken = tgToken.trim(),
                                    telegramChatId = tgChat.trim(),
                                    cloudflareEnabled = cfUrl.isNotBlank() && cfSecret.isNotBlank(),
                                    cloudflareWorkerUrl = cfUrl.trim(),
                                    cloudflareApiSecret = cfSecret.trim(),
                                    cloudflareSyncBundleCredentials = syncBundle,
                                )
                            )
                        }) { Text("Save Companion") }
                        OutlinedButton(onClick = onTestTelegram) { Text("Test Telegram") }
                        OutlinedButton(onClick = { onPushCloudflare(syncBundle) }) { Text("Push Worker") }
                    }
                }
            }
        }
    }
}
