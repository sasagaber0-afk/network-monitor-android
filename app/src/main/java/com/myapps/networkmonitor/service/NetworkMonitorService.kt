package com.myapps.networkmonitor.service

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.glance.appwidget.updateAll
import com.myapps.networkmonitor.MainActivity
import com.myapps.networkmonitor.NetworkMonitorApplication
import com.myapps.networkmonitor.R
import com.myapps.networkmonitor.core.companion.VodafoneCompanionSyncClient
import com.myapps.networkmonitor.core.companion.VodafoneTelegramCommand
import com.myapps.networkmonitor.core.database.NetworkDatabaseRepository
import com.myapps.networkmonitor.core.database.PreferencesStore
import com.myapps.networkmonitor.core.database.UsageAccumulator
import com.myapps.networkmonitor.core.model.NetworkIdentity
import com.myapps.networkmonitor.core.model.QuotaAlertEvaluator
import com.myapps.networkmonitor.core.model.SpeedFormatter
import com.myapps.networkmonitor.core.model.VodafoneGatewayMode
import com.myapps.networkmonitor.core.model.VodafoneGuardEvaluator
import com.myapps.networkmonitor.core.monitoring.AndroidNetworkIdentifier
import com.myapps.networkmonitor.core.monitoring.AndroidPerAppTrafficMonitor
import com.myapps.networkmonitor.core.monitoring.AndroidRouteResolver
import com.myapps.networkmonitor.core.monitoring.AndroidTrafficMonitor
import com.myapps.networkmonitor.core.monitoring.UPnPRouterTrafficProbe
import com.myapps.networkmonitor.core.network.NetworkDiagnosticsEngine
import com.myapps.networkmonitor.core.router.HuaweiHiLinkClient
import com.myapps.networkmonitor.core.vodafone.VodafoneQuotaSyncEngine
import com.myapps.networkmonitor.core.vpn.VpnGuardController
import com.myapps.networkmonitor.widget.VodafoneGlanceWidget
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class NetworkMonitorService : Service() {
    @Inject lateinit var runtimeHub: MonitorRuntimeHub
    @Inject lateinit var repository: NetworkDatabaseRepository
    @Inject lateinit var preferencesStore: PreferencesStore
    @Inject lateinit var routeResolver: AndroidRouteResolver
    @Inject lateinit var networkIdentifier: AndroidNetworkIdentifier
    @Inject lateinit var trafficMonitor: AndroidTrafficMonitor
    @Inject lateinit var perAppMonitor: AndroidPerAppTrafficMonitor
    @Inject lateinit var upnpProbe: UPnPRouterTrafficProbe
    @Inject lateinit var diagnosticsEngine: NetworkDiagnosticsEngine
    @Inject lateinit var hiLinkClient: HuaweiHiLinkClient
    @Inject lateinit var vodafoneSyncEngine: VodafoneQuotaSyncEngine
    @Inject lateinit var companionClient: VodafoneCompanionSyncClient
    @Inject lateinit var vpnGuardController: VpnGuardController

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val quotaEvaluator = QuotaAlertEvaluator()
    private lateinit var accumulator: UsageAccumulator
    private var monitorJob: Job? = null
    private var lastLatencyEpochSec = 0L
    private var lastRouterPollEpochSec = 0L
    private var lastVodafoneSyncEpochSec = 0L
    private var lastTelegramPollEpochSec = 0L
    private var lastUpnpPollEpochSec = 0L
    private var lastWidgetUpdateEpochSec = 0L
    private var hotSpotBurnSinceVodafoneSync = 0L

    override fun onCreate() {
        super.onCreate()
        accumulator = UsageAccumulator(
            onEnsureNetwork = { net -> repository.ensureNetwork(net) },
            onFlushBuckets = { buckets -> repository.flushHourlyBuckets(buckets) },
            onLoadLifetimeBytes = { netId ->
                val sum = repository.db.usageHourlyDao().sumSince(netId, 0L)
                sum.totalIn to sum.totalOut
            },
        )
        accumulator.start(serviceScope)
        serviceScope.launch {
            runtimeHub.loadInitialPersistedState()
            preferencesStore.preferencesFlow.collect { prefs ->
                runtimeHub.updateState { it.copy(preferences = prefs) }
            }
        }
        startForegroundNotification()
        startMonitoringLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            serviceScope.launch {
                runCatching { accumulator.stop() }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        runtimeHub.updateState { it.copy(isServiceRunning = false) }
        monitorJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundNotification() {
        val notif = buildTickerNotification("Monitoring started...", 0.0, 0.0)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID_TICKER, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID_TICKER, notif)
        }
        runtimeHub.updateState { it.copy(isServiceRunning = true) }
    }

    private fun startMonitoringLoop() {
        monitorJob?.cancel()
        monitorJob = serviceScope.launch {
            while (isActive) {
                runCatching { performSingleSampleTick() }
                delay(computeAdaptiveDelayMs())
            }
        }
    }

    private suspend fun performSingleSampleTick() {
        val route = routeResolver.resolveCurrentRoute()
        val identity = networkIdentifier.identifyCurrentNetwork()
        val tick = trafficMonitor.sample(route)

        if (identity != null) {
            accumulator.setActiveNetwork(identity)
            if (tick != null) {
                accumulator.record(tick)
                if (identity.isHotspot || runtimeHub.uiState.value.vpnSnapshot.isRunning) {
                    hotSpotBurnSinceVodafoneSync += tick.bytesInDelta + tick.bytesOutDelta
                }
            }
        }

        val netEntity = identity?.let { repository.db.networkDao().getById(it.fingerprintId) }
        if (identity != null) {
            runtimeHub.refreshCycleUsageForNetwork(identity.fingerprintId, netEntity)
        }

        val vpnSnap = vpnGuardController.snapshot.value
        val appRules = runtimeHub.uiState.value.appRules
        val liveApps = perAppMonitor.sampleLiveApps(
            isCellular = identity?.transportType == com.myapps.networkmonitor.core.model.NetworkTransportType.CELLULAR,
            pausedPackages = appRules.filter { it.hotspotShieldBlocked }.map { it.appId }.toSet(),
            rulePackages = appRules.map { it.appId }.toSet(),
            vpnUidTotals = vpnSnap.perUidBytes,
        )

        val curState = runtimeHub.uiState.value
        val dlBps = tick?.bytesInPerSec ?: 0.0
        val ulBps = tick?.bytesOutPerSec ?: 0.0
        val nowMs = System.currentTimeMillis()
        val nowSec = nowMs / 1000L
        val nextHistory = (curState.speedHistory + SpeedHistorySample(dlBps, ulBps, nowMs)).takeLast(60)

        // Evaluate Quota & Hotspot Surge alerts
        val notifAllowed = hasPostNotificationsPermission()
        val topApp = liveApps.firstOrNull()
        val evalRes = identity?.let { id ->
            val resetSec = curState.nextResetEpochSec ?: (nowSec + 86_400L)
            quotaEvaluator.evaluate(
                networkId = id.fingerprintId,
                networkName = netEntity?.userFriendlyName ?: id.ssid ?: id.interfaceName,
                isHotspot = id.isHotspot,
                cycleUsedBytes = curState.cycleUsedBytes,
                monthlyQuotaBytes = netEntity?.monthlyQuotaBytes,
                cycleStartEpochSec = resetSec - 30L * 86_400L,
                nextResetEpochSec = resetSec,
                tickBytesDelta = tick?.let { it.bytesInDelta + it.bytesOutDelta } ?: 0L,
                tickRateBps = dlBps + ulBps,
                culpritAppId = topApp?.appId,
                culpritDisplayName = topApp?.displayName,
                notificationsAllowed = notifAllowed,
                nowEpochSec = nowSec,
            )
        }
        evalRes?.emittedAlerts?.forEach { fireAlertNotification(NetworkMonitorApplication.CHANNEL_QUOTA_ALERTS, it.id.hashCode(), it.title, it.body) }

        runtimeHub.updateState { s ->
            s.copy(
                activeNetwork = identity,
                currentDownloadBps = dlBps,
                currentUploadBps = ulBps,
                speedHistory = nextHistory,
                liveApps = liveApps,
                vpnSnapshot = vpnSnap,
                visualAlertState = evalRes?.visualState ?: s.visualAlertState,
                hasUsageStatsPermission = perAppMonitor.hasUsageStatsPermission(),
                hasNotificationsPermission = notifAllowed,
            )
        }

        // Periodic diagnostics, router poll, Vodafone sync & UPnP probe
        if (nowSec - lastLatencyEpochSec >= 10L) {
            lastLatencyEpochSec = nowSec
            val lat = diagnosticsEngine.probeLatency(route?.gatewayIp, route?.physicalNetwork)
            runtimeHub.updateState { it.copy(latencyStats = lat) }
        }
        val routeGatewayIp = route?.gatewayIp
        if (nowSec - lastUpnpPollEpochSec >= 15L && routeGatewayIp != null) {
            lastUpnpPollEpochSec = nowSec
            upnpProbe.probeGateway(routeGatewayIp)
        }
        if (nowSec - lastRouterPollEpochSec >= 10L && routeGatewayIp != null && route?.transportType == com.myapps.networkmonitor.core.model.NetworkTransportType.WIFI) {
            lastRouterPollEpochSec = nowSec
            val rSnap = hiLinkClient.fetchTelemetry(routeGatewayIp, wifiNetwork = route.physicalNetwork)
            if (rSnap != null) runtimeHub.updateState { it.copy(routerSnapshot = rSnap) }
        }

        evaluateAndRunVodafoneGuard(nowSec, identity?.isHotspot == true)

        updateTickerNotification(identity, dlBps, ulBps)
        if (nowSec - lastWidgetUpdateEpochSec >= 30L) {
            lastWidgetUpdateEpochSec = nowSec
            runCatching { VodafoneGlanceWidget().updateAll(applicationContext) }
        }
    }

    private suspend fun evaluateAndRunVodafoneGuard(
        nowSec: Long,
        isProtectedActive: Boolean,
    ) {
        val state = runtimeHub.uiState.value.vodafoneState
        val effectiveData = VodafoneGuardEvaluator.liveAdjustedRemainingBytes(
            state.metadata.remainingDataBytes,
            hotSpotBurnSinceVodafoneSync,
        )
        val guardResult = VodafoneGuardEvaluator.evaluate(
            metadata = state.metadata,
            config = state.guardConfig,
            tracker = state.trackerState,
            configuredIntervalMinutes = state.syncIntervalMinutes,
            liveEstimatedRemainingBytes = effectiveData,
            isProtectedConnectionActive = isProtectedActive || runtimeHub.uiState.value.vpnSnapshot.isRunning,
            nowEpochSec = nowSec,
        )
        runtimeHub.updateState { it.copy(vodafoneEffectiveDataBytes = effectiveData) }

        if (guardResult.alerts.isNotEmpty() || guardResult.shouldTriggerCutoff) {
            guardResult.alerts.forEach { a ->
                fireAlertNotification(NetworkMonitorApplication.CHANNEL_VODAFONE_GUARD, a.id.hashCode(), a.title, a.body)
                if (state.companionConfig.isTelegramConfigured) {
                    val tgMsg = VodafoneCompanionSyncClient.formatTelegramAlertMessage(a, state.metadata)
                    runCatching {
                        companionClient.sendTelegramMessage(
                            state.companionConfig.telegramBotToken,
                            state.companionConfig.telegramChatId,
                            tgMsg,
                        )
                    }
                }
            }
            if (guardResult.shouldTriggerCutoff && state.guardConfig.macHotspotCutoffEnabled) {
                runtimeHub.setGatewayModeAndNotify(VodafoneGatewayMode.KILL_SWITCH)
                vpnGuardController.setGuardMode(VodafoneGatewayMode.KILL_SWITCH, state.gatewayConfig.customBlockedDomains)
            }
            runtimeHub.persistVodafoneState(state.copy(trackerState = guardResult.updatedTracker))
        }

        val syncPeriodSec = guardResult.recommendedSyncIntervalSeconds.toLong().coerceAtLeast(30L)
        if (state.syncEnabled && state.metadata.capturedRequests.isNotEmpty() && nowSec - lastVodafoneSyncEpochSec >= syncPeriodSec) {
            lastVodafoneSyncEpochSec = nowSec
            val outcome = vodafoneSyncEngine.syncVodafoneAccount(state, nowSec)
            hotSpotBurnSinceVodafoneSync = 0L
            val nextVfState = state.copy(
                metadata = outcome.metadata,
                oauthSession = outcome.updatedOAuthSession ?: state.oauthSession,
                lastSyncAtEpochSec = outcome.syncedAtEpochSec,
                lastStatus = outcome.lastErrorMessage ?: "OK",
                lastSyncHadAuthError = outcome.authFailureCount > 0,
            )
            runtimeHub.persistVodafoneState(nextVfState)
        }

        val latestState = runtimeHub.uiState.value.vodafoneState
        if (latestState.companionConfig.isTelegramConfigured &&
            latestState.companionConfig.telegramPollingEnabled &&
            nowSec - lastTelegramPollEpochSec >= 20L
        ) {
            lastTelegramPollEpochSec = nowSec
            pollAndHandleTelegramCommands(latestState, nowSec)
        }
    }

    private suspend fun pollAndHandleTelegramCommands(
        initialState: com.myapps.networkmonitor.core.model.VodafoneAccountState,
        nowSec: Long,
    ) {
        val cfg = initialState.companionConfig
        val poll = runCatching {
            companionClient.pollTelegramCommands(
                botToken = cfg.telegramBotToken,
                allowedChatId = cfg.telegramChatId,
                offset = cfg.telegramLastUpdateId,
            )
        }.getOrNull() ?: return

        if (poll.commands.isEmpty() && poll.nextUpdateId == cfg.telegramLastUpdateId) return

        var updated = initialState
        for (cmd in poll.commands) {
            cmd.callbackQueryId?.let { cbId ->
                runCatching { companionClient.answerTelegramCallback(cfg.telegramBotToken, cbId) }
            }
            when (cmd.command) {
                VodafoneTelegramCommand.REFRESH -> {
                    val outcome = vodafoneSyncEngine.syncVodafoneAccount(updated, nowSec)
                    hotSpotBurnSinceVodafoneSync = 0L
                    updated = updated.copy(
                        metadata = outcome.metadata,
                        oauthSession = outcome.updatedOAuthSession ?: updated.oauthSession,
                        lastSyncAtEpochSec = outcome.syncedAtEpochSec,
                        lastStatus = outcome.lastErrorMessage ?: "OK",
                        lastSyncHadAuthError = outcome.authFailureCount > 0,
                    )
                    val msg = VodafoneCompanionSyncClient.formatTelegramStatusMessage(
                        updated,
                        updated.metadata.remainingDataBytes,
                    )
                    runCatching { companionClient.sendTelegramMessage(cfg.telegramBotToken, cfg.telegramChatId, msg) }
                }
                VodafoneTelegramCommand.STATUS -> {
                    val msg = VodafoneCompanionSyncClient.formatTelegramStatusMessage(
                        updated,
                        runtimeHub.uiState.value.vodafoneEffectiveDataBytes ?: updated.metadata.remainingDataBytes,
                    )
                    runCatching { companionClient.sendTelegramMessage(cfg.telegramBotToken, cfg.telegramChatId, msg) }
                }
            }
        }
        updated = updated.copy(companionConfig = updated.companionConfig.copy(telegramLastUpdateId = poll.nextUpdateId))
        runtimeHub.persistVodafoneState(updated)
    }

    private fun computeAdaptiveDelayMs(): Long {
        if (runtimeHub.isUiForeground) return 1_000L
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return if (pm.isInteractive) 3_000L else 10_000L
    }

    private fun updateTickerNotification(identity: NetworkIdentity?, dlBps: Double, ulBps: Double) {
        val cur = runtimeHub.uiState.value
        val netLabel = identity?.ssid ?: identity?.interfaceName ?: "Offline"
        val vfLabel = cur.vodafoneEffectiveDataBytes?.let { " • VF ${SpeedFormatter.formatDataVolume(it)}" }.orEmpty()
        val cycleLabel = SpeedFormatter.formatDataVolume(cur.cycleUsedBytes)
        val subtitle = "$netLabel • Cycle $cycleLabel$vfLabel"
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIF_ID_TICKER, buildTickerNotification(subtitle, dlBps, ulBps))
    }

    private fun buildTickerNotification(subtitle: String, dlBps: Double, ulBps: Double): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val unit = runtimeHub.uiState.value.preferences.speedDisplayUnit
        val title = "↓ ${SpeedFormatter.format(dlBps, unit)}   ↑ ${SpeedFormatter.format(ulBps, unit)}"
        return NotificationCompat.Builder(this, NetworkMonitorApplication.CHANNEL_LIVE_TICKER)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(pi)
            .build()
    }

    private fun fireAlertNotification(channelId: String, id: Int, title: String, body: String) {
        if (!hasPostNotificationsPermission()) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val pi = PendingIntent.getActivity(
            this,
            id,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        nm.notify(id, notif)
    }

    private fun hasPostNotificationsPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= 33) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    companion object {
        const val ACTION_START = "com.myapps.networkmonitor.SERVICE_START"
        const val ACTION_STOP = "com.myapps.networkmonitor.SERVICE_STOP"
        private const val NOTIF_ID_TICKER = 1001
    }
}

class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action in setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            runCatching {
                val svc = Intent(context, NetworkMonitorService::class.java).apply {
                    action = NetworkMonitorService.ACTION_START
                }
                ContextCompat.startForegroundService(context, svc)
            }
        }
    }
}
