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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import android.os.Build
import com.myapps.networkmonitor.BuildConfig
import com.myapps.networkmonitor.ui.theme.AVAILABLE_PALETTES
import com.myapps.networkmonitor.core.model.MenuBarContentMode
import com.myapps.networkmonitor.core.model.SpeedDisplayUnit
import com.myapps.networkmonitor.core.model.TickerDisplayStyle
import com.myapps.networkmonitor.core.updater.ReleaseManifest
import com.myapps.networkmonitor.core.updater.UpdateCheckResult
import com.myapps.networkmonitor.service.DashboardUiState

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    state: DashboardUiState,
    isSelfUpdateSupported: Boolean,
    onSetSpeedUnit: (SpeedDisplayUnit) -> Unit,
    onSetTickerStyle: (TickerDisplayStyle) -> Unit,
    onSetContentMode: (MenuBarContentMode) -> Unit,
    onSetLanguage: (String) -> Unit,
    onSetLaunchAtBoot: (Boolean) -> Unit,
    onSetThemeMode: (String) -> Unit,
    onSetPalette: (String) -> Unit,
    onSetAmoled: (Boolean) -> Unit,
    onOpenSetup: () -> Unit,
    onOpenUserGuide: () -> Unit = {},
    onStopMonitoring: () -> Unit,
    onCheckUpdate: () -> Unit,
    onDownloadInstallUpdate: (ReleaseManifest) -> Unit,
) {
    val prefs = state.preferences

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Card {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Display & Monitoring Preferences", style = MaterialTheme.typography.titleMedium)

                    Text("Speed Display Unit", fontWeight = FontWeight.SemiBold)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SpeedDisplayUnit.entries.forEach { u ->
                            FilterChip(
                                selected = prefs.speedDisplayUnit == u,
                                onClick = { onSetSpeedUnit(u) },
                                label = { Text(u.title) },
                            )
                        }
                    }

                    Text("Notification Ticker Style", fontWeight = FontWeight.SemiBold)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TickerDisplayStyle.entries.forEach { st ->
                            FilterChip(
                                selected = prefs.tickerStyle == st,
                                onClick = { onSetTickerStyle(st) },
                                label = {
                                    Text(if (st == TickerDisplayStyle.SINGLE_LINE) "Single Line" else "Stacked Two-Line")
                                },
                            )
                        }
                    }

                    Text("Ticker Content Mode", fontWeight = FontWeight.SemiBold)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        MenuBarContentMode.entries.forEach { mode ->
                            FilterChip(
                                selected = prefs.contentMode == mode,
                                onClick = { onSetContentMode(mode) },
                                label = { Text(mode.wireValue) },
                            )
                        }
                    }

                    Text("App Language", fontWeight = FontWeight.SemiBold)
                    val langs = listOf("system" to "System", "en" to "English", "ar" to "العربية")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        langs.forEach { (code, title) ->
                            FilterChip(
                                selected = prefs.appLanguage == code,
                                onClick = { onSetLanguage(code) },
                                label = { Text(title) },
                            )
                        }
                    }

                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "Start Monitor Service Automatically on Boot",
                            modifier = Modifier.weight(1f).padding(end = 8.dp),
                        )
                        Switch(checked = prefs.launchAtBootEnabled, onCheckedChange = onSetLaunchAtBoot)
                    }
                    OutlinedButton(onClick = onStopMonitoring) {
                        Text("Stop Background Monitoring Service")
                    }
                }
            }
        }

        item {
            Card {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Appearance & Colors", style = MaterialTheme.typography.titleMedium)
                    Text("Theme Mode", fontWeight = FontWeight.SemiBold)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("system" to "System", "dark" to "Dark", "light" to "Light").forEach { (id, title) ->
                            FilterChip(
                                selected = prefs.themeMode == id,
                                onClick = { onSetThemeMode(id) },
                                label = { Text(title) },
                            )
                        }
                    }
                    Text("Color Palette", fontWeight = FontWeight.SemiBold)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AVAILABLE_PALETTES
                            .filter { it.id != "dynamic" || Build.VERSION.SDK_INT >= 31 }
                            .forEach { p ->
                                FilterChip(
                                    selected = prefs.colorPalette == p.id,
                                    onClick = { onSetPalette(p.id) },
                                    label = { Text(p.titleEn) },
                                )
                            }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "AMOLED Pure Black (Dark Mode)",
                            modifier = Modifier.weight(1f).padding(end = 8.dp),
                        )
                        Switch(checked = prefs.amoledBlack, onCheckedChange = onSetAmoled)
                    }
                    Button(onClick = onOpenSetup) { Text("Permissions & Battery Setup") }
                    OutlinedButton(onClick = onOpenUserGuide) { Text("User Guide • دليل الاستخدام") }
                }
            }
        }

        item {
            Card {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("App Updates & Build Integrity", style = MaterialTheme.typography.titleMedium)
                    Text("Version: v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})")
                    Text(
                        "Pinned Signing Cert SHA-256: ${BuildConfig.EXPECTED_SIGNING_CERT_SHA256.take(16)}...",
                        style = MaterialTheme.typography.bodySmall,
                    )

                    if (!isSelfUpdateSupported) {
                        Text(
                            "Updates for this build flavor are managed by Google Play.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    } else {
                        Button(onClick = onCheckUpdate) { Text("Check GitHub Releases for Updates") }
                        state.updateDownloadProgressPct?.let { pct ->
                            LinearProgressIndicator(progress = { pct / 100f }, modifier = Modifier.fillMaxWidth())
                            Text("Downloading verified APK: $pct%", style = MaterialTheme.typography.bodySmall)
                        }
                        when (val st = state.updateStatus) {
                            is UpdateCheckResult.UpToDate ->
                                Text("Up to date (${st.currentVersion}).", color = MaterialTheme.colorScheme.secondary)
                            is UpdateCheckResult.UpdateAvailable -> {
                                val man = st.manifest
                                Text("Update available: v${man.versionName} (${man.tag})", fontWeight = FontWeight.Bold)
                                if (man.releaseNotesMarkdown.isNotBlank()) {
                                    Text(man.releaseNotesMarkdown.take(400), style = MaterialTheme.typography.bodySmall)
                                }
                                Button(onClick = { onDownloadInstallUpdate(man) }) {
                                    Text("Download, Verify SHA-256 & Install")
                                }
                            }
                            is UpdateCheckResult.Disabled -> Text("Updater disabled: ${st.reason}")
                            is UpdateCheckResult.Failed -> Text("Check failed: ${st.errorMessage}", color = MaterialTheme.colorScheme.error)
                            null -> Unit
                        }
                    }
                }
            }
        }
    }
}
