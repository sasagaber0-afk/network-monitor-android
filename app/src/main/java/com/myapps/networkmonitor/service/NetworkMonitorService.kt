package com.myapps.networkmonitor.service

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.glance.appwidget.updateAll
import com.myapps.networkmonitor.MainActivity
import com.myapps.networkmonitor.NetworkMonitorApplication
import com.myapps.networkmonitor.R
import com.myapps.networkmonitor.core.companion.VodafoneCompanionSyncClient
import com.myapps.networkmonitor.core.companion.VodafoneTelegramCommand
import com.myapps.networkmonitor.core.database.FlushTrigger
import com.myapps.networkmonitor.core.database.NetworkDatabaseRepository
import com.myapps.networkmonitor.core.database.PreferencesStore
import com.myapps.networkmonitor.core.database.UsageAccumulator
import com.myapps.networkmonitor.core.model.AppQuotaAction
import com.myapps.networkmonitor.core.model.BillingCycleCalculator
import com.myapps.networkmonitor.core.model.HotspotConfidence
import com.myapps.networkmonitor.core.model.MenuBarContentMode
import com.myapps.networkmonitor.core.model.NetworkIdentity
import com.myapps.networkmonitor.core.model.NetworkTransportType
import com.myapps.networkmonitor.core.model.QuotaAlertEvaluator
import com.myapps.networkmonitor.core.model.SpeedFormatter
import com.myapps.networkmonitor.core.model.TickerDisplayStyle
import com.myapps.networkmonitor.core.model.VodafoneAccountState
import com.myapps.networkmonitor.core.model.VodafoneGatewayMode
import com.myapps.networkmonitor.core.model.VodafoneGuardEvaluator
import com.myapps.networkmonitor.core.monitoring.AndroidNetworkIdentifier
import com.myapps.networkmonitor.core.monitoring.AndroidPerAppTrafficMonitor
import com.myapps.networkmonitor.core.monitoring.AndroidRouteResolver
import com.myapps.networkmonitor.core.monitoring.AppQuotaEvaluator
import com.myapps.networkmonitor.core.monitoring.AndroidTrafficMonitor
import com.myapps.networkmonitor.core.monitoring.UPnPRouterTrafficProbe
import com.myapps.networkmonitor.core.network.NetworkDiagnosticsEngine
import com.myapps.networkmonitor.core.router.HuaweiHiLinkClient
import com.myapps.networkmonitor.core.vodafone.VodafoneQuotaSyncEngine
import com.myapps.networkmonitor.core.vpn.VpnGuardController
import com.myapps.networkmonitor.widget.VodafoneGlanceWidget
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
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

    private val coroutineErrorHandler = CoroutineExceptionHandler { _, err ->
        Log.e(TAG, "Uncaught service coroutine exception: ${err.javaClass.simpleName}: ${err.message}")
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + coroutineErrorHandler)
    private val quotaEvaluator = QuotaAlertEvaluator()
    private val appQuotaEvaluator by lazy { AppQuotaEvaluator(applicationContext) }
    private lateinit var accumulator: UsageAccumulator
    private var monitorJob: Job? = null
    private val sampleWakeSignal = Channel<Unit>(Channel.CONFLATED)
    private var connectivityObserverJob: Job? = null
    private var latencyJob: Job? = null
    private var upnpJob: Job? = null
    private var routerPollJob: Job? = null
    private var vodafoneSyncJob: Job? = null
    private var telegramPollJob: Job? = null

    private var lastLatencyEpochSec = 0L
    private var lastRouterPollEpochSec = 0L
    private var lastVodafoneSyncEpochSec = 0L
    private var lastTelegramPollEpochSec = 0L
    private var lastUpnpPollEpochSec = 0L
    private var lastWidgetUpdateEpochSec = 0L
    @Volatile
    private var hotSpotBurnSinceVodafoneSync = 0L
    @Volatile
    private var foregroundDisallowed = false

    private val sleepFlushReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            serviceScope.launch { runCatching { accumulator.flush(FlushTrigger.SYSTEM_SLEEP) } }
        }
    }

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "NetworkMonitorService.onCreate start")
        if (!startForegroundNotification()) {
            foregroundDisallowed = true
            Log.w(TAG, "Foreground service transition disallowed; stopping background service gracefully")
            stopSelf()
            return
        }
        foregroundDisallowed = false
        accumulator = UsageAccumulator(
            onEnsureNetwork = { net -> repository.ensureNetwork(net) },
            onFlushBuckets = { buckets -> repository.flushHourlyBuckets(buckets) },
            onLoadLifetimeBytes = { netId ->
                val sum = repository.db.usageHourlyDao().sumSince(netId, 0L)
                sum.totalIn to sum.totalOut
            },
        )
        accumulator.start(serviceScope)
        registerSleepReceiver()
        serviceScope.launch {
            runCatching { runtimeHub.ensureLoaded() }.onFailure { err ->
                Log.e(TAG, "Initial state hydration failed: ${err.javaClass.simpleName}: ${err.message}")
            }
            preferencesStore.preferencesFlow
                .catch { err -> Log.w(TAG, "Preferences flow error: ${err.javaClass.simpleName}") }
                .collect { prefs ->
                    runtimeHub.updateState { it.copy(preferences = prefs) }
                }
        }
        startMonitoringLoop()
        Log.i(TAG, "NetworkMonitorService.onCreate complete")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (foregroundDisallowed) {
            stopSelf()
            return START_NOT_STICKY
        }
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

    override fun onTaskRemoved(rootIntent: Intent?) {
        serviceScope.launch { runCatching { accumulator.flush(FlushTrigger.TERMINATION) } }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        runtimeHub.updateState { it.copy(isServiceRunning = false) }
        runCatching { unregisterReceiver(sleepFlushReceiver) }
        monitorJob?.cancel()
        val acc = if (::accumulator.isInitialized) accumulator else null
        if (acc != null) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { runCatching { acc.stop() } }
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun registerSleepReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
        }
        runCatching {
            ContextCompat.registerReceiver(this, sleepFlushReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }
    }

    private fun startForegroundNotification(): Boolean {
        return runCatching {
            val notif = buildTickerNotification("Monitoring started...", 0.0, 0.0)
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID_TICKER, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID_TICKER, notif)
            }
            runtimeHub.updateState { it.copy(isServiceRunning = true) }
            true
        }.getOrElse { err ->
            Log.w(TAG, "startForeground failed (${err.javaClass.simpleName}): ${err.message}")
            runtimeHub.updateState { it.copy(isServiceRunning = false) }
            false
        }
    }

    private fun startMonitoringLoop() {
        monitorJob?.cancel()
        connectivityObserverJob?.cancel()
        connectivityObserverJob = serviceScope.launch {
            routeResolver.connectivityVersion
                .drop(1)
                .collect { sampleWakeSignal.trySend(Unit) }
        }
        monitorJob = serviceScope.launch {
            while (isActive) {
                runCatching { performSingleSampleTick() }
                withTimeoutOrNull(computeAdaptiveDelayMs()) {
                    sampleWakeSignal.receive()
                }
            }
        }
    }

    private suspend fun performSingleSampleTick() {
        val route = routeResolver.resolveCurrentRoute()
        val rawIdentity = networkIdentifier.identifyCurrentNetwork()
        val persistedBefore = rawIdentity?.let { repository.db.networkDao().getById(it.fingerprintId) }
        val identity = if (
            rawIdentity != null &&
            (persistedBefore?.userOverrideHotspot != null || persistedBefore?.userFriendlyName != null)
        ) {
            networkIdentifier.identifyCurrentNetwork(
                userOverrideHotspot = persistedBefore.userOverrideHotspot,
                userFriendlyName = persistedBefore.userFriendlyName,
            )?.takeIf { it.fingerprintId == rawIdentity.fingerprintId } ?: rawIdentity.copy(
                isHotspot = persistedBefore.userOverrideHotspot ?: rawIdentity.isHotspot,
                confidence = if (persistedBefore.userOverrideHotspot != null) {
                    HotspotConfidence.USER_OVERRIDDEN
                } else {
                    rawIdentity.confidence
                },
                userFriendlyName = persistedBefore.userFriendlyName,
                userOverrideHotspot = persistedBefore.userOverrideHotspot,
            )
        } else {
            rawIdentity
        }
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
            isCellular = identity?.transportType == NetworkTransportType.CELLULAR,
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

        val (_, appEvents) = appQuotaEvaluator.evaluateIfDue(
            rules = appRules,
            isHotspotActive = identity?.isHotspot == true,
            isCellularActive = identity?.transportType == NetworkTransportType.CELLULAR,
            nowMs = nowMs,
        )
        var rulesModified = false
        for (ev in appEvents) {
            val usedLabel = SpeedFormatter.formatDataVolume(ev.usedBytes)
            val limLabel = SpeedFormatter.formatDataVolume(ev.rule.quotaBytes ?: 0L)
            val title = if (ev.isLimitReached) {
                "${ev.rule.displayName} reached its ${ev.rule.quotaPeriod} quota"
            } else {
                "${ev.rule.displayName} passed 80% quota"
            }
            fireAlertNotification(
                NetworkMonitorApplication.CHANNEL_QUOTA_ALERTS,
                ("app_${ev.rule.appId}_${ev.isLimitReached}").hashCode(),
                title,
                "$usedLabel / $limLabel",
            )
            if (ev.isLimitReached &&
                (ev.rule.quotaAction == AppQuotaAction.PAUSE || ev.rule.quotaAction == AppQuotaAction.QUIT) &&
                !ev.rule.hotspotShieldBlocked
            ) {
                repository.saveAppRule(ev.rule.copy(hotspotShieldBlocked = true))
                rulesModified = true
            }
        }
        if (rulesModified) {
            val updatedRules = repository.getAppRules()
            vpnGuardController.updateAppRules(updatedRules)
            runtimeHub.updateState { it.copy(appRules = updatedRules, vpnSnapshot = vpnGuardController.snapshot.value) }
        }

        // Evaluate Quota & Hotspot Surge alerts with exact billing cycle start
        val notifAllowed = hasPostNotificationsPermission()
        val locationAllowed = hasLocationOrNearbyWifiPermission()
        val topApp = liveApps.firstOrNull()
        val evalRes = identity?.let { id ->
            val bDay = netEntity?.billingCycleDay ?: 1
            val cycleStartSec = BillingCycleCalculator.cycleStartEpochSec(nowSec, bDay)
            val resetSec = BillingCycleCalculator.nextResetEpochSec(nowSec, bDay)
            quotaEvaluator.evaluate(
                networkId = id.fingerprintId,
                networkName = id.resolvedDisplayName(),
                isHotspot = id.isHotspot,
                cycleUsedBytes = curState.cycleUsedBytes,
                monthlyQuotaBytes = netEntity?.monthlyQuotaBytes,
                cycleStartEpochSec = cycleStartSec,
                nextResetEpochSec = resetSec,
                tickBytesDelta = tick?.let { it.bytesInDelta + it.bytesOutDelta } ?: 0L,
                tickRateBps = dlBps + ulBps,
                culpritAppId = topApp?.appId,
                culpritDisplayName = topApp?.displayName,
                notificationsAllowed = notifAllowed,
                nowEpochSec = nowSec,
            )
        }
        evalRes?.emittedAlerts?.forEach {
            fireAlertNotification(NetworkMonitorApplication.CHANNEL_QUOTA_ALERTS, it.id.hashCode(), it.title, it.body)
        }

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
                hasLocationPermission = locationAllowed,
                hasLocationServicesEnabled = routeResolver.isLocationServicesEnabled(),
            )
        }

        // Dispatch slow network/router/Vodafone/Telegram jobs asynchronously so 1Hz ticker never stalls
        val routeGatewayIp = route?.gatewayIp
        val wifiNet = route?.physicalNetwork
        if (nowSec - lastLatencyEpochSec >= 10L && latencyJob?.isActive != true) {
            lastLatencyEpochSec = nowSec
            latencyJob = serviceScope.launch {
                val lat = runCatching { diagnosticsEngine.probeLatency(routeGatewayIp, wifiNet) }.getOrNull()
                if (lat != null) runtimeHub.updateState { it.copy(latencyStats = lat) }
            }
        }
        if (nowSec - lastUpnpPollEpochSec >= 15L && routeGatewayIp != null && upnpJob?.isActive != true) {
            lastUpnpPollEpochSec = nowSec
            upnpJob = serviceScope.launch {
                runCatching { upnpProbe.probeGateway(routeGatewayIp) }
            }
        }
        if (nowSec - lastRouterPollEpochSec >= 10L &&
            routeGatewayIp != null &&
            route?.transportType == NetworkTransportType.WIFI &&
            routerPollJob?.isActive != true
        ) {
            lastRouterPollEpochSec = nowSec
            routerPollJob = serviceScope.launch {
                val rSnap = runCatching { hiLinkClient.fetchTelemetry(routeGatewayIp, wifiNetwork = wifiNet) }.getOrNull()
                if (rSnap != null) runtimeHub.updateState { it.copy(routerSnapshot = rSnap) }
            }
        }

        evaluateAndDispatchVodafoneGuard(nowSec, identity?.isHotspot == true)

        updateTickerNotification(identity, dlBps, ulBps)
        if (nowSec - lastWidgetUpdateEpochSec >= 30L) {
            lastWidgetUpdateEpochSec = nowSec
            serviceScope.launch { runCatching { VodafoneGlanceWidget().updateAll(applicationContext) } }
        }
    }

    private suspend fun evaluateAndDispatchVodafoneGuard(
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
                    serviceScope.launch {
                        runCatching {
                            companionClient.sendTelegramMessage(
                                state.companionConfig.telegramBotToken,
                                state.companionConfig.telegramChatId,
                                tgMsg,
                            )
                        }
                    }
                }
            }
            if (guardResult.shouldTriggerCutoff && state.guardConfig.macHotspotCutoffEnabled) {
                runtimeHub.setGatewayModeAndNotify(VodafoneGatewayMode.KILL_SWITCH)
                vpnGuardController.setGuardMode(
                    VodafoneGatewayMode.KILL_SWITCH,
                    runtimeHub.uiState.value.vodafoneState.gatewayConfig.customBlockedDomains,
                )
            }
            // Re-read freshest state so KILL_SWITCH or UI edits are never clobbered
            val freshest = runtimeHub.uiState.value.vodafoneState
            runtimeHub.persistVodafoneState(freshest.copy(trackerState = guardResult.updatedTracker))
        }

        val syncPeriodSec = guardResult.recommendedSyncIntervalSeconds.toLong().coerceAtLeast(30L)
        if (state.syncEnabled &&
            state.metadata.capturedRequests.isNotEmpty() &&
            nowSec - lastVodafoneSyncEpochSec >= syncPeriodSec &&
            vodafoneSyncJob?.isActive != true
        ) {
            lastVodafoneSyncEpochSec = nowSec
            vodafoneSyncJob = serviceScope.launch {
                val snapState = runtimeHub.uiState.value.vodafoneState
                val outcome = runCatching { vodafoneSyncEngine.syncVodafoneAccount(snapState, nowSec) }.getOrNull()
                    ?: return@launch
                hotSpotBurnSinceVodafoneSync = 0L
                val currentLatest = runtimeHub.uiState.value.vodafoneState
                runtimeHub.persistVodafoneState(
                    currentLatest.copy(
                        metadata = outcome.metadata,
                        oauthSession = outcome.updatedOAuthSession ?: currentLatest.oauthSession,
                        lastSyncAtEpochSec = outcome.syncedAtEpochSec,
                        lastStatus = outcome.lastErrorMessage ?: "OK",
                        lastSyncHadAuthError = outcome.authFailureCount > 0,
                    )
                )
            }
        }

        val latestState = runtimeHub.uiState.value.vodafoneState
        if (latestState.companionConfig.isTelegramConfigured &&
            latestState.companionConfig.telegramPollingEnabled &&
            nowSec - lastTelegramPollEpochSec >= 20L &&
            telegramPollJob?.isActive != true
        ) {
            lastTelegramPollEpochSec = nowSec
            telegramPollJob = serviceScope.launch {
                pollAndHandleTelegramCommands(latestState, nowSec)
            }
        }
    }

    private suspend fun pollAndHandleTelegramCommands(
        initialState: VodafoneAccountState,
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

        var updated = runtimeHub.uiState.value.vodafoneState
        for (cmd in poll.commands) {
            cmd.callbackQueryId?.let { cbId ->
                runCatching { companionClient.answerTelegramCallback(cfg.telegramBotToken, cbId) }
            }
            when (cmd.command) {
                VodafoneTelegramCommand.REFRESH -> {
                    val outcome = runCatching { vodafoneSyncEngine.syncVodafoneAccount(updated, nowSec) }.getOrNull()
                    if (outcome != null) {
                        hotSpotBurnSinceVodafoneSync = 0L
                        updated = runtimeHub.uiState.value.vodafoneState.copy(
                            metadata = outcome.metadata,
                            oauthSession = outcome.updatedOAuthSession ?: updated.oauthSession,
                            lastSyncAtEpochSec = outcome.syncedAtEpochSec,
                            lastStatus = outcome.lastErrorMessage ?: "OK",
                            lastSyncHadAuthError = outcome.authFailureCount > 0,
                        )
                    }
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
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        return if (pm?.isInteractive != false) 3_000L else 10_000L
    }

    private fun updateTickerNotification(identity: NetworkIdentity?, dlBps: Double, ulBps: Double) {
        val cur = runtimeHub.uiState.value
        val netLabel = identity?.resolvedDisplayName() ?: "Offline"
        val vfLabel = cur.vodafoneEffectiveDataBytes?.let { " • VF ${SpeedFormatter.formatDataVolume(it)}" }.orEmpty()
        val cycleLabel = SpeedFormatter.formatDataVolume(cur.cycleUsedBytes)
        val subtitle = "$netLabel • Cycle $cycleLabel$vfLabel"
        val nm = getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            nm.notify(NOTIF_ID_TICKER, buildTickerNotification(subtitle, dlBps, ulBps))
        }
    }

    private fun buildTickerNotification(subtitle: String, dlBps: Double, ulBps: Double): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val cur = runtimeHub.uiState.value
        val unit = cur.preferences.speedDisplayUnit
        val dlStr = SpeedFormatter.format(dlBps, unit)
        val ulStr = SpeedFormatter.format(ulBps, unit)
        val title = when (cur.preferences.contentMode) {
            MenuBarContentMode.DOWN_ONLY -> "↓ $dlStr"
            MenuBarContentMode.DOWN_UP_PING -> {
                val ping = cur.latencyStats.internetPingMs?.let { "${it.toInt()}ms" } ?: "--ms"
                "↓ $dlStr  ↑ $ulStr  • $ping"
            }
            MenuBarContentMode.DOWN_UP_REMAINING -> {
                val rem = (cur.vodafoneEffectiveDataBytes ?: cur.vodafoneState.metadata.remainingDataBytes)
                    ?.let { SpeedFormatter.formatDataVolume(it) } ?: "--"
                "↓ $dlStr  ↑ $ulStr  • $rem"
            }
            MenuBarContentMode.DOWN_AND_UP -> "↓ $dlStr   ↑ $ulStr"
        }
        val builder = NotificationCompat.Builder(this, NetworkMonitorApplication.CHANNEL_LIVE_TICKER)
            .setSmallIcon(R.drawable.ic_stat_network_monitor)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(pi)
        if (cur.preferences.tickerStyle == TickerDisplayStyle.STACKED_TWO_LINE) {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText("↓ $dlStr\n↑ $ulStr\n$subtitle"))
        }
        return builder.build()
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
            .setSmallIcon(R.drawable.ic_stat_network_monitor)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        runCatching { nm.notify(id, notif) }
    }

    private fun hasPostNotificationsPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= 33) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    private fun hasLocationOrNearbyWifiPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (fine) return true
        return Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED
    }

    companion object {
        private const val TAG = "NetworkMonitorSvc"
        const val ACTION_START = "com.myapps.networkmonitor.SERVICE_START"
        const val ACTION_STOP = "com.myapps.networkmonitor.SERVICE_STOP"
        private const val NOTIF_ID_TICKER = 1001
    }
}

class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) return
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val enabled = runCatching {
                    PreferencesStore(context.applicationContext).preferencesFlow.first().launchAtBootEnabled
                }.getOrDefault(true)
                if (enabled) {
                    val svc = Intent(context, NetworkMonitorService::class.java).apply {
                        action = NetworkMonitorService.ACTION_START
                    }
                    runCatching {
                        ContextCompat.startForegroundService(context, svc)
                    }.onFailure { err ->
                        Log.w("NetworkMonitorBoot", "Boot FGS start skipped: ${err.javaClass.simpleName}: ${err.message}")
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
