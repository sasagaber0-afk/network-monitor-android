package com.myapps.networkmonitor.widget

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import com.myapps.networkmonitor.MainActivity
import com.myapps.networkmonitor.core.model.SpeedFormatter
import com.myapps.networkmonitor.service.DashboardUiState
import com.myapps.networkmonitor.service.MonitorRuntimeHub
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.util.Locale

@EntryPoint
@InstallIn(SingletonComponent::class)
interface WidgetEntryPoint {
    fun runtimeHub(): MonitorRuntimeHub
}

class VodafoneGlanceWidget : GlanceAppWidget() {
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val state = runCatching {
            val hub = EntryPointAccessors.fromApplication(context.applicationContext, WidgetEntryPoint::class.java)
                .runtimeHub()
            hub.ensureLoaded()
            hub.uiState.value
        }.getOrDefault(DashboardUiState())

        provideContent {
            GlanceTheme {
                WidgetContent(state)
            }
        }
    }

    @Composable
    private fun WidgetContent(state: DashboardUiState) {
        val vf = state.vodafoneState
        val unit = state.preferences.speedDisplayUnit
        val netLabel = state.activeNetwork?.resolvedDisplayName()
            ?: state.networkSnapshot?.displayName
            ?: "Disconnected"
        val remData = (state.vodafoneEffectiveDataBytes ?: vf.metadata.remainingDataBytes)
            ?.let { SpeedFormatter.formatDataVolume(it) } ?: "—"
        val todayUsed = SpeedFormatter.formatDataVolume(state.todayBytesIn + state.todayBytesOut)
        val balStr = vf.metadata.balanceAmount
            ?.let { "${String.format(Locale.US, "%.2f", it)} ${vf.metadata.balanceCurrency}" } ?: "—"
        val speedStr = "↓ ${SpeedFormatter.format(state.currentDownloadBps, unit)}  ↑ ${SpeedFormatter.format(state.currentUploadBps, unit)}"

        Column(
            modifier = GlanceModifier
                .fillMaxSize()
                .background(GlanceTheme.colors.surface)
                .padding(12.dp)
                .clickable(actionStartActivity<MainActivity>()),
        ) {
            Row(modifier = GlanceModifier.fillMaxWidth()) {
                Text(
                    text = "NetworkMonitor • $netLabel",
                    style = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Bold, color = GlanceTheme.colors.primary),
                )
            }
            Spacer(modifier = GlanceModifier.height(4.dp))
            Text(
                text = speedStr,
                style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Bold, color = GlanceTheme.colors.onSurface),
            )
            Spacer(modifier = GlanceModifier.height(4.dp))
            Text(
                text = "Today: $todayUsed • VF: $remData",
                style = TextStyle(fontSize = 12.sp, color = GlanceTheme.colors.onSurfaceVariant),
            )
            Text(
                text = "Balance: $balStr • Guard: ${vf.gatewayConfig.mode.arabicLabel}",
                style = TextStyle(fontSize = 11.sp, color = GlanceTheme.colors.secondary),
            )
        }
    }
}

class VodafoneGlanceWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = VodafoneGlanceWidget()
}
