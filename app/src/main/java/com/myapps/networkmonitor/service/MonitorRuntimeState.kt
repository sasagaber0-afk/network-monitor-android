package com.myapps.networkmonitor.service

import android.util.Log
import com.myapps.networkmonitor.core.analytics.AnalyticsPeriodReport
import com.myapps.networkmonitor.core.analytics.AnalyticsQuery
import com.myapps.networkmonitor.core.analytics.DailyUsagePoint
import com.myapps.networkmonitor.core.analytics.HourlyUsagePoint
import com.myapps.networkmonitor.core.analytics.QuotaForecastSummary
import com.myapps.networkmonitor.core.companion.VodafoneCompanionSyncClient
import com.myapps.networkmonitor.core.database.NetworkDatabaseRepository
import com.myapps.networkmonitor.core.database.NetworkEntity
import com.myapps.networkmonitor.core.database.UsageAccumulator
import com.myapps.networkmonitor.core.database.UserPreferences
import com.myapps.networkmonitor.core.database.toQuotaConfig
import com.myapps.networkmonitor.core.model.AppRuleRecord
import com.myapps.networkmonitor.core.model.BillingCycleCalculator
import com.myapps.networkmonitor.core.model.LatencyStats
import com.myapps.networkmonitor.core.model.LiveAppTraffic
import com.myapps.networkmonitor.core.model.MeasurementQuality
import com.myapps.networkmonitor.core.model.NetworkIdentity
import com.myapps.networkmonitor.core.model.NetworkQuotaConfig
import com.myapps.networkmonitor.core.model.NetworkQuotaStatus
import com.myapps.networkmonitor.core.model.NetworkSnapshot
import com.myapps.networkmonitor.core.model.PublicIpInfo
import com.myapps.networkmonitor.core.model.QuotaPeriodType
import com.myapps.networkmonitor.core.model.RouterDevicePolicyRecord
import com.myapps.networkmonitor.core.model.RouterHardwareTimeRule
import com.myapps.networkmonitor.core.model.RouterPerDeviceSiteBlock
import com.myapps.networkmonitor.core.model.RouterSMSMessage
import com.myapps.networkmonitor.core.model.RouterStaticDhcpLease
import com.myapps.networkmonitor.core.model.RouterTelemetrySnapshot
import com.myapps.networkmonitor.core.model.SpeedTestResult
import com.myapps.networkmonitor.core.model.VisualAlertState
import com.myapps.networkmonitor.core.model.VodafoneAccountState
import com.myapps.networkmonitor.core.model.VodafoneGatewayMode
import com.myapps.networkmonitor.core.network.CleanBrowsingVerificationResult
import com.myapps.networkmonitor.core.router.GenericRouterInfo
import com.myapps.networkmonitor.core.router.RouterNetModeConfig
import com.myapps.networkmonitor.core.router.RouterURLFilterEntry
import com.myapps.networkmonitor.core.security.SecretVault
import com.myapps.networkmonitor.core.security.TinkSecretVault
import com.myapps.networkmonitor.core.updater.UpdateCheckResult
import com.myapps.networkmonitor.core.vpn.VpnGuardSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

data class SpeedHistorySample(
    val downloadBps: Double,
    val uploadBps: Double,
    val epochMs: Long,
)

data class DashboardUiState(
    val isServiceRunning: Boolean = false,
    val activeNetwork: NetworkIdentity? = null,
    val networkSnapshot: NetworkSnapshot? = null,
    val knownNetworks: List<NetworkEntity> = emptyList(),
    val currentDownloadBps: Double = 0.0,
    val currentUploadBps: Double = 0.0,
    val todayBytesIn: Long = 0L,
    val todayBytesOut: Long = 0L,
    val cycleUsedBytes: Long = 0L,
    val cycleQuotaLimitBytes: Long? = null,
    val nextResetEpochSec: Long? = null,
    val activeQuotaConfig: NetworkQuotaConfig? = null,
    val activeQuotaStatus: NetworkQuotaStatus? = null,
    val speedHistory: List<SpeedHistorySample> = emptyList(),
    val visualAlertState: VisualAlertState = VisualAlertState(),
    val liveApps: List<LiveAppTraffic> = emptyList(),
    val appRules: List<AppRuleRecord> = emptyList(),
    val latencyStats: LatencyStats = LatencyStats(),
    val publicIpInfo: PublicIpInfo? = null,
    val speedTestResult: SpeedTestResult = SpeedTestResult(),
    val isSpeedTestRunning: Boolean = false,
    val genericRouterInfo: GenericRouterInfo? = null,
    val routerSnapshot: RouterTelemetrySnapshot? = null,
    val routerBlockedWebsites: List<RouterURLFilterEntry> = emptyList(),
    val routerDoHBlockActive: Boolean = false,
    val routerPerDeviceBlocks: List<RouterPerDeviceSiteBlock> = emptyList(),
    val routerNetMode: RouterNetModeConfig? = null,
    val routerTimeRules: List<RouterHardwareTimeRule> = emptyList(),
    val routerStaticLeases: List<RouterStaticDhcpLease> = emptyList(),
    val routerSmsInbox: List<RouterSMSMessage> = emptyList(),
    val routerPolicies: List<RouterDevicePolicyRecord> = emptyList(),
    val routerCleanBrowsingResult: CleanBrowsingVerificationResult? = null,
    val routerActionMessage: String? = null,
    val routerHasSavedPassword: Boolean = false,
    val vodafoneState: VodafoneAccountState = VodafoneAccountState(),
    val vodafoneEffectiveDataBytes: Long? = null,
    val vodafoneSyncInProgress: Boolean = false,
    val vodafoneCapturedCount: Int = 0,
    val vpnSnapshot: VpnGuardSnapshot = VpnGuardSnapshot(),
    val analyticsQuery: AnalyticsQuery = AnalyticsQuery(),
    val analyticsReport: AnalyticsPeriodReport? = null,
    val dailyUsageSeries: List<DailyUsagePoint> = emptyList(),
    val hourlyUsageSeries: List<HourlyUsagePoint> = emptyList(),
    val quotaForecast: QuotaForecastSummary? = null,
    val preferences: UserPreferences = UserPreferences(),
    val updateStatus: UpdateCheckResult? = null,
    val updateDownloadProgressPct: Int? = null,
    val downloadedApkPath: String? = null,
    val hasUsageStatsPermission: Boolean = false,
    val hasNotificationsPermission: Boolean = true,
    val hasLocationPermission: Boolean = false,
    val hasLocationServicesEnabled: Boolean = true,
    val isUiForeground: Boolean = true,
    val statusBannerMessage: String? = null,
)

@Singleton
class MonitorRuntimeHub @Inject constructor(
    private val repository: NetworkDatabaseRepository,
    private val secretVault: SecretVault,
    private val companionClient: VodafoneCompanionSyncClient,
    private val usageAccumulator: UsageAccumulator?,
) {
    constructor(
        repository: NetworkDatabaseRepository,
        secretVault: SecretVault,
        companionClient: VodafoneCompanionSyncClient,
    ) : this(repository, secretVault, companionClient, null)

    private val _uiState = MutableStateFlow(DashboardUiState())
    val uiState: StateFlow<DashboardUiState> = _uiState.asStateFlow()
    private val stateMutex = Mutex()
    @Volatile
    private var isHydrated: Boolean = false

    @Volatile
    var isUiForeground: Boolean = false
        set(value) {
            field = value
            _uiState.update { it.copy(isUiForeground = value) }
        }

    fun updateState(transform: (DashboardUiState) -> DashboardUiState) {
        _uiState.update(transform)
    }

    suspend fun ensureLoaded() {
        if (isHydrated) return
        stateMutex.withLock {
            if (isHydrated) return@withLock
            performHydrationLocked()
        }
    }

    suspend fun loadInitialPersistedState() = stateMutex.withLock {
        performHydrationLocked()
    }

    private suspend fun performHydrationLocked() {
        val vf = runCatching { repository.loadVodafoneState() }
            .onFailure { err -> Log.e(TAG, "Failed loading Vodafone state: ${err.javaClass.simpleName}") }
            .getOrNull()
        val withSecrets = vf?.let {
            runCatching { hydrateCompanionSecrets(it) }
                .onFailure { err -> Log.w(TAG, "Failed hydrating companion secrets: ${err.javaClass.simpleName}") }
                .getOrDefault(it)
        } ?: VodafoneAccountState()
        val rules = runCatching { repository.getAppRules() }
            .onFailure { err -> Log.e(TAG, "Failed loading app rules: ${err.javaClass.simpleName}") }
            .getOrDefault(emptyList())
        val networks = runCatching { repository.db.networkDao().getAll() }
            .onFailure { err -> Log.e(TAG, "Failed loading networks: ${err.javaClass.simpleName}") }
            .getOrDefault(emptyList())
        val activeGw = _uiState.value.activeNetwork?.gatewayIp
            ?: networks.firstOrNull { !it.gatewayIp.isNullOrBlank() }?.gatewayIp
        val hasRouterPwd = activeGw?.let { gw ->
            runCatching {
                !secretVault.getSecret(TinkSecretVault.routerPasswordKey(gw)).isNullOrEmpty()
            }.onFailure { err ->
                Log.w(TAG, "Failed reading router credential state: ${err.javaClass.simpleName}")
            }.getOrDefault(false)
        } ?: false
        _uiState.update {
            it.copy(
                vodafoneState = withSecrets,
                vodafoneEffectiveDataBytes = withSecrets.metadata.remainingDataBytes,
                appRules = rules,
                knownNetworks = networks,
                routerHasSavedPassword = hasRouterPwd,
            )
        }
        val activeId = _uiState.value.activeNetwork?.fingerprintId
        if (activeId != null) {
            val activeEntity = networks.firstOrNull { it.id == activeId }
            refreshCycleUsageForNetwork(activeId, activeEntity)
        }
        Log.i(
            TAG,
            "Hydrated initial state: networks=${networks.size}, rules=${rules.size}, " +
                "vodafoneConfigured=${withSecrets.syncEnabled}",
        )
        isHydrated = true
    }

    private companion object {
        const val TAG = "MonitorRuntimeHub"
    }

    suspend fun persistVodafoneState(state: VodafoneAccountState) = stateMutex.withLock {
        val bot = state.companionConfig.telegramBotToken.trim()
        val cf = state.companionConfig.cloudflareApiSecret.trim()
        val botKey = TinkSecretVault.telegramBotTokenKey(state.accountKey)
        val cfKey = TinkSecretVault.cloudflareSecretKey(state.accountKey)
        if (bot.isNotEmpty()) secretVault.putSecret(botKey, bot) else secretVault.deleteSecret(botKey)
        if (cf.isNotEmpty()) secretVault.putSecret(cfKey, cf) else secretVault.deleteSecret(cfKey)
        repository.saveVodafoneState(state)
        isHydrated = true
        _uiState.update { it.copy(vodafoneState = state) }
    }

    private fun hydrateCompanionSecrets(base: VodafoneAccountState): VodafoneAccountState {
        val bot = base.companionConfig.telegramBotToken.ifBlank {
            secretVault.getSecret(TinkSecretVault.telegramBotTokenKey(base.accountKey)).orEmpty()
        }
        val cf = base.companionConfig.cloudflareApiSecret.ifBlank {
            secretVault.getSecret(TinkSecretVault.cloudflareSecretKey(base.accountKey)).orEmpty()
        }
        return base.copy(
            companionConfig = base.companionConfig.copy(
                telegramBotToken = bot,
                cloudflareApiSecret = cf,
            )
        )
    }

    suspend fun setGatewayModeAndNotify(
        mode: VodafoneGatewayMode,
        customBlockedDomains: List<String>? = null,
    ) {
        ensureLoaded()
        val next = _uiState.value.vodafoneState.let {
            val domains = customBlockedDomains ?: it.gatewayConfig.customBlockedDomains
            it.copy(gatewayConfig = it.gatewayConfig.copy(mode = mode, customBlockedDomains = domains))
        }
        persistVodafoneState(next)
        if (next.companionConfig.isCloudflareConfigured) {
            runCatching {
                companionClient.updateCloudflareGuardPolicy(
                    workerUrl = next.companionConfig.cloudflareWorkerUrl,
                    apiSecret = next.companionConfig.cloudflareApiSecret,
                    mode = mode.workerModeValue,
                    customBlockedDomains = next.gatewayConfig.customBlockedDomains,
                )
            }
        }
    }

    suspend fun refreshCycleUsageForNetwork(
        netId: String?,
        netEntity: NetworkEntity?,
        measurementQuality: MeasurementQuality = MeasurementQuality.MEASURED,
    ) {
        if (netId == null) {
            _uiState.update {
                it.copy(
                    todayBytesIn = 0L,
                    todayBytesOut = 0L,
                    cycleUsedBytes = 0L,
                    cycleQuotaLimitBytes = null,
                    nextResetEpochSec = null,
                    activeQuotaConfig = null,
                    activeQuotaStatus = null,
                )
            }
            return
        }
        val nowSec = Instant.now().epochSecond
        val quotaCfg = netEntity?.toQuotaConfig() ?: NetworkQuotaConfig(networkId = netId)
        val billingDay = quotaCfg.billingCycleDay
        val dayStart = BillingCycleCalculator.cycleStartEpochSec(nowSec, billingDay)
        val cycleDb = repository.db.usageHourlyDao().sumSince(netId, dayStart)
        val cycleRam = usageAccumulator?.uncommittedTotalFor(netId, dayStart) ?: (0L to 0L)
        val todayStart = LocalDate.now()
            .atStartOfDay(ZoneId.systemDefault())
            .toEpochSecond()
        val todayDb = repository.db.usageHourlyDao().sumSince(netId, todayStart)
        val todayRam = usageAccumulator?.uncommittedTotalFor(netId, todayStart) ?: (0L to 0L)
        val nextReset = if (quotaCfg.periodType == QuotaPeriodType.DAILY) {
            LocalDate.now().plusDays(1).atStartOfDay(ZoneId.systemDefault()).toEpochSecond()
        } else {
            BillingCycleCalculator.nextResetEpochSec(nowSec, billingDay)
        }

        val todayIn = todayDb.totalIn + todayRam.first
        val todayOut = todayDb.totalOut + todayRam.second
        val cycleUsed = cycleDb.totalIn + cycleDb.totalOut + cycleRam.first + cycleRam.second
        val activePeriodUsed = if (quotaCfg.periodType == QuotaPeriodType.DAILY) todayIn + todayOut else cycleUsed
        val configuredLim = quotaCfg.quotaBytes?.takeIf { quotaCfg.enabled && it > 0L }
        val status = if (netEntity != null) {
            val rem = configuredLim?.let { (it - activePeriodUsed).coerceAtLeast(0L) }
            val ratio = if (configuredLim != null && configuredLim > 0L) {
                (activePeriodUsed.toDouble() / configuredLim.toDouble()).coerceIn(0.0, 2.0)
            } else {
                0.0
            }
            NetworkQuotaStatus(
                networkId = netId,
                configuredQuotaBytes = configuredLim,
                measuredUsageBytes = activePeriodUsed,
                remainingBytes = rem,
                usageRatio = ratio,
                periodType = quotaCfg.periodType,
                isReliable = measurementQuality == MeasurementQuality.MEASURED ||
                    measurementQuality == MeasurementQuality.ESTIMATED,
                measurementQuality = measurementQuality,
            )
        } else {
            null
        }

        _uiState.update {
            it.copy(
                todayBytesIn = todayIn,
                todayBytesOut = todayOut,
                cycleUsedBytes = cycleUsed,
                cycleQuotaLimitBytes = configuredLim,
                nextResetEpochSec = nextReset,
                activeQuotaConfig = quotaCfg,
                activeQuotaStatus = status,
            )
        }
    }
}
