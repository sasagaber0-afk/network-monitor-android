package com.myapps.networkmonitor.core.companion

import kotlinx.serialization.Serializable

enum class VodafoneTelegramCommand { STATUS, REFRESH }

data class VodafoneTelegramIncomingCommand(
    val updateId: Int,
    val chatId: String,
    val command: VodafoneTelegramCommand,
    val callbackQueryId: String? = null,
)

data class VodafoneTelegramPollResult(
    val nextUpdateId: Int,
    val commands: List<VodafoneTelegramIncomingCommand>,
)

data class VodafoneCloudflarePushResult(
    val ok: Boolean,
    val statusCode: Int,
    val syncedAtEpochSec: Long,
    val message: String,
)

@Serializable
data class WorkerGuardPolicyPayload(
    val mode: String = "monitor",
    val autoKillSwitch: Boolean = true,
    val cutoffMB: Int = 20,
    val dataSaverEnabled: Boolean = false,
    val customBlockedDomains: List<String> = emptyList(),
    val effectiveKillSwitchActive: Boolean = false,
    val totalQueries: Int = 0,
    val totalBlocked: Int = 0,
    val profileCellularUrl: String? = null,
)

sealed class VodafoneCompanionException(message: String) : Exception(message) {
    class InvalidConfiguration(message: String) : VodafoneCompanionException(message)
    class HttpError(val statusCode: Int, message: String) : VodafoneCompanionException("HTTP $statusCode: $message")
    class InvalidResponse(message: String) : VodafoneCompanionException(message)
}

@Serializable
data class WorkerBundleItemPayload(
    val title: String,
    val category: String,
    val remainingValue: Double,
    val totalValue: Double? = null,
    val unitLabel: String,
    val expiryText: String? = null,
)

@Serializable
data class WorkerMetricPayload(
    val title: String,
    val valueText: String,
    val category: String,
    val expiryText: String? = null,
)

@Serializable
data class WorkerActivityPayload(
    val id: String,
    val dateText: String,
    val type: String,
    val title: String,
    val amount: Double,
    val currency: String,
    val detail: String? = null,
)

@Serializable
data class WorkerGuardThresholdPayload(
    val alertsEnabled: Boolean,
    val dataWarningMB: Int,
    val dataUrgentMB: Int,
    val dataCountdownStepMB: Int,
    val dataCutoffMB: Int,
    val macHotspotCutoffEnabled: Boolean,
    val voiceWarningMinutes: Int,
    val voiceUrgentMinutes: Int,
    val voiceCriticalMinutes: Int,
    val voiceFinalMinutes: Int,
    val balanceDropAlertsEnabled: Boolean,
    val giftExpiryAlertsEnabled: Boolean,
)

@Serializable
data class WorkerRedactedStatusPayload(
    val accountKey: String,
    val msisdn: String? = null,
    val planName: String? = null,
    val balanceAmount: Double? = null,
    val balanceCurrency: String = "EGP",
    val remainingDataBytes: Long? = null,
    val effectiveDataBytes: Long? = null,
    val totalDataBytes: Long? = null,
    val minutesRemaining: Double? = null,
    val minutesTotal: Double? = null,
    val minutesUnitLabel: String = "وحدة",
    val vodafoneMinutesRemaining: Double? = null,
    val vodafoneMinutesTotal: Double? = null,
    val allNetworkUnitsRemaining: Double? = null,
    val allNetworkUnitsTotal: Double? = null,
    val renewalDateText: String? = null,
    val remainingDays: Int? = null,
    val gifts: List<WorkerBundleItemPayload> = emptyList(),
    val subBundles: List<WorkerBundleItemPayload> = emptyList(),
    val extraItems: List<WorkerMetricPayload> = emptyList(),
    val recentActivities: List<WorkerActivityPayload> = emptyList(),
    val lastSyncAt: String? = null,
    val lastStatus: String? = null,
    val hasOAuthSession: Boolean = false,
    val guardConfig: WorkerGuardThresholdPayload,
    val source: String = "android-app",
)

@Serializable
data class WorkerOAuthBundlePayload(
    val tokenEndpointURL: String,
    val clientID: String,
    val refreshToken: String,
    val msisdn: String? = null,
)

@Serializable
data class WorkerDxlEndpointHint(
    val endpointKey: String,
    val url: String,
)

@Serializable
data class WorkerSyncBundlePayload(
    val oauth: WorkerOAuthBundlePayload,
    val endpoints: List<WorkerDxlEndpointHint>,
)

@Serializable
data class WorkerSyncEnvelopePayload(
    val status: WorkerRedactedStatusPayload,
    val syncBundle: WorkerSyncBundlePayload? = null,
)
