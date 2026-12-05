package com.myapps.networkmonitor.ui

import android.app.LocaleManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.LocaleList
import android.util.Log
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.myapps.networkmonitor.BuildConfig
import com.myapps.networkmonitor.core.analytics.AnalyticsQuery
import com.myapps.networkmonitor.core.analytics.QuotaForecastSummary
import com.myapps.networkmonitor.core.analytics.UsageAnalyticsEngine
import com.myapps.networkmonitor.core.companion.VodafoneCompanionSyncClient
import com.myapps.networkmonitor.core.database.FlushTrigger
import com.myapps.networkmonitor.core.database.NetworkDatabaseRepository
import com.myapps.networkmonitor.core.database.NetworkEntity
import com.myapps.networkmonitor.core.database.PreferencesStore
import com.myapps.networkmonitor.core.database.UsageAccumulator
import com.myapps.networkmonitor.core.database.toModel
import com.myapps.networkmonitor.core.database.toQuotaConfig
import com.myapps.networkmonitor.core.model.AnalyticsTimeRange
import com.myapps.networkmonitor.core.model.AppQuotaAction
import com.myapps.networkmonitor.core.model.AppRuleRecord
import com.myapps.networkmonitor.core.model.BillingCycleCalculator
import com.myapps.networkmonitor.core.model.CleanBrowsingPreset
import com.myapps.networkmonitor.core.model.HotspotConfidence
import com.myapps.networkmonitor.core.model.MeasurementQuality
import com.myapps.networkmonitor.core.model.MenuBarContentMode
import com.myapps.networkmonitor.core.model.NetworkQuotaConfig
import com.myapps.networkmonitor.core.model.QuotaPeriodType
import com.myapps.networkmonitor.core.model.RouterAntennaMode
import com.myapps.networkmonitor.core.model.RouterDevicePolicyRecord
import com.myapps.networkmonitor.core.model.RouterHardwareTimeRule
import com.myapps.networkmonitor.core.model.RouterStaticDhcpLease
import com.myapps.networkmonitor.core.model.SpeedDisplayUnit
import com.myapps.networkmonitor.core.model.TickerDisplayStyle
import com.myapps.networkmonitor.core.model.VodafoneCompanionConfig
import com.myapps.networkmonitor.core.model.VodafoneGatewayMode
import com.myapps.networkmonitor.core.model.VodafoneGuardConfig
import com.myapps.networkmonitor.core.model.VodafoneOAuthSession
import com.myapps.networkmonitor.core.monitoring.AndroidNetworkIdentifier
import com.myapps.networkmonitor.core.monitoring.AndroidRouteResolver
import com.myapps.networkmonitor.core.network.NetworkDiagnosticsEngine
import com.myapps.networkmonitor.core.router.HuaweiHiLinkClient
import com.myapps.networkmonitor.core.router.RouterProviderRegistry
import com.myapps.networkmonitor.core.router.RouterURLFilterEntry
import com.myapps.networkmonitor.core.updater.AppUpdater
import com.myapps.networkmonitor.core.updater.ReleaseManifest
import com.myapps.networkmonitor.core.vodafone.CapturedWebEvent
import com.myapps.networkmonitor.core.vodafone.VodafoneArabicMessageParser
import com.myapps.networkmonitor.core.vodafone.VodafoneParsers
import com.myapps.networkmonitor.core.vodafone.VodafoneQuotaSyncEngine
import com.myapps.networkmonitor.core.vodafone.VodafoneShellAndCurl
import com.myapps.networkmonitor.core.vodafone.mergeWith
import com.myapps.networkmonitor.core.vodafone.sanitized
import com.myapps.networkmonitor.core.vpn.VpnGuardController
import com.myapps.networkmonitor.service.DashboardUiState
import com.myapps.networkmonitor.service.MonitorRuntimeHub
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import java.io.File
import java.time.Instant
import javax.inject.Inject

@HiltViewModel
class MainViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val runtimeHub: MonitorRuntimeHub,
    private val repository: NetworkDatabaseRepository,
    private val preferencesStore: PreferencesStore,
    private val routeResolver: AndroidRouteResolver,
    private val networkIdentifier: AndroidNetworkIdentifier,
    private val diagnosticsEngine: NetworkDiagnosticsEngine,
    private val hiLinkClient: HuaweiHiLinkClient,
    private val routerProviderRegistry: RouterProviderRegistry,
    private val vodafoneEngine: VodafoneQuotaSyncEngine,
    private val companionClient: VodafoneCompanionSyncClient,
    private val analyticsEngine: UsageAnalyticsEngine,
    private val usageAccumulator: UsageAccumulator,
    private val vpnController: VpnGuardController,
    private val appUpdater: AppUpdater,
) : ViewModel() {
    val uiState: StateFlow<DashboardUiState> = runtimeHub.uiState

    val isSelfUpdateSupported: Boolean get() = appUpdater.isSelfUpdateSupported && BuildConfig.SELF_UPDATE_ENABLED

    init {
        viewModelScope.launch {
            preferencesStore.preferencesFlow
                .catch { err -> Log.w("MainViewModel", "Preferences flow warning: ${err.javaClass.simpleName}") }
                .collect { prefs ->
                    runtimeHub.updateState { it.copy(preferences = prefs) }
                }
        }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { runtimeHub.ensureLoaded() }.onFailure { err ->
                Log.w("MainViewModel", "Initial UI hydration warning: ${err.javaClass.simpleName}")
            }
            if (runtimeHub.uiState.value.activeNetwork == null) {
                runCatching { networkIdentifier.refreshFromSystem() }.getOrNull()?.let { id ->
                    val entity = runCatching { repository.db.networkDao().getById(id.fingerprintId) }.getOrNull()
                    val resolved = if (entity?.userOverrideHotspot != null || entity?.userFriendlyName != null) {
                        networkIdentifier.identifyCurrentNetwork(entity.userOverrideHotspot, entity.userFriendlyName) ?: id
                    } else {
                        id
                    }
                    val snap = networkIdentifier.currentSnapshot.value
                    runtimeHub.updateState {
                        it.copy(
                            activeNetwork = it.activeNetwork ?: resolved,
                            networkSnapshot = it.networkSnapshot ?: snap,
                        )
                    }
                }
            }
        }
    }

    fun clearBannerMessage() {
        runtimeHub.updateState { it.copy(statusBannerMessage = null, routerActionMessage = null) }
    }

    fun setHotspotOverride(networkId: String, overrideHotspot: Boolean?) = viewModelScope.launch {
        val cur = repository.db.networkDao().getById(networkId) ?: return@launch
        repository.db.networkDao().updateOverrides(
            networkId = networkId,
            friendlyName = cur.userFriendlyName,
            userOverrideHotspot = overrideHotspot,
            monthlyQuotaBytes = cur.monthlyQuotaBytes,
            billingCycleDay = cur.billingCycleDay,
        )
        val active = uiState.value.activeNetwork
        if (active != null && active.fingerprintId == networkId) {
            val updatedIdentity = networkIdentifier.identifyCurrentNetwork(
                userOverrideHotspot = overrideHotspot,
                userFriendlyName = cur.userFriendlyName,
            )?.takeIf { it.fingerprintId == networkId } ?: active.copy(
                isHotspot = overrideHotspot ?: active.isHotspot,
                confidence = if (overrideHotspot != null) HotspotConfidence.USER_OVERRIDDEN else active.confidence,
                userOverrideHotspot = overrideHotspot,
            )
            val snap = networkIdentifier.currentSnapshot.value
            runtimeHub.updateState { it.copy(activeNetwork = updatedIdentity, networkSnapshot = snap) }
        }
        refreshKnownNetworksAndAnalytics(networkId)
    }

    fun setMonthlyQuota(networkId: String, quotaGb: Long?, billingDay: Int) = viewModelScope.launch {
        val cur = repository.db.networkDao().getById(networkId) ?: return@launch
        val bytes = quotaGb?.takeIf { it > 0L }?.let { it * 1_000_000_000L }
        val existingCfg = cur.toQuotaConfig()
        val cfg = NetworkQuotaConfig(
            networkId = networkId,
            enabled = bytes != null,
            quotaBytes = bytes,
            periodType = QuotaPeriodType.MONTHLY,
            billingCycleDay = billingDay.coerceIn(1, 31),
            unit = "GB",
            warningThresholdsPct = existingCfg.warningThresholdsPct,
        )
        persistAndApplyQuotaConfig(cfg)
    }

    fun saveNetworkQuotaConfig(config: NetworkQuotaConfig) = viewModelScope.launch {
        persistAndApplyQuotaConfig(config)
    }

    private suspend fun persistAndApplyQuotaConfig(config: NetworkQuotaConfig) {
        repository.saveNetworkQuotaConfig(config)
        val updated = repository.db.networkDao().getById(config.networkId)
        if (config.networkId == uiState.value.activeNetwork?.fingerprintId) {
            runtimeHub.refreshCycleUsageForNetwork(
                netId = config.networkId,
                netEntity = updated,
                measurementQuality = uiState.value.activeNetwork?.measurementQuality ?: MeasurementQuality.MEASURED,
            )
        }
        runQueryAnalyticsInternal(uiState.value.analyticsQuery)
        setStatus("Saved network quota settings.")
    }

    fun queryAnalytics(query: AnalyticsQuery) = viewModelScope.launch {
        runCatching {
            runQueryAnalyticsInternal(query)
        }.onFailure { err ->
            Log.w("MainViewModel", "Analytics query warning: ${err.javaClass.simpleName}: ${err.message}")
        }
    }

    fun refreshKnownNetworksAndAnalytics(selectedNetId: String? = null, daysBack: Int = 30) = viewModelScope.launch {
        runCatching {
            val nets = repository.db.networkDao().getAll()
            val targetId = selectedNetId ?: uiState.value.activeNetwork?.fingerprintId ?: nets.firstOrNull()?.id
            val mappedRange = when {
                daysBack <= 1 -> AnalyticsTimeRange.TODAY
                daysBack <= 7 -> AnalyticsTimeRange.CURRENT_WEEK
                daysBack <= 31 -> AnalyticsTimeRange.CURRENT_MONTH
                else -> AnalyticsTimeRange.ALL_TIME
            }
            val query = AnalyticsQuery(
                timeRange = mappedRange,
                networkId = targetId,
                connectionType = uiState.value.analyticsQuery.connectionType,
            )
            runQueryAnalyticsInternal(query, nets)
        }.onFailure { err ->
            Log.w("MainViewModel", "Analytics refresh warning: ${err.javaClass.simpleName}: ${err.message}")
        }
    }

    private suspend fun runQueryAnalyticsInternal(
        query: AnalyticsQuery,
        preloadedNets: List<NetworkEntity>? = null,
    ) {
        val nets = preloadedNets ?: repository.db.networkDao().getAll()
        val uncommitted = usageAccumulator.uncommittedSnapshot()
        val report = analyticsEngine.queryReport(query, uncommitted)
        val targetId = query.networkId ?: uiState.value.activeNetwork?.fingerprintId ?: nets.firstOrNull()?.id
        val netEntity = targetId?.let { id -> nets.firstOrNull { it.id == id } }
        val forecast = computeForecastForNetwork(targetId, netEntity)
        runtimeHub.updateState {
            it.copy(
                knownNetworks = nets,
                analyticsQuery = query,
                analyticsReport = report,
                dailyUsageSeries = report.dailySeries,
                hourlyUsageSeries = report.hourlySeries,
                quotaForecast = forecast,
            )
        }
    }

    private suspend fun computeForecastForNetwork(
        targetId: String?,
        netEntity: NetworkEntity?,
    ): QuotaForecastSummary? {
        if (netEntity == null || !netEntity.quotaEnabled) return null
        val quotaBytes = netEntity.monthlyQuotaBytes ?: return null
        if (targetId == null || quotaBytes <= 0L) return null
        val nowSec = Instant.now().epochSecond
        val cycleStart = BillingCycleCalculator.cycleStartEpochSec(nowSec, netEntity.billingCycleDay)
        val nextReset = BillingCycleCalculator.nextResetEpochSec(nowSec, netEntity.billingCycleDay)
        val cycleDb = repository.db.usageHourlyDao().sumSince(targetId, cycleStart)
        val cycleRam = usageAccumulator.uncommittedTotalFor(targetId, cycleStart)
        val cycleUsed = cycleDb.totalIn + cycleDb.totalOut + cycleRam.first + cycleRam.second
        val elapsedSec = (nowSec - cycleStart).coerceAtLeast(60L)
        val totalSec = (nextReset - cycleStart).coerceAtLeast(86_400L)
        return UsageAnalyticsEngine.forecastCycle(cycleUsed, quotaBytes, elapsedSec, totalSec)
    }

    fun deleteSavedNetwork(networkId: String) = viewModelScope.launch {
        usageAccumulator.discardNetwork(networkId)
        repository.db.networkDao().deleteById(networkId)
        if (uiState.value.activeNetwork?.fingerprintId == networkId) {
            runtimeHub.refreshCycleUsageForNetwork(null, null)
        }
        val curQuery = uiState.value.analyticsQuery
        val nextQuery = if (curQuery.networkId == networkId) curQuery.copy(networkId = null) else curQuery
        runQueryAnalyticsInternal(nextQuery)
        setStatus("Deleted saved network profile.")
    }

    fun stopMonitoringService() {
        val svc = Intent(context, com.myapps.networkmonitor.service.NetworkMonitorService::class.java).apply {
            action = com.myapps.networkmonitor.service.NetworkMonitorService.ACTION_STOP
        }
        runCatching { context.startService(svc) }
        setStatus("Monitoring service stopping.")
    }

    // MARK: - Router Actions (Huawei HiLink & Generic Gateway Registry)

    private fun currentGatewayIp(): String? =
        uiState.value.activeNetwork?.gatewayIp ?: uiState.value.routerSnapshot?.gatewayIp

    fun connectRouterWithPassword(username: String, password: String) = viewModelScope.launch {
        val gw = currentGatewayIp() ?: return@launch setRouterMsg("لا يوجد راوتر متصل حالياً.")
        val res = hiLinkClient.testAndSaveCredentials(gw, username, password, gw, routeResolver.resolveCurrentRoute()?.physicalNetwork)
        runtimeHub.updateState { it.copy(routerActionMessage = res.message, routerHasSavedPassword = res.isSuccess) }
        if (res.isSuccess) refreshRouterDetails()
    }

    fun refreshRouterDetails() = viewModelScope.launch {
        runCatching {
            val route = routeResolver.resolveCurrentRoute()
            val gw = route?.gatewayIp ?: currentGatewayIp()
            val wifiNet = route?.physicalNetwork
            val info = routerProviderRegistry.fetchRouterInfo(gatewayIp = gw, wifiNetwork = wifiNet)
            if (!info.isHuaweiHiLink || gw == null) {
                runtimeHub.updateState {
                    it.copy(
                        genericRouterInfo = info,
                        routerSnapshot = null,
                        routerBlockedWebsites = emptyList(),
                        routerNetMode = null,
                        routerTimeRules = emptyList(),
                        routerStaticLeases = emptyList(),
                        routerSmsInbox = emptyList(),
                        routerPerDeviceBlocks = emptyList(),
                        routerActionMessage = info.unavailableReason ?: it.routerActionMessage,
                    )
                }
                return@launch
            }
            val snap = info.rawTelemetry ?: hiLinkClient.fetchTelemetry(gw, wifiNetwork = wifiNet)
            val urls = hiLinkClient.fetchBlockedWebsites(gw, wifiNetwork = wifiNet)
            val netMode = hiLinkClient.fetchNetMode(gw, wifiNetwork = wifiNet)
            val (rules, _) = hiLinkClient.fetchHardwareTimeRules(gw, wifiNetwork = wifiNet)
            val leases = hiLinkClient.fetchStaticDhcpLeases(gw, wifiNetwork = wifiNet)
            val sms = hiLinkClient.fetchSmsInbox(gw, wifiNetwork = wifiNet)
            val perDev = snap?.let { hiLinkClient.fetchPerDeviceSiteBlocks(gw, it.devices, wifiNetwork = wifiNet) }.orEmpty()
            runtimeHub.updateState {
                it.copy(
                    genericRouterInfo = info,
                    routerSnapshot = snap ?: it.routerSnapshot,
                    routerBlockedWebsites = urls,
                    routerNetMode = netMode,
                    routerTimeRules = rules,
                    routerStaticLeases = leases,
                    routerSmsInbox = sms,
                    routerPerDeviceBlocks = perDev,
                )
            }
        }.onFailure { err ->
            setRouterMsg("Router refresh failed: ${err.message ?: err.javaClass.simpleName}")
        }
    }

    fun toggleRouterMobileData(enabled: Boolean) = viewModelScope.launch {
        val gw = currentGatewayIp() ?: return@launch
        val res = hiLinkClient.setMobileDataEnabled(gw, enabled, wifiNetwork = routeResolver.resolveCurrentRoute()?.physicalNetwork)
        setRouterMsg(res.message)
        if (res.isSuccess) refreshRouterDetails()
    }

    fun toggleRouterDeviceBlock(mac: String, hostName: String, blocked: Boolean) = viewModelScope.launch {
        val gw = currentGatewayIp() ?: return@launch
        val res = hiLinkClient.setDeviceBlocked(gw, mac, hostName, blocked, wifiNetwork = routeResolver.resolveCurrentRoute()?.physicalNetwork)
        setRouterMsg(res.message)
        if (res.isSuccess) refreshRouterDetails()
    }

    fun applyCleanBrowsingDns(preset: CleanBrowsingPreset, customPrimary: String = "", customSecondary: String = "") = viewModelScope.launch {
        val gw = currentGatewayIp() ?: return@launch
        val res = hiLinkClient.applyDnsPreset(gw, preset, customPrimary, customSecondary, wifiNetwork = routeResolver.resolveCurrentRoute()?.physicalNetwork)
        setRouterMsg(res.message)
        if (res.isSuccess) refreshRouterDetails()
    }

    fun verifyCleanBrowsingOnRouter() = viewModelScope.launch {
        val route = routeResolver.resolveCurrentRoute()
        val gw = route?.gatewayIp ?: currentGatewayIp() ?: return@launch
        val result = hiLinkClient.verifyCleanBrowsing(gw, route?.physicalNetwork)
        runtimeHub.updateState { it.copy(routerCleanBrowsingResult = result, routerActionMessage = result.summaryMessage) }
    }

    fun toggleDoHBypassBlocking(enabled: Boolean) = viewModelScope.launch {
        val gw = currentGatewayIp() ?: return@launch
        val res = hiLinkClient.setDoHBypassBlocking(gw, enabled, wifiNetwork = routeResolver.resolveCurrentRoute()?.physicalNetwork)
        runtimeHub.updateState { it.copy(routerDoHBlockActive = if (res.isSuccess) enabled else it.routerDoHBlockActive, routerActionMessage = res.message) }
    }

    fun saveBlockedWebsites(rules: List<RouterURLFilterEntry>) = viewModelScope.launch {
        val gw = currentGatewayIp() ?: return@launch
        val res = hiLinkClient.saveBlockedWebsitesNetworkWide(gw, rules, uiState.value.routerDoHBlockActive, wifiNetwork = routeResolver.resolveCurrentRoute()?.physicalNetwork)
        setRouterMsg(res.message)
        if (res.isSuccess) refreshRouterDetails()
    }

    fun blockWebsiteForDevice(deviceIp: String, domain: String) = viewModelScope.launch {
        val gw = currentGatewayIp() ?: return@launch
        val res = hiLinkClient.blockWebsiteForDevice(gw, deviceIp, domain, wifiNetwork = routeResolver.resolveCurrentRoute()?.physicalNetwork)
        setRouterMsg(res.message)
        if (res.isSuccess) refreshRouterDetails()
    }

    fun setRouterNetMode(modeCode: String, lteHex: String) = viewModelScope.launch {
        val gw = currentGatewayIp() ?: return@launch
        val netBand = uiState.value.routerNetMode?.networkBand ?: "2000000400000"
        val res = hiLinkClient.setNetMode(gw, modeCode, netBand, lteHex, wifiNetwork = routeResolver.resolveCurrentRoute()?.physicalNetwork)
        setRouterMsg(res.message)
        if (res.isSuccess) refreshRouterDetails()
    }

    fun setRouterAntennaMode(mode: RouterAntennaMode) = viewModelScope.launch {
        val gw = currentGatewayIp() ?: return@launch
        val res = hiLinkClient.setAntennaMode(gw, mode, wifiNetwork = routeResolver.resolveCurrentRoute()?.physicalNetwork)
        setRouterMsg(res.message)
        if (res.isSuccess) refreshRouterDetails()
    }

    fun saveRouterTimeRule(rule: RouterHardwareTimeRule, isNew: Boolean) = viewModelScope.launch {
        val gw = currentGatewayIp() ?: return@launch
        val res = hiLinkClient.saveHardwareTimeRule(gw, rule, isNew, wifiNetwork = routeResolver.resolveCurrentRoute()?.physicalNetwork)
        setRouterMsg(res.message)
        if (res.isSuccess) refreshRouterDetails()
    }

    fun deleteRouterTimeRule(rule: RouterHardwareTimeRule) = viewModelScope.launch {
        val gw = currentGatewayIp() ?: return@launch
        val res = hiLinkClient.deleteHardwareTimeRule(gw, rule, wifiNetwork = routeResolver.resolveCurrentRoute()?.physicalNetwork)
        setRouterMsg(res.message)
        if (res.isSuccess) refreshRouterDetails()
    }

    fun pinDeviceStaticIp(mac: String, hostname: String, ipAddress: String) = viewModelScope.launch {
        val gw = currentGatewayIp() ?: return@launch
        val existing = uiState.value.routerStaticLeases.filterNot { it.macAddress.equals(mac, ignoreCase = true) }
        val next = existing + RouterStaticDhcpLease((existing.size + 1).toString(), hostname, mac, ipAddress)
        val res = hiLinkClient.saveStaticDhcpLeases(gw, next, wifiNetwork = routeResolver.resolveCurrentRoute()?.physicalNetwork)
        setRouterMsg(res.message)
        if (res.isSuccess) refreshRouterDetails()
    }

    fun saveDevicePolicy(policy: RouterDevicePolicyRecord) = viewModelScope.launch {
        repository.upsertRouterPolicy(policy)
        val netId = uiState.value.activeNetwork?.fingerprintId ?: policy.networkId
        val list = repository.db.routerPolicyDao().getPolicies(netId).map { it.toModel() }
        runtimeHub.updateState { it.copy(routerPolicies = list, routerActionMessage = "تم حفظ سياسة الجهاز.") }
    }

    fun sendRouterSms(phone: String, text: String) = viewModelScope.launch {
        val gw = currentGatewayIp() ?: return@launch
        val res = hiLinkClient.sendSms(gw, phone, text, wifiNetwork = routeResolver.resolveCurrentRoute()?.physicalNetwork)
        setRouterMsg(res.message)
        if (res.isSuccess) refreshRouterDetails()
    }

    fun deleteRouterSms(index: String) = viewModelScope.launch {
        val gw = currentGatewayIp() ?: return@launch
        val res = hiLinkClient.deleteSms(gw, index, wifiNetwork = routeResolver.resolveCurrentRoute()?.physicalNetwork)
        setRouterMsg(res.message)
        if (res.isSuccess) refreshRouterDetails()
    }

    fun runRouterUssd(code: String) = viewModelScope.launch {
        val gw = currentGatewayIp() ?: return@launch
        val res = hiLinkClient.sendUssdCode(gw, code, wifiNetwork = routeResolver.resolveCurrentRoute()?.physicalNetwork)
        setRouterMsg(res.getOrElse { it.message ?: "USSD failed" })
    }

    fun setRouterMonthlyQuota(startDay: Int, gbLimit: Int, thresholdPct: Int, autoCutoff: Boolean) = viewModelScope.launch {
        val gw = currentGatewayIp() ?: return@launch
        val res = hiLinkClient.setMonthlyQuotaLimit(gw, startDay, gbLimit, thresholdPct, autoCutoff, wifiNetwork = routeResolver.resolveCurrentRoute()?.physicalNetwork)
        setRouterMsg(res.message)
        if (res.isSuccess) refreshRouterDetails()
    }

    fun rebootRouter() = viewModelScope.launch {
        val gw = currentGatewayIp() ?: return@launch
        val res = hiLinkClient.rebootRouter(gw, wifiNetwork = routeResolver.resolveCurrentRoute()?.physicalNetwork)
        setRouterMsg(res.message)
    }

    // MARK: - Vodafone Actions

    fun importVodafoneCurls(rawInput: String) = viewModelScope.launch {
        val trimmedInput = rawInput.trim()
        if (trimmedInput.isEmpty()) return@launch setStatus("No cURL commands, URLs, or Vodafone SMS text found.")
        val smsReply = if (!trimmedInput.contains("http", ignoreCase = true) &&
            !trimmedInput.startsWith("curl", ignoreCase = true)
        ) {
            VodafoneArabicMessageParser.parse(trimmedInput)
        } else {
            null
        }
        if (smsReply != null) {
            val nowSec = Instant.now().epochSecond
            val cur = uiState.value.vodafoneState
            val nextMeta = cur.metadata.copy(
                remainingDataBytes = smsReply.totalEstimatedBytes,
            ).sanitized()
            val nextState = cur.copy(
                metadata = nextMeta,
                lastSyncAtEpochSec = nowSec,
                lastStatus = "Imported Vodafone SMS (${smsReply.mb.toLong()} MB + ${smsReply.units.toLong()} units)",
            )
            runtimeHub.persistVodafoneState(nextState)
            runtimeHub.updateState { it.copy(vodafoneEffectiveDataBytes = nextMeta.remainingDataBytes) }
            return@launch setStatus("Imported Vodafone *365*0# SMS balance.")
        }
        val blocks = VodafoneShellAndCurl.splitMultipleCurlCommands(rawInput)
        if (blocks.isEmpty()) return@launch setStatus("No cURL commands, URLs, or Vodafone SMS text found.")
        val nowSec = Instant.now().epochSecond
        val current = uiState.value.vodafoneState
        var newMeta = current.metadata
        val captured = current.metadata.capturedRequests.toMutableList()
        var syncedCount = 0

        for (blk in blocks) {
            val parsed = runCatching { VodafoneShellAndCurl.parseCurlOrUrl(blk) }.getOrNull() ?: continue
            val key = VodafoneShellAndCurl.canonicalVodafoneEndpointKey(parsed.url)
            val builtCurl = VodafoneShellAndCurl.buildCurlCommand(parsed.url, parsed.method, parsed.headers, parsed.body)
            captured.removeAll { it.endpointKey == key }
            captured += com.myapps.networkmonitor.core.model.TelecomCapturedRequest(key, builtCurl, nowSec)
            val outcome = runCatching { vodafoneEngine.syncQuota(blk) }.getOrNull()
            if (outcome != null) {
                newMeta = newMeta.copy(remainingDataBytes = outcome.remainingBytes, totalDataBytes = outcome.detectedTotalQuotaBytes ?: newMeta.totalDataBytes)
                syncedCount++
            }
        }
        val nextState = current.copy(
            syncEnabled = true,
            metadata = newMeta.copy(capturedRequests = captured).sanitized(),
            lastSyncAtEpochSec = nowSec,
            lastStatus = "Imported ${blocks.size} endpoints ($syncedCount tested OK)",
        )
        runtimeHub.persistVodafoneState(nextState)
        setStatus("Imported ${blocks.size} Vodafone endpoint(s).")
        syncVodafoneNow()
    }

    fun importVodafoneHarBytes(bytes: ByteArray) = viewModelScope.launch(Dispatchers.IO) {
        runCatching {
            val res = VodafoneParsers.importVodafoneHar(bytes)
            val cur = uiState.value.vodafoneState
            val merged = cur.metadata.mergeWith(res.parsedMetadata).sanitized()
            val next = cur.copy(
                syncEnabled = true,
                metadata = merged,
                oauthSession = res.oauthSession ?: cur.oauthSession,
                lastSyncAtEpochSec = Instant.now().epochSecond,
                lastStatus = "HAR imported: ${res.importedEndpointCount} endpoints",
            )
            runtimeHub.persistVodafoneState(next)
            setStatus("HAR imported: ${res.importedEndpointCount} endpoints captured.")
        }.onFailure {
            setStatus("HAR parse error: ${it.message}")
        }
    }

    fun handleWebCaptureEvent(event: CapturedWebEvent) = viewModelScope.launch {
        val nowSec = Instant.now().epochSecond
        val cur = uiState.value.vodafoneState
        var nextMeta = cur.metadata
        var nextOAuth = cur.oauthSession

        when (event.kind) {
            "oauth" -> {
                val tokMeta = VodafoneParsers.extractTelecomMetadata(event.responseText, nowSec)
                if (tokMeta != null) nextMeta = nextMeta.mergeWith(tokMeta)
                val obj = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(event.responseText) as? kotlinx.serialization.json.JsonObject }.getOrNull()
                val accTok = (obj?.get("access_token") as? kotlinx.serialization.json.JsonPrimitive)?.content ?: ""
                val refTok = (obj?.get("refresh_token") as? kotlinx.serialization.json.JsonPrimitive)?.content ?: ""
                if (accTok.isNotEmpty()) {
                    nextOAuth = VodafoneOAuthSession(
                        tokenEndpoint = event.url.ifEmpty { VodafoneOAuthSession().tokenEndpoint },
                        accessToken = accTok,
                        refreshToken = refTok,
                        expiresAtEpochSec = VodafoneParsers.jwtExpiryEpochSec(accTok),
                        msisdn = VodafoneParsers.extractMsisdnFromJwt(accTok),
                    )
                }
            }
            "api" -> {
                VodafoneParsers.extractTelecomMetadata(event.responseText, nowSec)?.let { parsed ->
                    nextMeta = nextMeta.mergeWith(parsed)
                }
                if (VodafoneShellAndCurl.isValidVodafoneApiEndpoint(event.url)) {
                    val key = VodafoneShellAndCurl.canonicalVodafoneEndpointKey(event.url)
                    val curl = VodafoneShellAndCurl.buildCurlCommand(event.url, event.method, event.headers, event.body?.toByteArray())
                    val list = nextMeta.capturedRequests.filterNot { it.endpointKey == key } +
                        com.myapps.networkmonitor.core.model.TelecomCapturedRequest(key, curl, nowSec)
                    nextMeta = nextMeta.copy(capturedRequests = list)
                }
            }
            "dom" -> {
                VodafoneParsers.extractTelecomMetadataFromVisibleText(event.responseText)?.let { parsed ->
                    nextMeta = nextMeta.mergeWith(parsed)
                }
            }
        }
        val clean = nextMeta.sanitized()
        runtimeHub.persistVodafoneState(cur.copy(syncEnabled = true, metadata = clean, oauthSession = nextOAuth))
        runtimeHub.updateState {
            it.copy(
                vodafoneCapturedCount = clean.capturedRequests.size,
                vodafoneEffectiveDataBytes = clean.remainingDataBytes ?: it.vodafoneEffectiveDataBytes,
            )
        }
    }

    fun syncVodafoneNow() = viewModelScope.launch {
        runtimeHub.updateState { it.copy(vodafoneSyncInProgress = true) }
        try {
            val cur = uiState.value.vodafoneState
            val outcome = vodafoneEngine.syncVodafoneAccount(cur)
            val next = cur.copy(
                metadata = outcome.metadata,
                oauthSession = outcome.updatedOAuthSession ?: cur.oauthSession,
                lastSyncAtEpochSec = outcome.syncedAtEpochSec,
                lastStatus = outcome.lastErrorMessage ?: "Synced ${outcome.succeededRequestCount}/${outcome.totalRequestCount}",
                lastSyncHadAuthError = outcome.authFailureCount > 0,
            )
            runtimeHub.persistVodafoneState(next)
            runtimeHub.updateState {
                it.copy(
                    vodafoneEffectiveDataBytes = outcome.metadata.remainingDataBytes,
                    statusBannerMessage = outcome.lastErrorMessage ?: "Vodafone sync complete.",
                )
            }
        } catch (err: Throwable) {
            setStatus("Vodafone sync error: ${err.message ?: err.javaClass.simpleName}")
        } finally {
            runtimeHub.updateState { it.copy(vodafoneSyncInProgress = false) }
        }
    }

    fun updateVodafoneGuardConfig(guardConfig: VodafoneGuardConfig) = viewModelScope.launch {
        val next = uiState.value.vodafoneState.copy(guardConfig = guardConfig)
        runtimeHub.persistVodafoneState(next)
        setStatus("Saved Vodafone Guard thresholds.")
    }

    fun updateCompanionConfig(config: VodafoneCompanionConfig) = viewModelScope.launch {
        val next = uiState.value.vodafoneState.copy(companionConfig = config)
        runtimeHub.persistVodafoneState(next)
        setStatus("Saved Companion settings encrypted in Keystore.")
    }

    fun testTelegramNotification() = viewModelScope.launch {
        val state = uiState.value.vodafoneState
        runCatching {
            val msg = VodafoneCompanionSyncClient.formatTelegramStatusMessage(state, uiState.value.vodafoneEffectiveDataBytes)
            companionClient.sendTelegramMessage(state.companionConfig.telegramBotToken, state.companionConfig.telegramChatId, msg)
        }.onSuccess {
            setStatus("Telegram message delivered.")
        }.onFailure {
            setStatus("Telegram error: ${it.message}")
        }
    }

    fun pushToCloudflare(includeBundle: Boolean) = viewModelScope.launch {
        val state = uiState.value.vodafoneState
        runCatching {
            companionClient.pushToCloudflareWorker(
                state.companionConfig.cloudflareWorkerUrl,
                state.companionConfig.cloudflareApiSecret,
                state,
                uiState.value.vodafoneEffectiveDataBytes,
                includeBundle,
            )
        }.onSuccess {
            setStatus(it.message)
        }.onFailure {
            setStatus("Cloudflare push error: ${it.message}")
        }
    }

    private suspend fun applyGuardMode(
        mode: VodafoneGatewayMode,
        customBlockedDomains: List<String>,
    ) {
        runtimeHub.setGatewayModeAndNotify(mode, customBlockedDomains)
        vpnController.setGuardMode(mode, customBlockedDomains)
    }

    fun setGuardMode(
        mode: VodafoneGatewayMode,
        customBlockedDomains: List<String> = uiState.value.vodafoneState.gatewayConfig.customBlockedDomains,
    ) = viewModelScope.launch {
        applyGuardMode(mode, customBlockedDomains)
    }

    fun addCustomBlockedDomain(domain: String) = viewModelScope.launch {
        val clean = domain.lowercase().filterNot { it.isWhitespace() }.trim('.')
        if (clean.isEmpty()) return@launch
        runtimeHub.ensureLoaded()
        val curCfg = uiState.value.vodafoneState.gatewayConfig
        val nextDomains = (curCfg.customBlockedDomains + clean).distinct()
        applyGuardMode(curCfg.mode, nextDomains)
    }

    fun removeCustomBlockedDomain(domain: String) = viewModelScope.launch {
        runtimeHub.ensureLoaded()
        val curCfg = uiState.value.vodafoneState.gatewayConfig
        val nextDomains = curCfg.customBlockedDomains.filterNot { it.equals(domain, ignoreCase = true) }
        applyGuardMode(curCfg.mode, nextDomains)
    }

    // MARK: - Apps & Local VPN Guard

    fun toggleAppBlocked(packageName: String, displayName: String = packageName, blocked: Boolean) = viewModelScope.launch {
        val existing = uiState.value.appRules.firstOrNull { it.appId == packageName }
            ?: AppRuleRecord(appId = packageName, displayName = displayName)
        repository.saveAppRule(existing.copy(hotspotShieldBlocked = blocked))
        val updated = repository.getAppRules()
        vpnController.updateAppRules(updated)
        runtimeHub.updateState { it.copy(appRules = updated, vpnSnapshot = vpnController.snapshot.value) }
    }

    fun setAppBandwidthLimit(packageName: String, displayName: String = packageName, limitBps: Long?) = viewModelScope.launch {
        val existing = uiState.value.appRules.firstOrNull { it.appId == packageName }
            ?: AppRuleRecord(appId = packageName, displayName = displayName)
        repository.saveAppRule(existing.copy(downloadLimitBps = limitBps, uploadLimitBps = limitBps))
        val updated = repository.getAppRules()
        vpnController.updateAppRules(updated)
        runtimeHub.updateState { it.copy(appRules = updated, vpnSnapshot = vpnController.snapshot.value) }
    }

    fun setAppQuota(
        packageName: String,
        displayName: String = packageName,
        quotaMb: Long?,
        quotaPeriod: String = "daily",
        action: AppQuotaAction = AppQuotaAction.PAUSE,
        slowBps: Long? = null,
    ) = viewModelScope.launch {
        val existing = uiState.value.appRules.firstOrNull { it.appId == packageName }
            ?: AppRuleRecord(appId = packageName, displayName = displayName)
        val bytes = quotaMb?.takeIf { it > 0L }?.let { it * 1_048_576L }
        val updatedRule = existing.copy(
            displayName = displayName,
            quotaBytes = bytes,
            quotaPeriod = quotaPeriod,
            quotaAction = action,
            downloadLimitBps = if (bytes == null && existing.quotaBytes != null) null else (slowBps ?: existing.downloadLimitBps),
            uploadLimitBps = if (bytes == null && existing.quotaBytes != null) null else (slowBps ?: existing.uploadLimitBps),
            hotspotShieldBlocked = if (bytes == null) false else existing.hotspotShieldBlocked,
        )
        repository.saveAppRule(updatedRule)
        val updated = repository.getAppRules()
        vpnController.updateAppRules(updated)
        runtimeHub.updateState { it.copy(appRules = updated, vpnSnapshot = vpnController.snapshot.value) }
        setStatus(if (bytes != null) "Saved $quotaPeriod quota ($quotaMb MB) for $displayName." else "Cleared quota for $displayName.")
    }

    fun setGlobalSpeedLimit(limitBps: Long?) {
        vpnController.setGlobalSpeedLimit(limitBps)
        runtimeHub.updateState { it.copy(vpnSnapshot = vpnController.snapshot.value) }
    }

    fun startOrStopVpn(start: Boolean): Intent? {
        if (!start) {
            vpnController.stopVpnService()
            runtimeHub.updateState { it.copy(vpnSnapshot = vpnController.snapshot.value) }
            return null
        }
        val prepIntent = vpnController.prepareVpnIntent()
        if (prepIntent != null) return prepIntent
        vpnController.updateAppRules(uiState.value.appRules)
        vpnController.startVpnService()
        runtimeHub.updateState { it.copy(vpnSnapshot = vpnController.snapshot.value) }
        return null
    }

    fun onVpnPermissionGranted() {
        vpnController.updateAppRules(uiState.value.appRules)
        vpnController.startVpnService()
        runtimeHub.updateState { it.copy(vpnSnapshot = vpnController.snapshot.value) }
    }

    fun toggleLocalProxyServer(enabled: Boolean) {
        if (enabled) vpnController.startLocalProxy(port = 18890) else vpnController.stopLocalProxy()
        runtimeHub.updateState { it.copy(vpnSnapshot = vpnController.snapshot.value) }
    }

    // MARK: - Quality, Analytics Export, Preferences & Self-Update

    fun runQualityProbe() = viewModelScope.launch {
        runCatching {
            val route = routeResolver.resolveCurrentRoute()
            val lat = diagnosticsEngine.probeLatency(route?.gatewayIp, route?.physicalNetwork)
            val ipInfo = diagnosticsEngine.fetchPublicIpInfo()
            runtimeHub.updateState { it.copy(latencyStats = lat, publicIpInfo = ipInfo ?: it.publicIpInfo) }
        }.onFailure { err ->
            setStatus("Probe error: ${err.message ?: err.javaClass.simpleName}")
        }
    }

    fun runCloudflareSpeedTest() = viewModelScope.launch {
        if (uiState.value.isSpeedTestRunning) return@launch
        runtimeHub.updateState { it.copy(isSpeedTestRunning = true) }
        try {
            val finalRes = diagnosticsEngine.runSpeedTest { prog ->
                runtimeHub.updateState { it.copy(speedTestResult = prog) }
            }
            runtimeHub.updateState { it.copy(speedTestResult = finalRes) }
        } catch (err: Throwable) {
            setStatus("Speed test error: ${err.message ?: err.javaClass.simpleName}")
        } finally {
            runtimeHub.updateState { it.copy(isSpeedTestRunning = false) }
        }
    }

    fun exportCsvAndShare(onShareIntent: (Intent) -> Unit) = viewModelScope.launch {
        runCatching {
            runCatching { usageAccumulator.flush(FlushTrigger.MANUAL) }
            val dir = File(context.filesDir, "exports").apply { mkdirs() }
            val file = File(dir, "network_usage_${Instant.now().epochSecond}.csv")
            val ok = analyticsEngine.exportCsvReport(file)
            if (!ok) return@launch setStatus("Failed to export usage CSV.")
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "text/csv"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            setStatus("Exported usage CSV.")
            onShareIntent(Intent.createChooser(share, "Export Usage CSV"))
        }.onFailure { err ->
            setStatus("Export CSV failed: ${err.message ?: err.javaClass.simpleName}")
        }
    }

    fun exportSqliteAndShare(onShareIntent: (Intent) -> Unit) = viewModelScope.launch {
        runCatching {
            runCatching { usageAccumulator.flush(FlushTrigger.MANUAL) }
            val dir = File(context.filesDir, "exports").apply { mkdirs() }
            val file = File(dir, "network_monitor_backup_${Instant.now().epochSecond}.db")
            val ok = analyticsEngine.backupSqliteDatabase(context, file)
            if (!ok) return@launch setStatus("Failed to export database backup.")
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "application/octet-stream"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            onShareIntent(Intent.createChooser(share, "Share SQLite Backup"))
        }.onFailure { err ->
            setStatus("Database backup failed: ${err.message ?: err.javaClass.simpleName}")
        }
    }

    fun setSpeedDisplayUnit(unit: SpeedDisplayUnit) = viewModelScope.launch {
        preferencesStore.setSpeedDisplayUnit(unit)
        runtimeHub.updateState { it.copy(preferences = it.preferences.copy(speedDisplayUnit = unit)) }
    }
    fun setTickerStyle(style: TickerDisplayStyle) = viewModelScope.launch {
        preferencesStore.setTickerStyle(style)
        runtimeHub.updateState { it.copy(preferences = it.preferences.copy(tickerStyle = style)) }
    }
    fun setContentMode(mode: MenuBarContentMode) = viewModelScope.launch {
        preferencesStore.setContentMode(mode)
        runtimeHub.updateState { it.copy(preferences = it.preferences.copy(contentMode = mode)) }
    }
    fun setLanguage(lang: String) = viewModelScope.launch {
        preferencesStore.setAppLanguage(lang)
        runtimeHub.updateState { it.copy(preferences = it.preferences.copy(appLanguage = lang)) }
        if (Build.VERSION.SDK_INT >= 33) {
            runCatching {
                val lm = context.getSystemService(LocaleManager::class.java)
                lm?.applicationLocales = when (lang) {
                    "en", "ar" -> LocaleList.forLanguageTags(lang)
                    else -> LocaleList.getEmptyLocaleList()
                }
            }
        }
    }

    fun setLaunchAtBoot(enabled: Boolean) = viewModelScope.launch {
        preferencesStore.setLaunchAtBoot(enabled)
        runtimeHub.updateState { it.copy(preferences = it.preferences.copy(launchAtBootEnabled = enabled)) }
    }
    fun setThemeMode(mode: String) = viewModelScope.launch {
        preferencesStore.setThemeMode(mode)
        runtimeHub.updateState { it.copy(preferences = it.preferences.copy(themeMode = mode)) }
    }
    fun setColorPalette(palette: String) = viewModelScope.launch {
        preferencesStore.setColorPalette(palette)
        runtimeHub.updateState { it.copy(preferences = it.preferences.copy(colorPalette = palette)) }
    }
    fun setAmoledBlack(enabled: Boolean) = viewModelScope.launch {
        preferencesStore.setAmoledBlack(enabled)
        runtimeHub.updateState { it.copy(preferences = it.preferences.copy(amoledBlack = enabled)) }
    }

    fun checkForUpdate(forceRefresh: Boolean = true) = viewModelScope.launch {
        val res = appUpdater.checkForUpdate(forceRefresh)
        runtimeHub.updateState { it.copy(updateStatus = res) }
    }

    fun downloadAndInstallUpdate(
        manifest: ReleaseManifest,
        onNeedsInstallPermission: () -> Unit = {},
    ) = viewModelScope.launch {
        if (!appUpdater.canInstallPackages()) {
            setStatus("Please allow app installation from this source, then tap Install again.")
            onNeedsInstallPermission()
            return@launch
        }
        val destDir = File(context.cacheDir, "updates")
        val dlRes = appUpdater.downloadAndVerifyApk(manifest, destDir) { dl, total ->
            val pct = if (total > 0L) ((dl * 100L) / total).toInt().coerceIn(0, 100) else 0
            runtimeHub.updateState { it.copy(updateDownloadProgressPct = pct) }
        }
        dlRes.onSuccess { file ->
            runtimeHub.updateState { it.copy(updateDownloadProgressPct = 100, downloadedApkPath = file.absolutePath) }
            val installRes = appUpdater.installApk(file)
            if (installRes.isFailure) setStatus("Install failed: ${installRes.exceptionOrNull()?.message}")
        }.onFailure { err ->
            runtimeHub.updateState { it.copy(updateDownloadProgressPct = null) }
            setStatus("Update verification failed: ${err.message}")
        }
    }

    private fun setStatus(msg: String) {
        runtimeHub.updateState { it.copy(statusBannerMessage = msg) }
    }

    private fun setRouterMsg(msg: String) {
        runtimeHub.updateState { it.copy(routerActionMessage = msg) }
    }
}
