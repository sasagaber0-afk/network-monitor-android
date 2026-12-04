package com.myapps.networkmonitor.service

import android.util.Log
import com.myapps.networkmonitor.core.analytics.DailyUsagePoint
import com.myapps.networkmonitor.core.analytics.QuotaForecastSummary
import com.myapps.networkmonitor.core.companion.VodafoneCompanionSyncClient
import com.myapps.networkmonitor.core.database.NetworkDatabaseRepository
import com.myapps.networkmonitor.core.database.NetworkEntity
import com.myapps.networkmonitor.core.database.UserPreferences
import com.myapps.networkmonitor.core.model.AppRuleRecord
import com.myapps.networkmonitor.core.model.BillingCycleCalculator
import com.myapps.networkmonitor.core.model.LatencyStats
import com.myapps.networkmonitor.core.model.LiveAppTraffic
import com.myapps.networkmonitor.core.model.NetworkIdentity
import com.myapps.networkmonitor.core.model.PublicIpInfo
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
    val knownNetworks: List<NetworkEntity> = emptyList(),
    val currentDownloadBps: Double = 0.0,
    val currentUploadBps: Double = 0.0,
    val todayBytesIn: Long = 0L,
    val todayBytesOut: Long = 0L,
    val cycleUsedBytes: Long = 0L,
    val cycleQuotaLimitBytes: Long? = null,
    val nextResetEpochSec: Long? = null,
    val speedHistory: List<SpeedHistorySample> = emptyList(),
    val visualAlertState: VisualAlertState = VisualAlertState(),
    val liveApps: List<LiveAppTraffic> = emptyList(),
    val appRules: List<AppRuleRecord> = emptyList(),
    val latencyStats: LatencyStats = LatencyStats(),
    val publicIpInfo: PublicIpInfo? = null,
    val speedTestResult: SpeedTestResult = SpeedTestResult(),
    val isSpeedTestRunning: Boolean = false,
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
    val dailyUsageSeries: List<DailyUsagePoint> = emptyList(),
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
) {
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
        val activeGw = _uiState.value.activeNetwork?.gatewayIp ?: networks.firstOrNull { !it.gatewayIp.isNullOrBlank() }?.gatewayIp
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

    suspend fun refreshCycleUsageForNetwork(netId: String, netEntity: NetworkEntity?) {
        val nowSec = Instant.now().epochSecond
        val billingDay = netEntity?.billingCycleDay ?: 1
        val dayStart = BillingCycleCalculator.cycleStartEpochSec(nowSec, billingDay)
        val sum = repository.db.usageHourlyDao().sumSince(netId, dayStart)
        val todayStart = java.time.LocalDate.now()
            .atStartOfDay(java.time.ZoneId.systemDefault())
            .toEpochSecond()
        val todaySum = repository.db.usageHourlyDao().sumSince(netId, todayStart)
        val nextReset = BillingCycleCalculator.nextResetEpochSec(nowSec, billingDay)
        _uiState.update {
            it.copy(
                todayBytesIn = todaySum.totalIn,
                todayBytesOut = todaySum.totalOut,
                cycleUsedBytes = sum.totalIn + sum.totalOut,
                cycleQuotaLimitBytes = netEntity?.monthlyQuotaBytes,
                nextResetEpochSec = nextReset,
            )
        }
    }
}
