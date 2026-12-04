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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.myapps.networkmonitor.core.model.CleanBrowsingPreset
import com.myapps.networkmonitor.core.model.RouterAntennaMode
import com.myapps.networkmonitor.core.model.RouterHardwareTimeRule
import com.myapps.networkmonitor.core.model.RouterLTEBandInfo
import com.myapps.networkmonitor.core.model.SpeedFormatter
import com.myapps.networkmonitor.core.router.RouterURLFilterEntry
import com.myapps.networkmonitor.service.DashboardUiState

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RouterScreen(
    state: DashboardUiState,
    onConnectPassword: (String, String) -> Unit,
    onRefresh: () -> Unit,
    onToggleMobileData: (Boolean) -> Unit,
    onBlockDevice: (String, String, Boolean) -> Unit,
    onPinStaticIp: (String, String, String) -> Unit,
    onApplyDnsPreset: (CleanBrowsingPreset, String, String) -> Unit,
    onVerifyCleanBrowsing: () -> Unit,
    onToggleDoHBlock: (Boolean) -> Unit,
    onSaveBlockedWebsites: (List<RouterURLFilterEntry>) -> Unit,
    onBlockSiteForDevice: (String, String) -> Unit,
    onSetNetMode: (String, String) -> Unit,
    onSetAntennaMode: (RouterAntennaMode) -> Unit,
    onSaveTimeRule: (RouterHardwareTimeRule, Boolean) -> Unit,
    onDeleteTimeRule: (RouterHardwareTimeRule) -> Unit,
    onSendSms: (String, String) -> Unit,
    onDeleteSms: (String) -> Unit,
    onRunUssd: (String) -> Unit,
    onSetRouterQuota: (Int, Int, Int, Boolean) -> Unit,
    onRebootRouter: () -> Unit,
) {
    var selectedSubTab by remember { mutableIntStateOf(0) }
    var showRebootConfirm by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val subTabs = listOf("Status", "Devices", "Web & DNS", "4G Bands", "SMS/USSD", "Schedules & Admin")
    val r = state.routerSnapshot

    if (showRebootConfirm) {
        AlertDialog(
            onDismissRequest = { showRebootConfirm = false },
            title = { Text("Reboot Router?") },
            text = { Text("This will temporarily disconnect all devices connected to ${r?.modelName ?: "the router"}.") },
            confirmButton = {
                TextButton(onClick = { showRebootConfirm = false; onRebootRouter() }) { Text("Reboot") }
            },
            dismissButton = {
                TextButton(onClick = { showRebootConfirm = false }) { Text("Cancel") }
            },
        )
    }

    Column(Modifier.fillMaxSize()) {
        ScrollableTabRow(selectedTabIndex = selectedSubTab) {
            subTabs.forEachIndexed { idx, title ->
                Tab(selected = selectedSubTab == idx, onClick = { selectedSubTab = idx }, text = { Text(title) })
            }
        }

        state.routerActionMessage?.let { msg ->
            Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                Text(msg, Modifier.padding(10.dp), style = MaterialTheme.typography.bodySmall)
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (selectedSubTab) {
                0 -> {
                    item {
                        Card {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(r?.modelName ?: "Huawei B535 / HiLink", style = MaterialTheme.typography.titleMedium)
                                Text("Gateway: ${r?.gatewayIp ?: state.activeNetwork?.gatewayIp ?: "—"} • ${r?.carrierName ?: "—"}")
                                Text("Signal: ${r?.networkTypeLabel ?: "—"} • Bars: ${r?.signalBars ?: 0}/${r?.maxSignalBars ?: 5}")
                                Text("RSRP: ${r?.rsrpDbm ?: "—"} dBm • RSRQ: ${r?.rsrqDb ?: "—"} dB • SINR: ${r?.sinrDb ?: "—"} dB")
                                Text("Band: ${r?.band ?: "—"} • CellID: ${r?.cellId ?: "—"} • WAN IP: ${r?.wanIp ?: "—"}")
                                Text("Monthly Usage: ${SpeedFormatter.formatDataVolume(r?.monthTotalBytes ?: 0L)}")
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("Mobile Data Switch")
                                    Switch(checked = r?.mobileDataEnabled ?: true, onCheckedChange = onToggleMobileData)
                                }
                                Button(onClick = onRefresh) { Text("Refresh Router Telemetry") }
                            }
                        }
                    }
                    item {
                        var user by remember { mutableStateOf("admin") }
                        var pass by remember { mutableStateOf("") }
                        Card {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    if (state.routerHasSavedPassword) "Router Authenticated (Keystore Encrypted)" else "Router Admin Sign-In",
                                    fontWeight = FontWeight.Bold,
                                )
                                OutlinedTextField(user, { user = it }, label = { Text("Username") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                                OutlinedTextField(
                                    pass, { pass = it }, label = { Text("Admin Password") },
                                    visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth(),
                                )
                                Button(onClick = { onConnectPassword(user, pass) }) { Text("Save & Authenticate") }
                            }
                        }
                    }
                }
                1 -> {
                    val devices = r?.devices.orEmpty()
                    items(devices, key = { it.macAddress }) { dev ->
                        Card {
                            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("${dev.hostName} (${dev.ipAddress})", fontWeight = FontWeight.Bold)
                                Text("MAC: ${dev.macAddress} • ${dev.interfaceType}" + if (dev.isRandomMac) " • Random MAC" else "")
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = { onBlockDevice(dev.macAddress, dev.hostName, !dev.isBlocked) }) {
                                        Text(if (dev.isBlocked) "Unblock" else "Block Device")
                                    }
                                    OutlinedButton(onClick = { onPinStaticIp(dev.macAddress, dev.hostName, dev.ipAddress) }) {
                                        Text(if (dev.isStaticIpPinned) "IP Pinned" else "Pin Static IP")
                                    }
                                }
                            }
                        }
                    }
                }
                2 -> {
                    item {
                        var customP by remember(r?.gatewayIp, r?.primaryDns) { mutableStateOf(r?.primaryDns.orEmpty()) }
                        var customS by remember(r?.gatewayIp, r?.secondaryDns) { mutableStateOf(r?.secondaryDns.orEmpty()) }
                        Card {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("CleanBrowsing & Family DNS (F-109)", fontWeight = FontWeight.Bold)
                                Text("Active DNS: ${r?.primaryDns?.ifEmpty { "ISP Auto" } ?: "—"} / ${r?.secondaryDns ?: ""}")
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    CleanBrowsingPreset.entries.forEach { preset ->
                                        FilterChip(
                                            selected = CleanBrowsingPreset.detect(r?.primaryDns.orEmpty()) == preset,
                                            onClick = { onApplyDnsPreset(preset, customP, customS) },
                                            label = { Text(preset.title.substringBefore(" (")) },
                                        )
                                    }
                                }
                                OutlinedTextField(customP, { customP = it }, label = { Text("Custom Primary IPv4") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                                OutlinedTextField(customS, { customS = it }, label = { Text("Custom Secondary IPv4") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = { onApplyDnsPreset(CleanBrowsingPreset.CUSTOM, customP, customS) }) { Text("Apply Custom DNS") }
                                    OutlinedButton(onClick = onVerifyCleanBrowsing) { Text("Verify Live DNS") }
                                }
                                state.routerCleanBrowsingResult?.let { Text(it.summaryMessage, style = MaterialTheme.typography.bodySmall) }
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        "DoH Bypass Firewall Block (F-097)",
                                        modifier = Modifier.weight(1f).padding(end = 8.dp),
                                    )
                                    Switch(checked = state.routerDoHBlockActive, onCheckedChange = onToggleDoHBlock)
                                }
                            }
                        }
                    }
                    item {
                        var newDom by remember { mutableStateOf("") }
                        var targetIp by remember { mutableStateOf(r?.devices?.firstOrNull()?.ipAddress ?: "") }
                        Card {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Network Website Blocker (${state.routerBlockedWebsites.size}/32)", fontWeight = FontWeight.Bold)
                                state.routerBlockedWebsites.forEach { entry ->
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(entry.domain)
                                        OutlinedButton(onClick = {
                                            onSaveBlockedWebsites(state.routerBlockedWebsites.filterNot { it.domain == entry.domain })
                                        }) { Text("Remove") }
                                    }
                                }
                                OutlinedTextField(newDom, { newDom = it }, label = { Text("Domain (e.g. tiktok.com)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = {
                                        if (newDom.isNotBlank()) {
                                            onSaveBlockedWebsites(state.routerBlockedWebsites + RouterURLFilterEntry(newDom.trim(), enabled = true))
                                            newDom = ""
                                        }
                                    }) { Text("Block Network-Wide") }
                                    OutlinedButton(onClick = { if (newDom.isNotBlank() && targetIp.isNotBlank()) onBlockSiteForDevice(targetIp, newDom.trim()) }) {
                                        Text("Block for IP")
                                    }
                                }
                                OutlinedTextField(targetIp, { targetIp = it }, label = { Text("Target LAN Device IP") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }
                }
                3 -> {
                    item {
                        var selectedBands by remember(state.routerNetMode) {
                            val currentMask = state.routerNetMode?.lteBandHex?.toLongOrNull(16) ?: RouterLTEBandInfo.ALL_SUPPORTED_MASK
                            mutableStateOf(RouterLTEBandInfo.b535SupportedBands.filter { (currentMask and it.bitMask) != 0L }.map { it.id }.toSet())
                        }
                        Card {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("4G LTE Band Lock & Antenna", fontWeight = FontWeight.Bold)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    RouterLTEBandInfo.b535SupportedBands.forEach { b ->
                                        val checked = b.id in selectedBands
                                        FilterChip(
                                            selected = checked,
                                            onClick = {
                                                selectedBands = if (checked) selectedBands - b.id else selectedBands + b.id
                                            },
                                            label = { Text(b.name) },
                                        )
                                    }
                                }
                                Button(onClick = {
                                    val chosen = RouterLTEBandInfo.b535SupportedBands.filter { it.id in selectedBands }
                                    val hex = RouterLTEBandInfo.combineBitmaskHex(chosen).ifEmpty { "1A008080085" }
                                    onSetNetMode("03", hex)
                                }) { Text("Apply 4G LTE Only Bands") }
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    RouterAntennaMode.entries.forEach { ant ->
                                        FilterChip(
                                            selected = r?.antennaMode == ant,
                                            onClick = { onSetAntennaMode(ant) },
                                            label = { Text(ant.label) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                4 -> {
                    item {
                        var ussd by remember { mutableStateOf("*868*1#") }
                        var smsPhone by remember { mutableStateOf("") }
                        var smsText by remember { mutableStateOf("") }
                        Card {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("USSD & SMS Workbench", fontWeight = FontWeight.Bold)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedTextField(ussd, { ussd = it }, label = { Text("USSD Code") }, singleLine = true, modifier = Modifier.weight(1f))
                                    Button(onClick = { onRunUssd(ussd) }) { Text("Send USSD") }
                                }
                                OutlinedTextField(smsPhone, { smsPhone = it }, label = { Text("Recipient Phone") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                                OutlinedTextField(smsText, { smsText = it }, label = { Text("Message Text") }, modifier = Modifier.fillMaxWidth())
                                Button(onClick = { if (smsPhone.isNotBlank() && smsText.isNotBlank()) onSendSms(smsPhone, smsText) }) { Text("Send SMS") }
                            }
                        }
                    }
                    items(state.routerSmsInbox, key = { it.index }) { sms ->
                        Card {
                            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("${sms.phone} • ${sms.date}" + if (sms.extractedOtp != null) " • OTP: ${sms.extractedOtp}" else "", fontWeight = FontWeight.Bold)
                                Text(sms.content)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    sms.extractedOtp?.let { otp ->
                                        Button(onClick = { clipboard.setText(AnnotatedString(otp)) }) { Text("Copy OTP: $otp") }
                                    }
                                    OutlinedButton(onClick = { onDeleteSms(sms.index) }) { Text("Delete SMS") }
                                }
                            }
                        }
                    }
                }
                5 -> {
                    item {
                        var quotaGb by remember(r?.gatewayIp, r?.routerMonthLimitBytes) { mutableStateOf(((r?.routerMonthLimitBytes ?: 140_000_000_000L) / 1_000_000_000L).toString()) }
                        var startDay by remember(r?.gatewayIp, r?.routerStartDay) { mutableStateOf((r?.routerStartDay ?: 1).toString()) }
                        var autoCutoff by remember(r?.gatewayIp, r?.routerAutoCutoffData) { mutableStateOf(r?.routerAutoCutoffData ?: false) }
                        var ruleMac by remember { mutableStateOf("") }
                        var ruleStart by remember { mutableStateOf("22:00") }
                        var ruleEnd by remember { mutableStateOf("06:00") }
                        Card {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Router Quota & Hardware Schedules (${state.routerTimeRules.size}/16)", fontWeight = FontWeight.Bold)
                                OutlinedTextField(quotaGb, { quotaGb = it }, label = { Text("Router Monthly Quota (GB)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                                OutlinedTextField(startDay, { startDay = it }, label = { Text("Reset Day (1..31)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        "Auto-Disconnect SIM Data at 100%",
                                        modifier = Modifier.weight(1f).padding(end = 8.dp),
                                    )
                                    Switch(checked = autoCutoff, onCheckedChange = { autoCutoff = it })
                                }
                                Button(onClick = {
                                    onSetRouterQuota(startDay.toIntOrNull() ?: 1, quotaGb.toIntOrNull() ?: 140, 90, autoCutoff)
                                }) { Text("Save Router Quota") }
                                OutlinedTextField(ruleMac, { ruleMac = it }, label = { Text("Schedule Device MAC") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedTextField(ruleStart, { ruleStart = it }, label = { Text("Start HH:mm") }, modifier = Modifier.weight(1f))
                                    OutlinedTextField(ruleEnd, { ruleEnd = it }, label = { Text("End HH:mm") }, modifier = Modifier.weight(1f))
                                }
                                Button(onClick = {
                                    if (ruleMac.isNotBlank()) {
                                        onSaveTimeRule(RouterHardwareTimeRule("0", "Schedule", ruleMac.trim(), true, ruleStart, ruleEnd, "1111111"), true)
                                    }
                                }) { Text("Add Hardware Schedule") }
                                state.routerTimeRules.forEach { rule ->
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text("${rule.macAddress} (${rule.startTime}-${rule.endTime})")
                                        OutlinedButton(onClick = { onDeleteTimeRule(rule) }) { Text("Delete") }
                                    }
                                }
                                OutlinedButton(onClick = { showRebootConfirm = true }) { Text("Reboot Router Hardware") }
                            }
                        }
                    }
                }
            }
        }
    }
}
