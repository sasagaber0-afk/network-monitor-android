package com.myapps.networkmonitor.core.vodafone

import com.myapps.networkmonitor.core.model.TelecomAccountMetadata
import com.myapps.networkmonitor.core.model.VodafoneAccountState
import com.myapps.networkmonitor.core.model.VodafoneOAuthSession
import com.myapps.networkmonitor.core.network.DirectIspHttpClient
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.time.Instant
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class VodafoneQuotaSyncEngine @Inject constructor(
    @DirectIspHttpClient private val httpClient: OkHttpClient,
) {
    internal var allowLoopbackForTests: Boolean = false

    private fun isTrustedVodafoneDestination(url: okhttp3.HttpUrl): Boolean {
        if (url.isHttps && VodafoneShellAndCurl.isOfficialVodafoneHost(url.host)) return true
        return allowLoopbackForTests && url.host in setOf("127.0.0.1", "localhost")
    }
    suspend fun syncQuota(
        curlOrUrl: String,
        jsonPath: String? = null,
        unit: IspValueUnit = IspValueUnit.AUTO,
        nowEpochSec: Long = Instant.now().epochSecond,
    ): IspSyncResult = withContext(Dispatchers.IO) {
        val parsed = VodafoneShellAndCurl.parseCurlOrUrl(curlOrUrl)
        val reqBuilder = Request.Builder().url(parsed.url)
        val bodyReq = parsed.body?.toRequestBody(
            (parsed.headers.entries.firstOrNull { it.key.equals("content-type", true) }?.value ?: "application/json").toMediaType(),
        )
        reqBuilder.method(parsed.method, bodyReq)
        for ((k, v) in parsed.headers) reqBuilder.header(k, v)

        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            val code = resp.code
            if (code !in 200..299) {
                if (code == 401 || code == 403) {
                    throw IspQuotaSyncException.HttpError(code, "Session/token expired (HTTP $code).")
                }
                throw IspQuotaSyncException.HttpError(code, "ISP server returned HTTP $code.")
            }
            val bodyStr = resp.body?.string().orEmpty()
            VodafoneParsers.extractQuota(bodyStr, jsonPath, unit, nowEpochSec)
        }
    }

    suspend fun refreshOAuthSession(
        session: VodafoneOAuthSession,
    ): VodafoneOAuthSession? = withContext(Dispatchers.IO) {
        if (session.refreshToken.isBlank()) return@withContext null
        val form = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("client_id", session.clientId.ifEmpty { "website" })
            .add("refresh_token", session.refreshToken)
            .build()
        val tokenUrl = session.tokenEndpoint.toHttpUrlOrNull() ?: return@withContext null
        if (!isTrustedVodafoneDestination(tokenUrl)) return@withContext null
        val reqBuilder = Request.Builder()
            .url(tokenUrl)
            .post(form)
            .header("Accept", "application/json")
            .header("User-Agent", VodafoneShellAndCurl.DEFAULT_BROWSER_UA)
        if (session.cookiesHeader.isNotEmpty()) {
            reqBuilder.header("Cookie", session.cookiesHeader)
        }

        runCatching {
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code !in 200..299) return@use null
                val json = Json.parseToJsonElement(resp.body?.string().orEmpty()) as? JsonObject ?: return@use null
                val newAccess = (json["access_token"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() } ?: return@use null
                val newRefresh = (json["refresh_token"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() } ?: session.refreshToken
                session.copy(
                    accessToken = newAccess,
                    refreshToken = newRefresh,
                    expiresAtEpochSec = VodafoneParsers.jwtExpiryEpochSec(newAccess),
                    refreshExpiresAtEpochSec = VodafoneParsers.jwtExpiryEpochSec(newRefresh) ?: session.refreshExpiresAtEpochSec,
                    msisdn = VodafoneParsers.extractMsisdnFromJwt(newAccess) ?: session.msisdn,
                )
            }
        }.getOrNull()
    }

    fun buildVodafoneRequest(capturedCurl: String, session: VodafoneOAuthSession?): Request {
        val parsed = VodafoneShellAndCurl.parseCurlOrUrl(capturedCurl)
        var finalUrl = parsed.url.toHttpUrlOrNull() ?: throw IspQuotaSyncException.InvalidUrl()
        val lowerPath = finalUrl.encodedPath.lowercase(Locale.US)
        if (lowerPath.contains("customertransactions")) {
            val builder = finalUrl.newBuilder().removeAllQueryParameters("limit").addQueryParameter("limit", "15")
            if (finalUrl.queryParameter("until") != null) {
                builder.setQueryParameter("until", "")
            }
            finalUrl = builder.build()
        }

        val mediaType = (parsed.headers.entries.firstOrNull { it.key.equals("content-type", true) }?.value ?: "application/json").toMediaType()
        val reqBuilder = Request.Builder()
            .url(finalUrl)
            .method(parsed.method, parsed.body?.toRequestBody(mediaType))
        for ((k, v) in parsed.headers) reqBuilder.header(k, v)

        val isTrustedVf = isTrustedVodafoneDestination(finalUrl)
        if (session != null && isTrustedVf) {
            if (session.accessToken.isNotEmpty()) {
                reqBuilder.header("Authorization", "Bearer ${session.accessToken}")
            }
            if (parsed.headers.keys.none { it.equals("cookie", true) } && session.cookiesHeader.isNotEmpty()) {
                reqBuilder.header("Cookie", session.cookiesHeader)
            }
            if (parsed.headers.keys.none { it.equals("msisdn", true) }) {
                VodafoneShellAndCurl.normalizeValidMsisdn(session.msisdn)?.let { reqBuilder.header("msisdn", it) }
            }
        }
        if (isTrustedVf) {
            reqBuilder.header("User-Agent", VodafoneShellAndCurl.DEFAULT_BROWSER_UA)
            if (parsed.headers.keys.none { it.equals("accept", true) }) {
                reqBuilder.header("Accept", "application/json, text/plain, */*")
            }
            if (parsed.headers.keys.none { it.equals("accept-language", true) }) {
                reqBuilder.header("Accept-Language", "AR")
            }
            if (lowerPath.contains("/services/dxl/") && parsed.headers.keys.none { it.equals("clientid", true) }) {
                reqBuilder.header("clientId", "WebsiteConsumer")
            }
        }
        return reqBuilder.build()
    }

    suspend fun syncVodafoneAccount(
        state: VodafoneAccountState,
        nowEpochSec: Long = Instant.now().epochSecond,
    ): VodafoneSyncOutcome = withContext(Dispatchers.IO) {
        var activeSession = state.oauthSession
        val requests = state.metadata.capturedRequests
        if (requests.isEmpty()) {
            return@withContext VodafoneSyncOutcome(
                metadata = state.metadata,
                succeededRequestCount = 0,
                totalRequestCount = 0,
                authFailureCount = 0,
                lastErrorMessage = "No captured Vodafone endpoints yet.",
                syncedAtEpochSec = nowEpochSec,
                updatedOAuthSession = activeSession,
            )
        }

        // Proactively refresh Keycloak access token if expiring within 60 seconds
        if (activeSession != null) {
            val exp = activeSession.expiresAtEpochSec
            if (exp != null && exp - nowEpochSec < 60L && activeSession.refreshToken.isNotEmpty()) {
                refreshOAuthSession(activeSession)?.let { activeSession = it }
            }
        }

        suspend fun runBatch(reqs: List<com.myapps.networkmonitor.core.model.TelecomCapturedRequest>, sess: VodafoneOAuthSession?): List<BatchCallResult> =
            coroutineScope {
                reqs.map { cap ->
                    async(Dispatchers.IO) {
                        executeCapturedRequest(cap, sess, nowEpochSec)
                    }
                }.awaitAll()
            }

        var results = runBatch(requests, activeSession)
        val authFailedReqs = results.filter { it.statusCode in setOf(401, 403) }.map { it.captured }
        if (authFailedReqs.isNotEmpty() && activeSession?.refreshToken?.isNotEmpty() == true) {
            val refreshed = refreshOAuthSession(activeSession)
            if (refreshed != null) {
                activeSession = refreshed
                val retryResults = runBatch(authFailedReqs, activeSession)
                val retryMap = retryResults.associateBy { it.captured.endpointKey }
                results = results.map { retryMap[it.captured.endpointKey] ?: it }
            }
        }

        var merged = TelecomAccountMetadata(
            msisdn = state.metadata.msisdn ?: activeSession?.msisdn,
            capturedRequests = requests,
        )
        var succeeded = 0
        var authFailures = 0
        var lastErr: String? = null

        for (r in results) {
            if (r.parsedMeta != null) {
                merged = merged.mergeWith(r.parsedMeta)
                succeeded++
            } else if (r.statusCode in 200..299) {
                succeeded++
            } else {
                if (r.statusCode in setOf(401, 403)) authFailures++
                lastErr = r.error ?: "HTTP ${r.statusCode}"
            }
        }
        merged = state.metadata.mergeWith(merged).sanitized()
        VodafoneSyncOutcome(
            metadata = merged,
            succeededRequestCount = succeeded,
            totalRequestCount = requests.size,
            authFailureCount = authFailures,
            lastErrorMessage = if (succeeded > 0) null else lastErr,
            syncedAtEpochSec = nowEpochSec,
            updatedOAuthSession = activeSession,
        )
    }

    private data class BatchCallResult(
        val captured: com.myapps.networkmonitor.core.model.TelecomCapturedRequest,
        val statusCode: Int,
        val parsedMeta: TelecomAccountMetadata?,
        val error: String?,
    )

    private fun executeCapturedRequest(
        cap: com.myapps.networkmonitor.core.model.TelecomCapturedRequest,
        session: VodafoneOAuthSession?,
        nowEpochSec: Long,
    ): BatchCallResult = runCatching {
        val req = buildVodafoneRequest(cap.curlCommand, session)
        httpClient.newCall(req).execute().use { resp ->
            val code = resp.code
            if (code !in 200..299) {
                return@use BatchCallResult(cap, code, null, "HTTP $code")
            }
            val bodyStr = resp.body?.string().orEmpty()
            val meta = VodafoneParsers.extractTelecomMetadata(bodyStr, nowEpochSec)
            BatchCallResult(cap, code, meta, null)
        }
    }.getOrElse { ex ->
        BatchCallResult(cap, 0, null, ex.message ?: "Network error")
    }
}

@Module
@InstallIn(SingletonComponent::class)
object VodafoneModule {
    @Provides
    @Singleton
    fun provideVodafoneQuotaSyncEngine(
        @DirectIspHttpClient httpClient: OkHttpClient,
    ): VodafoneQuotaSyncEngine = VodafoneQuotaSyncEngine(httpClient)
}
