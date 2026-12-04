package com.myapps.networkmonitor.core.companion

import com.myapps.networkmonitor.core.model.TelecomAccountMetadata
import com.myapps.networkmonitor.core.model.TelecomBalanceActivity
import com.myapps.networkmonitor.core.model.TelecomBucketCategory
import com.myapps.networkmonitor.core.model.TelecomMetricBucket
import com.myapps.networkmonitor.core.model.VodafoneAccountState
import com.myapps.networkmonitor.core.model.VodafoneGuardAlert
import com.myapps.networkmonitor.core.model.VodafoneGuardEvaluator
import com.myapps.networkmonitor.core.network.DirectIspHttpClient
import com.myapps.networkmonitor.core.security.SecretVault
import com.myapps.networkmonitor.core.security.TinkSecretVault
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToLong

@Singleton
class VodafoneCompanionSyncClient @Inject constructor(
    @DirectIspHttpClient private val httpClient: OkHttpClient,
    private val secretVault: SecretVault,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private var telegramApiBase: String = "https://api.telegram.org"

    fun overrideTelegramBaseUrlForTests(baseUrl: String) {
        telegramApiBase = baseUrl.trimEnd('/')
    }

    suspend fun sendTelegramMessage(
        botToken: String,
        chatId: String,
        htmlText: String,
        includeRefreshButton: Boolean = true,
    ): Unit = withContext(Dispatchers.IO) {
        val token = botToken.trim()
        val targetChat = chatId.trim()
        if (token.isEmpty() || targetChat.isEmpty()) {
            throw VodafoneCompanionException.InvalidConfiguration("يرجى إدخال Bot Token و Chat ID أولاً.")
        }
        val url = "$telegramApiBase/bot$token/sendMessage"
        val bodyObj = buildJsonObject {
            put("chat_id", targetChat)
            put("text", htmlText)
            put("parse_mode", "HTML")
            put("disable_web_page_preview", true)
            if (includeRefreshButton) {
                put(
                    "reply_markup",
                    buildJsonObject {
                        put(
                            "inline_keyboard",
                            buildJsonArray {
                                add(
                                    buildJsonArray {
                                        add(
                                            buildJsonObject {
                                                put("text", "🔄 تحديث فودافون الآن")
                                                put("callback_data", "vf_refresh")
                                            }
                                        )
                                    }
                                )
                            },
                        )
                    },
                )
            }
        }
        val req = Request.Builder()
            .url(url)
            .post(bodyObj.toString().toRequestBody(JSON_MEDIA))
            .build()
        httpClient.newCall(req).execute().use { resp ->
            validateTelegramResponse(resp.code, resp.body?.string().orEmpty())
        }
    }

    suspend fun answerTelegramCallback(
        botToken: String,
        callbackQueryId: String,
        text: String? = null,
    ): Unit = withContext(Dispatchers.IO) {
        val token = botToken.trim()
        if (token.isEmpty()) throw VodafoneCompanionException.InvalidConfiguration("Bot Token مفقود.")
        val bodyObj = buildJsonObject {
            put("callback_query_id", callbackQueryId)
            if (!text.isNullOrEmpty()) put("text", text)
        }
        val req = Request.Builder()
            .url("$telegramApiBase/bot$token/answerCallbackQuery")
            .post(bodyObj.toString().toRequestBody(JSON_MEDIA))
            .build()
        httpClient.newCall(req).execute().use { resp ->
            validateTelegramResponse(resp.code, resp.body?.string().orEmpty())
        }
    }

    suspend fun pollTelegramCommands(
        botToken: String,
        allowedChatId: String,
        offset: Int,
        timeoutSeconds: Int = 0,
    ): VodafoneTelegramPollResult = withContext(Dispatchers.IO) {
        val token = botToken.trim()
        val allowed = allowedChatId.trim()
        if (token.isEmpty() || allowed.isEmpty()) {
            throw VodafoneCompanionException.InvalidConfiguration("إعدادات تليجرام غير مكتملة.")
        }
        val baseUrl = "$telegramApiBase/bot$token/getUpdates".toHttpUrlOrNull()
            ?: throw VodafoneCompanionException.InvalidConfiguration("رابط Telegram API غير صالح.")
        val url = baseUrl.newBuilder()
            .addQueryParameter("offset", offset.toString())
            .addQueryParameter("timeout", timeoutSeconds.coerceAtLeast(0).toString())
            .addQueryParameter("allowed_updates", """["message","callback_query"]""")
            .build()

        val respObj = httpClient.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
            validateTelegramResponse(resp.code, resp.body?.string().orEmpty())
        }
        val updates = respObj["result"] as? JsonArray ?: return@withContext VodafoneTelegramPollResult(offset, emptyList())
        var nextOffset = offset
        val commands = mutableListOf<VodafoneTelegramIncomingCommand>()
        for (el in updates) {
            val u = el as? JsonObject ?: continue
            val updateId = (u["update_id"] as? JsonPrimitive)?.longOrNull?.toInt() ?: continue
            if (updateId >= nextOffset) nextOffset = updateId + 1
            parseUpdateCommand(u, updateId, allowed)?.let { commands += it }
        }
        VodafoneTelegramPollResult(nextOffset, commands)
    }

    private fun parseUpdateCommand(update: JsonObject, updateId: Int, allowedChatId: String): VodafoneTelegramIncomingCommand? {
        val cb = update["callback_query"] as? JsonObject
        if (cb != null) {
            val cbId = str(cb, "id") ?: return null
            val msgChat = ((cb["message"] as? JsonObject)?.get("chat") as? JsonObject)?.get("id")
            val fromId = (cb["from"] as? JsonObject)?.get("id")
            val chatId = normalizeTelegramId(msgChat ?: fromId)
            if (chatId != allowedChatId) return null
            val data = str(cb, "data")?.lowercase(Locale.US)
            val cmd = when (data) {
                "vf_refresh", "refresh" -> VodafoneTelegramCommand.REFRESH
                "vf_status", "status" -> VodafoneTelegramCommand.STATUS
                else -> null
            }
            return cmd?.let { VodafoneTelegramIncomingCommand(updateId, chatId, it, cbId) }
        }
        val msg = update["message"] as? JsonObject ?: return null
        val chat = msg["chat"] as? JsonObject ?: return null
        val chatId = normalizeTelegramId(chat["id"])
        if (chatId != allowedChatId) return null
        val text = str(msg, "text") ?: return null
        return parseTelegramCommandText(text)?.let { VodafoneTelegramIncomingCommand(updateId, chatId, it) }
    }

    suspend fun pushToCloudflareWorker(
        workerUrl: String,
        apiSecret: String?,
        state: VodafoneAccountState,
        effectiveDataBytes: Long?,
        includeSyncBundle: Boolean,
        nowEpochSec: Long = Instant.now().epochSecond,
    ): VodafoneCloudflarePushResult = withContext(Dispatchers.IO) {
        val endpoint = resolveWorkerActionUrl(workerUrl, "sync")
        val resolvedSecret = (apiSecret?.takeIf { it.isNotBlank() }
            ?: secretVault.getSecret(TinkSecretVault.cloudflareSecretKey(state.accountKey))).orEmpty().trim()
        if (resolvedSecret.isEmpty()) {
            throw VodafoneCompanionException.InvalidConfiguration("يرجى إدخال Cloudflare API Secret.")
        }

        val meta = state.metadata
        val cfg = state.guardConfig
        val lastSyncIso = state.lastSyncAtEpochSec?.let { DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochSecond(it)) }
        val gifts = meta.gifts.map {
            WorkerBundleItemPayload(it.title, it.category.name.lowercase(Locale.US), it.remainingValue, it.totalValue, it.unitLabel, it.expiryText)
        }
        val bundles = meta.dataBundles.map {
            WorkerBundleItemPayload(it.title, it.category.name.lowercase(Locale.US), it.remainingValue, it.totalValue, it.unitLabel, it.expiryText)
        }
        val extras = meta.extraItems.map {
            WorkerMetricPayload(it.title, "${it.remainingValue} ${it.unitLabel}", it.category.name.lowercase(Locale.US), it.expiryText)
        }
        val acts = meta.recentActivities.take(15).map {
            WorkerActivityPayload(it.id, it.timestampText.orEmpty(), "ACTIVITY", it.title, it.amount, it.currency, null)
        }

        val statusPayload = WorkerRedactedStatusPayload(
            accountKey = state.accountKey,
            msisdn = meta.msisdn,
            planName = meta.planName,
            balanceAmount = meta.balanceAmount,
            balanceCurrency = meta.balanceCurrency,
            remainingDataBytes = meta.remainingDataBytes,
            effectiveDataBytes = effectiveDataBytes ?: meta.remainingDataBytes,
            totalDataBytes = meta.totalDataBytes,
            minutesRemaining = meta.minutesRemaining,
            minutesTotal = meta.minutesTotal,
            minutesUnitLabel = meta.minutesUnitLabel,
            vodafoneMinutesRemaining = meta.vfOnlyMinutesRemaining,
            vodafoneMinutesTotal = meta.vfOnlyMinutesTotal,
            allNetworkUnitsRemaining = meta.allNetMinutesRemaining,
            allNetworkUnitsTotal = meta.allNetMinutesTotal,
            renewalDateText = meta.renewalDateText,
            remainingDays = meta.remainingDays,
            gifts = gifts,
            subBundles = bundles,
            extraItems = extras,
            recentActivities = acts,
            lastSyncAt = lastSyncIso,
            lastStatus = state.lastStatus,
            hasOAuthSession = state.oauthSession?.refreshToken?.isNotEmpty() == true,
            guardConfig = WorkerGuardThresholdPayload(
                cfg.alertsEnabled, cfg.dataWarningMB, cfg.dataUrgentMB, cfg.dataCountdownStepMB,
                cfg.dataCutoffMB, cfg.macHotspotCutoffEnabled, cfg.voiceWarningMinutes,
                cfg.voiceUrgentMinutes, cfg.voiceCriticalMinutes, cfg.voiceFinalMinutes,
                cfg.balanceDropAlertsEnabled, cfg.giftExpiryAlertsEnabled,
            ),
            source = "android-app",
        )

        val oauth = state.oauthSession
        val bundlePayload = if (includeSyncBundle && oauth != null && oauth.refreshToken.isNotBlank()) {
            val hints = meta.capturedRequests.mapNotNull { cap ->
                val url = extractHttpsUrl(cap.curlCommand) ?: return@mapNotNull null
                val parsed = url.toHttpUrlOrNull() ?: return@mapNotNull null
                val host = parsed.host.lowercase(Locale.US).trimEnd('.')
                if (!parsed.isHttps || (host != "vodafone.com.eg" && !host.endsWith(".vodafone.com.eg"))) {
                    return@mapNotNull null
                }
                WorkerDxlEndpointHint(cap.endpointKey, parsed.toString())
            }
            WorkerSyncBundlePayload(
                oauth = WorkerOAuthBundlePayload(oauth.tokenEndpoint, oauth.clientId, oauth.refreshToken, oauth.msisdn ?: meta.msisdn),
                endpoints = hints,
            )
        } else null

        val envelopeJson = json.encodeToString(WorkerSyncEnvelopePayload(statusPayload, bundlePayload))
        val req = Request.Builder()
            .url(endpoint)
            .post(envelopeJson.toRequestBody(JSON_MEDIA))
            .header("Authorization", "Bearer $resolvedSecret")
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val code = resp.code
            val body = resp.body?.string().orEmpty()
            if (code !in 200..299) {
                throw VodafoneCompanionException.HttpError(code, body.take(200).ifEmpty { "Worker rejected sync" })
            }
            VodafoneCloudflarePushResult(
                ok = true,
                statusCode = code,
                syncedAtEpochSec = nowEpochSec,
                message = if (bundlePayload != null) {
                    "تمت مزامنة الحالة + حزمة التحديث التلقائي مع Cloudflare KV"
                } else {
                    "تم رفع الحالة (بدون مفاتيح سرية) إلى Cloudflare KV"
                },
            )
        }
    }

    suspend fun fetchFromCloudflareWorker(
        workerUrl: String,
        apiSecret: String,
        triggerRefresh: Boolean = false,
        fast: Boolean = false,
    ): Pair<TelecomAccountMetadata, Long?> = withContext(Dispatchers.IO) {
        val action = if (triggerRefresh) (if (fast) "refresh?fast=1" else "refresh") else "status"
        val endpoint = resolveWorkerActionUrl(workerUrl, action)
        val secret = apiSecret.trim()
        if (secret.isEmpty()) throw VodafoneCompanionException.InvalidConfiguration("يرجى إدخال Cloudflare API Secret.")

        val reqBuilder = Request.Builder().url(endpoint).header("Authorization", "Bearer $secret")
        if (triggerRefresh) reqBuilder.post("{}".toRequestBody(JSON_MEDIA)) else reqBuilder.get()

        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            val code = resp.code
            val body = resp.body?.string().orEmpty()
            if (code !in 200..299) {
                throw VodafoneCompanionException.HttpError(code, body.take(200).ifEmpty { "Worker fetch failed" })
            }
            val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
                ?: throw VodafoneCompanionException.InvalidResponse("استجابة Cloudflare Worker غير صالحة.")
            if (triggerRefresh) {
                val ok = (root["ok"] as? JsonPrimitive)?.booleanOrNull ?: true
                val refreshObj = root["refresh"] as? JsonObject
                val succeeded = (root["succeededCount"] as? JsonPrimitive)?.longOrNull
                    ?: (refreshObj?.get("succeededCount") as? JsonPrimitive)?.longOrNull
                    ?: (refreshObj?.get("succeeded") as? JsonPrimitive)?.longOrNull
                    ?: -1L
                if (!ok || succeeded == 0L) {
                    throw VodafoneCompanionException.InvalidResponse("Worker refresh فشل: succeededCount=$succeeded")
                }
            }
            decodeMetadataFromWorkerJson(root) to extractLastSyncEpoch(root)
        }
    }

    suspend fun updateCloudflareGuardPolicy(
        workerUrl: String,
        apiSecret: String,
        mode: String? = null,
        autoKillSwitch: Boolean? = null,
        cutoffMB: Int? = null,
        dataSaverEnabled: Boolean? = null,
        customBlockedDomains: List<String>? = null,
    ): WorkerGuardPolicyPayload = withContext(Dispatchers.IO) {
        val endpoint = resolveWorkerActionUrl(workerUrl, "guard-policy")
        val secret = apiSecret.trim()
        if (secret.isEmpty()) throw VodafoneCompanionException.InvalidConfiguration("يرجى إدخال Cloudflare API Secret.")
        val body = buildJsonObject {
            mode?.let { put("mode", it) }
            autoKillSwitch?.let { put("autoKillSwitch", it) }
            cutoffMB?.let { put("cutoffMB", it) }
            dataSaverEnabled?.let { put("dataSaverEnabled", it) }
            customBlockedDomains?.let { list -> put("customBlockedDomains", buildJsonArray { list.forEach { add(JsonPrimitive(it)) } }) }
        }
        val req = Request.Builder()
            .url(endpoint)
            .post(body.toString().toRequestBody(JSON_MEDIA))
            .header("Authorization", "Bearer $secret")
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val code = resp.code
            val respBody = resp.body?.string().orEmpty()
            if (code !in 200..299) {
                throw VodafoneCompanionException.HttpError(code, respBody.take(200))
            }
            decodeGuardPolicyPayload(respBody)
        }
    }

    fun decodeMetadataFromWorkerJson(root: JsonObject): TelecomAccountMetadata {
        val ok = (root["ok"] as? JsonPrimitive)?.booleanOrNull
        if (ok == false && root["status"] == null) {
            throw VodafoneCompanionException.InvalidResponse(str(root, "error") ?: "فشل التحديث من Cloudflare Worker")
        }
        val obj = (root["status"] as? JsonObject) ?: root
        val gifts = (obj["gifts"] as? JsonArray)?.mapIndexedNotNull { idx, el ->
            decodeBucket(el as? JsonObject, "gift_$idx", TelecomBucketCategory.GIFT)
        }.orEmpty()
        val bundles = (obj["subBundles"] as? JsonArray)?.mapIndexedNotNull { idx, el ->
            decodeBucket(el as? JsonObject, "sub_$idx", TelecomBucketCategory.DATA)
        }.orEmpty()
        val extras = (obj["extraItems"] as? JsonArray)?.mapIndexedNotNull { idx, el ->
            val o = el as? JsonObject ?: return@mapIndexedNotNull null
            val title = str(o, "title") ?: return@mapIndexedNotNull null
            val vTxt = str(o, "valueText") ?: ""
            TelecomMetricBucket("ext_$idx", title, TelecomBucketCategory.OTHER, vTxt.toDoubleOrNull() ?: 0.0, null, vTxt, str(o, "expiryText"))
        }.orEmpty()
        val acts = (obj["recentActivities"] as? JsonArray)?.mapIndexedNotNull { idx, el ->
            val o = el as? JsonObject ?: return@mapIndexedNotNull null
            TelecomBalanceActivity(
                id = str(o, "id") ?: "act_$idx",
                title = str(o, "title") ?: return@mapIndexedNotNull null,
                amount = finiteDouble(o["amount"]) ?: 0.0,
                currency = str(o, "currency") ?: "ج.م",
                timestampText = str(o, "dateText"),
            )
        }.orEmpty()

        return TelecomAccountMetadata(
            msisdn = str(obj, "msisdn"),
            planName = str(obj, "planName"),
            balanceAmount = finiteDouble(obj["balanceAmount"]),
            balanceCurrency = str(obj, "balanceCurrency") ?: "EGP",
            remainingDataBytes = (obj["remainingDataBytes"] as? JsonPrimitive)?.longOrNull,
            totalDataBytes = (obj["totalDataBytes"] as? JsonPrimitive)?.longOrNull,
            minutesRemaining = finiteDouble(obj["minutesRemaining"]),
            minutesTotal = finiteDouble(obj["minutesTotal"]),
            minutesUnitLabel = str(obj, "minutesUnitLabel") ?: "وحدة",
            vfOnlyMinutesRemaining = finiteDouble(obj["vodafoneMinutesRemaining"]),
            vfOnlyMinutesTotal = finiteDouble(obj["vodafoneMinutesTotal"]),
            allNetMinutesRemaining = finiteDouble(obj["allNetworkUnitsRemaining"]),
            allNetMinutesTotal = finiteDouble(obj["allNetworkUnitsTotal"]),
            renewalDateText = str(obj, "renewalDateText"),
            remainingDays = (obj["remainingDays"] as? JsonPrimitive)?.longOrNull?.toInt(),
            dataBundles = bundles,
            gifts = gifts,
            extraItems = extras,
            recentActivities = acts,
        )
    }

    private fun decodeGuardPolicyPayload(body: String): WorkerGuardPolicyPayload {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            ?: throw VodafoneCompanionException.InvalidResponse("استجابة سياسة الحماية غير صالحة.")
        val p = root["policy"] as? JsonObject
            ?: throw VodafoneCompanionException.InvalidResponse("حقل policy مفقود.")
        val stats = root["stats"] as? JsonObject
        val domains = (p["customBlockedDomains"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        return WorkerGuardPolicyPayload(
            mode = str(p, "mode") ?: "monitor",
            autoKillSwitch = (p["autoKillSwitch"] as? JsonPrimitive)?.booleanOrNull ?: true,
            cutoffMB = (p["cutoffMB"] as? JsonPrimitive)?.longOrNull?.toInt() ?: 20,
            dataSaverEnabled = (p["dataSaverEnabled"] as? JsonPrimitive)?.booleanOrNull ?: false,
            customBlockedDomains = domains,
            effectiveKillSwitchActive = (root["effectiveKillSwitchActive"] as? JsonPrimitive)?.booleanOrNull ?: false,
            totalQueries = (stats?.get("totalQueries") as? JsonPrimitive)?.longOrNull?.toInt() ?: 0,
            totalBlocked = (stats?.get("totalBlocked") as? JsonPrimitive)?.longOrNull?.toInt() ?: 0,
        )
    }

    private fun validateTelegramResponse(code: Int, body: String): JsonObject {
        val obj = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: JsonObject(emptyMap())
        val ok = (obj["ok"] as? JsonPrimitive)?.booleanOrNull ?: false
        if (code !in 200..299 || !ok) {
            throw VodafoneCompanionException.HttpError(code, str(obj, "description") ?: "Telegram API failure")
        }
        return obj
    }

    private fun resolveWorkerActionUrl(rawBase: String, action: String): String {
        var cleaned = rawBase.trim().trimEnd('/')
        if (cleaned.isEmpty()) throw VodafoneCompanionException.InvalidConfiguration("يرجى إدخال رابط Cloudflare Worker.")
        if (!cleaned.startsWith("https://") && !cleaned.startsWith("http://")) cleaned = "https://$cleaned"
        for (suffix in listOf("/sync", "/status", "/refresh", "/guard-policy")) {
            if (cleaned.endsWith(suffix)) {
                cleaned = cleaned.dropLast(suffix.length)
                break
            }
        }
        return "$cleaned/$action"
    }

    private fun decodeBucket(obj: JsonObject?, id: String, fallbackCat: TelecomBucketCategory): TelecomMetricBucket? {
        obj ?: return null
        val title = str(obj, "title") ?: return null
        val catName = str(obj, "category")?.uppercase(Locale.US)
        val cat = TelecomBucketCategory.entries.firstOrNull { it.name == catName } ?: fallbackCat
        return TelecomMetricBucket(
            id = id,
            title = title,
            category = cat,
            remainingValue = finiteDouble(obj["remainingValue"]) ?: 0.0,
            totalValue = finiteDouble(obj["totalValue"]),
            unitLabel = str(obj, "unitLabel") ?: "Unit",
            expiryText = str(obj, "expiryText"),
        )
    }

    private fun extractLastSyncEpoch(root: JsonObject): Long? {
        val obj = (root["status"] as? JsonObject) ?: root
        val iso = str(obj, "lastSyncAt") ?: return null
        return runCatching { Instant.parse(iso).epochSecond }.getOrNull()
    }

    private fun normalizeTelegramId(el: JsonElement?): String =
        (el as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    private fun parseTelegramCommandText(text: String): VodafoneTelegramCommand? {
        val trimmed = text.trim()
        if (!trimmed.startsWith('/')) return null
        val cmd = trimmed.split(Regex("\\s+")).first().substringBefore('@').lowercase(Locale.US)
        return when (cmd) {
            "/vf", "/refresh" -> VodafoneTelegramCommand.REFRESH
            "/status", "/start" -> VodafoneTelegramCommand.STATUS
            else -> null
        }
    }

    private fun extractHttpsUrl(curl: String): String? =
        Regex("https://[^\\s'\"]+").find(curl)?.value

    private fun str(obj: JsonObject, key: String): String? =
        (obj[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", true) }

    private fun finiteDouble(el: JsonElement?): Double? =
        (el as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        fun formatTelegramStatusMessage(
            state: VodafoneAccountState,
            effectiveDataBytes: Long?,
            hotspotDisconnected: Boolean = false,
        ): String {
            val meta = state.metadata
            val esc = VodafoneGuardEvaluator::escapeHtml
            val lines = mutableListOf<String>()
            val phone = meta.msisdn?.let { " — <code>${esc(it)}</code>" }.orEmpty()
            lines += "📱 <b>ملخص أنا فودافون</b>$phone"
            meta.planName?.takeIf { it.isNotEmpty() }?.let { lines += "📋 الباقة: <b>${esc(it)}</b>" }
            meta.balanceAmount?.let { bal ->
                lines += "💰 الرصيد: <b>${String.format(Locale.US, "%.2f", bal)} ${esc(meta.balanceCurrency)}</b>"
            }

            val liveBytes = effectiveDataBytes ?: meta.remainingDataBytes
            if (liveBytes != null) {
                val mb = liveBytes / 1_000_000.0
                val mbInt = mb.roundToLong()
                val formatted = if (mb >= 1000.0) {
                    "${String.format(Locale.US, "%.2f", mb / 1000.0)} GB ($mbInt MB)"
                } else {
                    "$mbInt MB"
                }
                lines += "📶 الإنترنت المتبقي: <b>$formatted</b>"
            }

            meta.vfOnlyMinutesRemaining?.let { vfMin ->
                val totStr = meta.vfOnlyMinutesTotal?.let { " / ${fmtNum(it)}" }.orEmpty()
                lines += "📞 دقايق فودافون فقط: <b>${esc("${fmtNum(vfMin)}$totStr د")}</b>"
            }
            meta.allNetMinutesRemaining?.let { allNet ->
                val totStr = meta.allNetMinutesTotal?.let { " / ${fmtNum(it)}" }.orEmpty()
                lines += "🔀 وحدات لكل الشبكات: <b>${esc("${fmtNum(allNet)}$totStr وحدة")}</b>"
            }
            if (meta.vfOnlyMinutesRemaining == null && meta.allNetMinutesRemaining == null) {
                meta.minutesRemaining?.let { mins ->
                    lines += "📞 الدقائق / الفليكسات: <b>${fmtNum(mins)} ${esc(meta.minutesUnitLabel)}</b>"
                }
            }

            val activeGifts = meta.gifts.filter { it.remainingValue > 0.0 }
            if (activeGifts.isNotEmpty()) {
                lines += "🎁 الهدايا النشطة (${activeGifts.size}):"
                for (g in activeGifts.take(4)) {
                    val exp = g.expiryText?.let { " (ينتهي: ${esc(it)})" }.orEmpty()
                    lines += "  • ${esc(g.title)}: <b>${fmtNum(g.remainingValue)} ${esc(g.unitLabel)}</b>$exp"
                }
            }

            if (meta.remainingDays != null) {
                val renew = meta.renewalDateText?.let { " — ${esc(it)}" }.orEmpty()
                lines += "📅 التجديد: بعد <b>${meta.remainingDays} يوم</b>$renew"
            }
            if (hotspotDisconnected) {
                lines += "🛑 <b>تم تفعيل حظر الحماية تلقائياً لحماية الرصيد</b>"
            }
            state.lastSyncAtEpochSec?.let { ts ->
                val timeStr = DateTimeFormatter.ofPattern("HH:mm", Locale.US)
                    .withZone(ZoneId.of("Africa/Cairo"))
                    .format(Instant.ofEpochSecond(ts))
                lines += "🕒 آخر تحديث: $timeStr"
            }
            return lines.joinToString("\n")
        }

        fun formatTelegramAlertMessage(alert: VodafoneGuardAlert, metadata: TelecomAccountMetadata): String {
            val esc = VodafoneGuardEvaluator::escapeHtml
            val parts = mutableListOf(alert.telegramMessage)
            metadata.msisdn?.takeIf { it.isNotEmpty() }?.let { parts += "📱 الخط: <code>${esc(it)}</code>" }
            metadata.minutesRemaining?.let { parts += "📞 الدقائق: ${fmtNum(it)} ${esc(metadata.minutesUnitLabel)}" }
            return parts.joinToString("\n")
        }

        private fun fmtNum(v: Double): String =
            if (v.isFinite() && v.roundToLong().toDouble() == v) "${v.roundToLong()}" else String.format(Locale.US, "%.1f", v)
    }
}

@Module
@InstallIn(SingletonComponent::class)
object CompanionModule {
    @Provides
    @Singleton
    fun provideVodafoneCompanionSyncClient(
        @DirectIspHttpClient httpClient: OkHttpClient,
        secretVault: SecretVault,
    ): VodafoneCompanionSyncClient = VodafoneCompanionSyncClient(httpClient, secretVault)
}
