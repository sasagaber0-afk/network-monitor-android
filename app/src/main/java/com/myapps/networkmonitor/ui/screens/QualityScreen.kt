package com.myapps.networkmonitor.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.myapps.networkmonitor.core.model.SpeedFormatter
import com.myapps.networkmonitor.service.DashboardUiState
import java.util.Locale

@Composable
fun QualityScreen(
    state: DashboardUiState,
    onRunProbe: () -> Unit,
    onRunSpeedTest: () -> Unit,
) {
    val unit = state.preferences.speedDisplayUnit
    val lat = state.latencyStats
    val ip = state.publicIpInfo
    val st = state.speedTestResult

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Card {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Latency, Jitter & Packet Loss", style = MaterialTheme.typography.titleMedium)
                    Text("Gateway Ping: ${formatMs(lat.routerPingMs)}")
                    Text("Internet Ping (1.1.1.1): ${formatMs(lat.internetPingMs)}")
                    Text("Jitter: ${formatMs(lat.jitterMs)} • Loss: ${String.format(Locale.US, "%.1f%%", lat.packetLossPercent)}")
                    OutlinedButton(onClick = onRunProbe) { Text("Probe Latency & Public IP Now") }
                }
            }
        }

        item {
            Card {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Public IP & ISP Geo", style = MaterialTheme.typography.titleMedium)
                    if (ip != null) {
                        Text("Public IP: ${ip.ip}", fontWeight = FontWeight.Bold)
                        Text("ISP / Org: ${ip.isp ?: "—"}")
                        Text("Location: ${listOfNotNull(ip.city, ip.country).joinToString(", ").ifEmpty { "—" }}")
                    } else {
                        Text("Public IP not fetched yet. Tap Probe above.")
                    }
                }
            }
        }

        item {
            Card {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Cloudflare Speed Test (10 MB ↓ / 2 MB ↑)", style = MaterialTheme.typography.titleMedium)
                    Text("Phase: ${st.phase}")
                    if (state.isSpeedTestRunning) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Download: ${st.downloadBps?.let { SpeedFormatter.format(it, unit) } ?: "—"}")
                        Text("Upload: ${st.uploadBps?.let { SpeedFormatter.format(it, unit) } ?: "—"}")
                    }
                    Text("Ping: ${formatMs(st.pingMs)}")
                    st.error?.let { Text("Error: $it", color = MaterialTheme.colorScheme.error) }
                    Button(onClick = onRunSpeedTest, enabled = !state.isSpeedTestRunning) {
                        Text(if (state.isSpeedTestRunning) "Running Speed Test..." else "Run Cloudflare Speed Test")
                    }
                }
            }
        }
    }
}

private fun formatMs(value: Double?): String =
    if (value != null && value.isFinite()) String.format(Locale.US, "%.1f ms", value) else "—"
