package com.myapps.networkmonitor.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.myapps.networkmonitor.R
import com.myapps.networkmonitor.service.DashboardUiState

private data class PermissionCheckItem(
    val title: String,
    val granted: Boolean,
    val explanation: String,
    val actionLabel: String,
    val onFix: () -> Unit,
)

@Composable
fun SetupPermissionsScreen(
    state: DashboardUiState,
    onRequestRuntimePermissions: () -> Unit,
    onRequestVpnConsent: () -> Unit,
) {
    val context = LocalContext.current
    val batteryUnrestricted = isBatteryOptimizationIgnored(context)
    val vpnGranted = runCatching { VpnService.prepare(context) == null }.getOrDefault(false)

    val items = listOf(
        PermissionCheckItem(
            title = "Usage Access (Per-App Traffic)",
            granted = state.hasUsageStatsPermission,
            explanation = "Required by Android NetworkStatsManager to measure per-app cellular/Wi-Fi usage and enforce per-app quotas.",
            actionLabel = "Usage Access Settings",
            onFix = {
                launchSafe(context, Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            },
        ),
        PermissionCheckItem(
            title = "Notifications (Live Speed & Quota Alerts)",
            granted = state.hasNotificationsPermission,
            explanation = "Displays the persistent speed ticker, 80%/100% quota alerts, and Vodafone Guard notifications on Android 13+.",
            actionLabel = "Allow Notifications",
            onFix = {
                if (Build.VERSION.SDK_INT >= 33 && !state.hasNotificationsPermission) {
                    onRequestRuntimePermissions()
                } else {
                    launchAppNotificationSettings(context)
                }
            },
        ),
        PermissionCheckItem(
            title = if (Build.VERSION.SDK_INT >= 33) "Location & Nearby Wi-Fi Permission" else "Precise Location Permission",
            granted = state.hasLocationPermission,
            explanation = if (Build.VERSION.SDK_INT >= 33) {
                "Android requires Location (Fine) + Nearby Wi-Fi Devices to read the active Wi-Fi SSID instead of showing <unknown ssid>."
            } else {
                "Android requires Precise Location permission to expose the active Wi-Fi SSID."
            },
            actionLabel = "Grant Permission",
            onFix = onRequestRuntimePermissions,
        ),
        PermissionCheckItem(
            title = "Device Location Services Enabled",
            granted = state.hasLocationServicesEnabled,
            explanation = "Even with permissions granted, Android hides Wi-Fi network names if device Location Services are turned OFF.",
            actionLabel = "Location Settings",
            onFix = {
                launchSafe(context, Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            },
        ),
        PermissionCheckItem(
            title = "Local VPN Firewall & Speed Limiter",
            granted = vpnGranted,
            explanation = "Allows the local user-space TUN relay to block domains/apps, enforce speed caps, or cut hotspot internet.",
            actionLabel = "Grant VPN Consent",
            onFix = onRequestVpnConsent,
        ),
        PermissionCheckItem(
            title = "Unrestricted Battery Usage",
            granted = batteryUnrestricted,
            explanation = "Prevents HyperOS / Android Doze from killing the background monitoring service or Vodafone alerts.",
            actionLabel = "Ignore Battery Optimizations",
            onFix = { launchBatteryExemption(context) },
        ),
    )

    val grantedCount = items.count { it.granted }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "$grantedCount of ${items.size} permissions ready",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "All permissions run strictly locally on-device. Granting Location + enabling Location Services restores real Wi-Fi SSID names.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }

        items.forEach { entry ->
            item {
                Card {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = entry.title,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f).padding(end = 8.dp),
                            )
                            Text(
                                text = if (entry.granted) "Granted" else "Missing",
                                color = if (entry.granted) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error,
                                fontWeight = FontWeight.SemiBold,
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                        Text(entry.explanation, style = MaterialTheme.typography.bodySmall)
                        if (!entry.granted) {
                            Button(onClick = entry.onFix) { Text(entry.actionLabel) }
                        }
                    }
                }
            }
        }

        item {
            Card {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.setup_restricted_title), fontWeight = FontWeight.Bold)
                    Text(stringResource(R.string.setup_restricted_body), style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = { launchAppDetails(context) }) {
                        Text(stringResource(R.string.setup_open_app_info))
                    }
                }
            }
        }
    }
}

private fun isBatteryOptimizationIgnored(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
    return runCatching { pm.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(false)
}

private fun launchSafe(context: Context, intent: Intent) {
    runCatching { context.startActivity(intent) }
}

private fun launchAppDetails(context: Context) {
    launchSafe(
        context,
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
}

private fun launchAppNotificationSettings(context: Context) {
    val intent = if (Build.VERSION.SDK_INT >= 26) {
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    } else {
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
    }
    launchSafe(context, intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

private fun launchBatteryExemption(context: Context) {
    val req = Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        Uri.parse("package:${context.packageName}"),
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    if (runCatching { context.startActivity(req) }.isFailure) {
        launchAppDetails(context)
    }
}
