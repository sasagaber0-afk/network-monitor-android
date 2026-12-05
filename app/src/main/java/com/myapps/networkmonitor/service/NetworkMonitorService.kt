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
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.myapps.networkmonitor.MainActivity
import com.myapps.networkmonitor.NetworkMonitorApplication
import com.myapps.networkmonitor.R
import com.myapps.networkmonitor.core.companion.VodafoneCompanionSyncClient
import com.myapps.networkmonitor.core.companion.VodafoneTelegramCommand
import com.myapps.networkmonitor.core.database.AccountingCheckpointEntity
import com.myapps.networkmonitor.core.database.FlushTrigger
import com.myapps.networkmonitor.core.database.NetworkDatabaseRepository
import com.myapps.networkmonitor.core.database.PreferencesStore
import com.myapps.networkmonitor.core.database.UsageAccumulator
import com.myapps.networkmonitor.core.database.toQuotaConfig
import com.myapps.networkmonitor.core.model.AppQuotaAction
import com.myapps.networkmonitor.core.model.BillingCycleCalculator
import com.myapps.networkmonitor.core.model.HotspotConfidence
import com.myapps.networkmonitor.core.model.MenuBarContentMode
import com.myapps.networkmonitor.core.model.NetworkIdentity
import com.myapps.networkmonitor.core.model.NetworkQuotaConfig
import com.myapps.networkmonitor.core.model.NetworkSnapshot
import com.myapps.networkmonitor.core.model.NetworkTransportType
import com.myapps.networkmonitor.core.model.QuotaAlertEvaluator
import com.myapps.networkmonitor.core.model.QuotaPeriodType
import com.myapps.networkmonitor.core.model.SpeedFormatter
import com.myapps.networkmonitor.core.model.TickerDisplayStyle
import com.myapps.networkmonitor.core.model.TrafficTick
import com.myapps.networkmonitor.core.model.VisualAlertState
import com.myapps.networkmonitor.core.model.VodafoneAccountState
import com.myapps.networkmonitor.core.model.VodafoneGatewayMode
import com.myapps.networkmonitor.core.model.VodafoneGuardEvaluator
import com.myapps.networkmonitor.core.monitoring.AndroidNetworkIdentifier
import com.myapps.networkmonitor.core.monitoring.AndroidPerAppTrafficMonitor
import com.myapps.networkmonitor.core.monitoring.AndroidRouteResolver
import com.myapps.networkmonitor.core.monitoring.AndroidTrafficMonitor
import com.myapps.networkmonitor.core.monitoring.AppQuotaEvaluator
import com.myapps.networkmonitor.core.monitoring.UPnPRouterTrafficProbe
import com.myapps.networkmonitor.core.network.NetworkDiagnosticsEngine
import com.myapps.networkmonitor.core.router.RouterProviderRegistry
import com.myapps.networkmonitor.core.security.SecretVault
import com.myapps.networkmonitor.core.security.TinkSecretVault
import com.myapps.networkmonitor.core.vodafone.VodafoneQuotaSyncEngine
import com.myapps.networkmonitor.core.vpn.TunnelRuntimeStats
import com.myapps.networkmonitor.core.vpn.VpnGuardController
import com.myapps.networkmonitor.widget.VodafoneGlanceWidget
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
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
import java.time.LocalDate
import java.time.ZoneId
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
    @Inject lateinit var routerProviderRegistry: RouterProviderRegistry
    @Inject lateinit var vodafoneSyncEngine: VodafoneQuotaSyncEngine
    @Inject lateinit var companionClient: VodafoneCompanionSyncClient
    @Inject lateinit var vpnGuardController: VpnGuardController
    @Inject lateinit var accumulator: UsageAccumulator
    @Inject lateinit var secretVault: SecretVault

    private val coroutineErrorHandler = CoroutineExceptionHandler { _, err ->
        Log.e(TAG, "Uncaught service coroutine exception: ${err.javaClass.simpleName}: ${err.message}")
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + coroutineErrorHandler)
    private val quotaEvaluator = QuotaAlertEvaluator()
    private val appQuotaEvaluator by lazy { AppQuotaEvaluator(applicationContext) }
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
    private var lastCheckpointSaveEpochSec = 0L
    private var startupCheckpointPending: AccountingCheckpointEntity? = null
    private var lastObservedGatewayIp: String? = null
    private var lastObservedNetworkId: String? = null
    private var wasDisconnected = false
    private var lastOwnVpnRunning: Boolean? = null
    private val lastQuotaSignatureByNet = mutableMapOf<String, String>()
    private val seededQuotaPeriodKeys = mutableSetOf<String>()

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
        accumulator.start(serviceScope)
        registerSleepReceiver()
        serviceScope.launch {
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
        runCatching { routeResolver.unregisterCallbacks() }
        monitorJob?.cancel()
        if (::accumulator.isInitialized) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { runCatching { accumulator.stop() } }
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
            // Hydrate runtime state, VPN rules, and checkpoint BEFORE Tick 1 to avoid startup checkpoint race
            runCatching {
                runtimeHub.ensureLoaded()
                vpnGuardController.hydrateFromRepositoryIfNeeded(repository)
                startupCheckpointPending = repository.getAccountingCheckpoint()
            }.onFailure { err ->
                Log.e(TAG, "Initial state hydration failed: ${err.javaClass.simpleName}: ${err.message}")
            }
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
        val vpnSnap = vpnGuardController.snapshot.value
        val ownVpnRunning = vpnSnap.isRunning
        val ownVpnRx = if (ownVpnRunning) TunnelRuntimeStats.dlPayload.get() else 0L
        val ownVpnTx = if (ownVpnRunning) TunnelRuntimeStats.ulPayload.get() else 0L

        val handoverBeforeSample = rawIdentity != null &&
            ((lastObservedNetworkId != null && lastObservedNetworkId != rawIdentity.fingerprintId) || wasDisconnected)
        val vpnToggled = lastOwnVpnRunning != null && lastOwnVpnRunning != ownVpnRunning
        if (rawIdentity == null || handoverBeforeSample || vpnToggled) {
            trafficMonitor.resetBaseline()
        }
        lastOwnVpnRunning = ownVpnRunning

        val sample = trafficMonitor.sampleDetailed(
            route = route,
            ownVpnRunning = ownVpnRunning,
            ownVpnRxBytes = ownVpnRx,
            ownVpnTxBytes = ownVpnTx,
        )

        val identity = if (
            rawIdentity != null &&
            (persistedBefore?.userOverrideHotspot != null ||
                persistedBefore?.userFriendlyName != null ||
                sample != null)
        ) {
            networkIdentifier.identifyCurrentNetwork(
                userOverrideHotspot = persistedBefore?.userOverrideHotspot,
                userFriendlyName = persistedBefore?.userFriendlyName,
                measurementSource = sample?.measurementSource ?: rawIdentity.measurementSource,
                measurementQuality = sample?.measurementQuality ?: rawIdentity.measurementQuality,
            )?.takeIf { it.fingerprintId == rawIdentity.fingerprintId } ?: rawIdentity.copy(
                isHotspot = persistedBefore?.userOverrideHotspot ?: rawIdentity.isHotspot,
                confidence = if (persistedBefore?.userOverrideHotspot != null) {
                    HotspotConfidence.USER_OVERRIDDEN
                } else {
                    rawIdentity.confidence
                },
                userFriendlyName = persistedBefore?.userFriendlyName,
                userOverrideHotspot = persistedBefore?.userOverrideHotspot,
                measurementSource = sample?.measurementSource ?: rawIdentity.measurementSource,
                measurementQuality = sample?.measurementQuality ?: rawIdentity.measurementQuality,
            )
        } else {
            rawIdentity
        }
        val snapshot = networkIdentifier.currentSnapshot.value

        val nowMs = System.currentTimeMillis()
        val nowSec = nowMs / 1000L

        if (identity == null) {
            wasDisconnected = true
            accumulator.setActiveNetwork(null)
            if (lastObservedNetworkId != null || lastObservedGatewayIp != null) {
                clearStaleRouterState(newGatewayIp = null)
                lastObservedNetworkId = null
                lastObservedGatewayIp = null
            }
            runtimeHub.refreshCycleUsageForNetwork(null, null)
        } else {
            wasDisconnected = false
            if (lastObservedNetworkId != identity.fingerprintId || lastObservedGatewayIp != route?.gatewayIp) {
                clearStaleRouterState(newGatewayIp = route?.gatewayIp)
                lastObservedNetworkId = identity.fingerprintId
                lastObservedGatewayIp = route?.gatewayIp
            }
            accumulator.setActiveNetwork(identity)

            // Recover bounded same-boot traffic across short process restarts once per service boot
            val pendingCp = startupCheckpointPending
            if (pendingCp != null && sample != null) {
                startupCheckpointPending = null
                val recovered = AndroidTrafficMonitor.computeRecoverableSameBootGap(
                    checkpoint = pendingCp,
                    activeNetworkId = identity.fingerprintId,
                    activeInterfaceName = identity.interfaceName,
                    currentBootIdMs = trafficMonitor.currentBootIdMs(),
                    currentRawRx = sample.rawRxBytes,
                    currentRawTx = sample.rawTxBytes,
                    currentVpnRx = sample.vpnOverlapRxBytes,
                    currentVpnTx = sample.vpnOverlapTxBytes,
                    nowEpochSec = nowSec,
                )
                if (recovered != null && (recovered.first > 0L || recovered.second > 0L)) {
                    accumulator.record(
                        TrafficTick(
                            interfaceName = identity.interfaceName,
                            bytesInDelta = recovered.first,
                            bytesOutDelta = recovered.second,
                            bytesInPerSec = 0.0,
                            bytesOutPerSec = 0.0,
                            isInterfaceReset = false,
                            timestampEpochMs = nowMs,
                        )
                    )
                }
            } else if (sample != null) {
                startupCheckpointPending = null
            }

            if (sample != null) {
                accumulator.record(sample.tick)
                if (identity.isHotspot || vpnSnap.isRunning) {
                    hotSpotBurnSinceVodafoneSync += sample.tick.bytesInDelta + sample.tick.bytesOutDelta
                }
                if (nowSec - lastCheckpointSaveEpochSec >= 5L) {
                    lastCheckpointSaveEpochSec = nowSec
                    repository.saveAccountingCheckpoint(
                        AccountingCheckpointEntity(
                            scopeKey = "device_primary",
                            networkId = identity.fingerprintId,
                            connectionType = identity.connectionType.wireValue,
                            interfaceName = identity.interfaceName,
                            bootIdMs = trafficMonitor.currentBootIdMs(),
                            lastRawRx = sample.rawRxBytes,
                            lastRawTx = sample.rawTxBytes,
                            lastVpnRx = sample.vpnOverlapRxBytes,
                            lastVpnTx = sample.vpnOverlapTxBytes,
                            measurementSource = sample.measurementSource.wireValue,
                            lastSampleEpoch = nowSec,
                            updatedAt = nowSec,
                        )
                    )
                }
            }
        }

        val netEntity = identity?.let { repository.db.networkDao().getById(it.fingerprintId) }
        if (identity != null) {
            runtimeHub.refreshCycleUsageForNetwork(
                netId = identity.fingerprintId,
                netEntity = netEntity,
                measurementQuality = identity.measurementQuality,
            )
        }

        var appRules = runtimeHub.uiState.value.appRules
        val unblockedRules = appQuotaEvaluator.appsToUnblockOnPeriodRollover(appRules, nowMs)
        if (unblockedRules.isNotEmpty()) {
            for (rule in unblockedRules) {
                repository.saveAppRule(rule)
            }
            appRules = repository.getAppRules()
            vpnGuardController.updateAppRules(appRules)
        }

        val liveApps = perAppMonitor.sampleLiveApps(
            isCellular = identity?.transportType == NetworkTransportType.CELLULAR,
            pausedPackages = appRules.filter { it.hotspotShieldBlocked }.map { it.appId }.toSet(),
            rulePackages = appRules.map { it.appId }.toSet(),
            vpnUidTotals = vpnSnap.perUidBytes,
        )

        val curState = runtimeHub.uiState.value
        val dlBps = sample?.tick?.bytesInPerSec ?: 0.0
        val ulBps = sample?.tick?.bytesOutPerSec ?: 0.0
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
            appRules = repository.getAppRules()
            vpnGuardController.updateAppRules(appRules)
        }

        // Evaluate Quota & Hotspot Surge alerts with exact daily or billing cycle period + persisted dedup
        val notifAllowed = hasPostNotificationsPermission()
        val locationAllowed = hasLocationOrNearbyWifiPermission()
        val topApp = liveApps.firstOrNull()
        val quotaCfg = netEntity?.toQuotaConfig() ?: identity?.let { NetworkQuotaConfig(it.fingerprintId) }
        val evalRes = if (identity != null && quotaCfg != null) {
            val (periodStartSec, resetSec, periodKey) = if (quotaCfg.periodType == QuotaPeriodType.DAILY) {
                val todayLocal = LocalDate.now()
                val start = todayLocal.atStartOfDay(ZoneId.systemDefault()).toEpochSecond()
                val nextDay = todayLocal.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toEpochSecond()
                Triple(start, nextDay, "daily_$todayLocal")
            } else {
                val bDay = quotaCfg.billingCycleDay
                val start = BillingCycleCalculator.cycleStartEpochSec(nowSec, bDay)
                val nextReset = BillingCycleCalculator.nextResetEpochSec(nowSec, bDay)
                Triple(start, nextReset, "monthly_$start")
            }
            val seedKey = "${identity.fingerprintId}_$periodKey"
            val qSig = "${quotaCfg.enabled}|${quotaCfg.quotaBytes}|${quotaCfg.periodType}|${quotaCfg.warningThresholdsPct}"
            val prevSig = lastQuotaSignatureByNet.put(identity.fingerprintId, qSig)
            if (prevSig != null && prevSig != qSig) {
                quotaEvaluator.resetQuotaState(identity.fingerprintId)
                seededQuotaPeriodKeys.removeAll { it.startsWith("${identity.fingerprintId}_") }
            }
            if (seededQuotaPeriodKeys.add(seedKey)) {
                val persistedThresholds = repository.getFiredQuotaThresholds(identity.fingerprintId, periodKey)
                if (persistedThresholds.isNotEmpty()) {
                    quotaEvaluator.seedFiredThresholds(identity.fingerprintId, periodKey, persistedThresholds)
                }
            }
            val periodUsedBytes = if (quotaCfg.periodType == QuotaPeriodType.DAILY) {
                curState.todayBytesIn + curState.todayBytesOut
            } else {
                curState.cycleUsedBytes
            }
            val effectiveLimit = quotaCfg.quotaBytes?.takeIf { quotaCfg.enabled && it > 0L }
            val result = quotaEvaluator.evaluate(
                networkId = identity.fingerprintId,
                networkName = identity.resolvedDisplayName(),
                isHotspot = identity.isHotspot,
                cycleUsedBytes = periodUsedBytes,
                monthlyQuotaBytes = effectiveLimit,
                cycleStartEpochSec = periodStartSec,
                nextResetEpochSec = resetSec,
                tickBytesDelta = sample?.tick?.let { it.bytesInDelta + it.bytesOutDelta } ?: 0L,
                tickRateBps = dlBps + ulBps,
                culpritAppId = topApp?.appId,
                culpritDisplayName = topApp?.displayName,
                notificationsAllowed = notifAllowed,
                nowEpochSec = nowSec,
                warningThresholdsPct = quotaCfg.warningThresholdsPct,
                periodType = quotaCfg.periodType,
                periodKey = periodKey,
            )
            result.emittedAlerts.forEach { ev ->
                if (ev.threshold in 1..100) {
                    repository.recordFiredQuotaThreshold(identity.fingerprintId, periodKey, ev.threshold, nowSec)
                }
            }
            result
        } else {
            null
        }

        evalRes?.emittedAlerts?.forEach {
            fireAlertNotification(NetworkMonitorApplication.CHANNEL_QUOTA_ALERTS, it.id.hashCode(), it.title, it.body)
        }

        runtimeHub.updateState { s ->
            s.copy(
                activeNetwork = identity,
                networkSnapshot = snapshot,
                currentDownloadBps = dlBps,
                currentUploadBps = ulBps,
                speedHistory = nextHistory,
                liveApps = liveApps,
                appRules = appRules,
                vpnSnapshot = vpnGuardController.snapshot.value,
                visualAlertState = if (identity == null) VisualAlertState() else (evalRes?.visualState ?: s.visualAlertState),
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
                val info = runCatching {
                    routerProviderRegistry.fetchRouterInfo(gatewayIp = routeGatewayIp, wifiNetwork = wifiNet)
                }.getOrNull()
                if (info != null && routeGatewayIp == lastObservedGatewayIp) {
                    runtimeHub.updateState {
                        it.copy(
                            genericRouterInfo = info,
                            routerSnapshot = info.rawTelemetry,
                        )
                    }
                }
            }
        }

        evaluateAndDispatchVodafoneGuard(nowSec, identity?.isHotspot == true)

        updateTickerNotification(identity, snapshot, dlBps, ulBps)
        if (nowSec - lastWidgetUpdateEpochSec >= 30L) {
            lastWidgetUpdateEpochSec = nowSec
            serviceScope.launch { runCatching { VodafoneGlanceWidget().updateAll(applicationContext) } }
        }
    }

    private fun clearStaleRouterState(newGatewayIp: String?) {
        val hasPwd = newGatewayIp?.let { gw ->
            runCatching { !secretVault.getSecret(TinkSecretVault.routerPasswordKey(gw)).isNullOrEmpty() }.getOrDefault(false)
        } ?: false
        runtimeHub.updateState {
            it.copy(
                genericRouterInfo = null,
                routerSnapshot = null,
                routerBlockedWebsites = emptyList(),
                routerNetMode = null,
                routerTimeRules = emptyList(),
                routerStaticLeases = emptyList(),
                routerSmsInbox = emptyList(),
                routerPolicies = emptyList(),
                routerDoHBlockActive = false,
                routerPerDeviceBlocks = emptyList(),
                routerCleanBrowsingResult = null,
                routerActionMessage = null,
                routerHasSavedPassword = hasPwd,
            )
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

    private fun updateTickerNotification(
        identity: NetworkIdentity?,
        snapshot: NetworkSnapshot?,
        dlBps: Double,
        ulBps: Double,
    ) {
        val cur = runtimeHub.uiState.value
        val netLabel = identity?.resolvedDisplayName() ?: snapshot?.displayName ?: "Disconnected"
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

@HiltWorker
class BootRecoveryWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val svc = Intent(applicationContext, NetworkMonitorService::class.java).apply {
            action = NetworkMonitorService.ACTION_START
        }
        val started = runCatching { ContextCompat.startForegroundService(applicationContext, svc) }.isSuccess
        runCatching { VodafoneGlanceWidget().updateAll(applicationContext) }
        return if (started) Result.success() else Result.success()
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
                    val started = runCatching {
                        ContextCompat.startForegroundService(context, svc)
                    }.onFailure { err ->
                        Log.w("NetworkMonitorBoot", "Boot FGS start disallowed; queuing WorkManager recovery: ${err.javaClass.simpleName}")
                    }.isSuccess
                    if (!started) {
                        runCatching {
                            val req = OneTimeWorkRequestBuilder<BootRecoveryWorker>().build()
                            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                                "nm_boot_recovery",
                                ExistingWorkPolicy.REPLACE,
                                req,
                            )
                        }
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
