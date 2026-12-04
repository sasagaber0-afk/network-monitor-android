package com.myapps.networkmonitor.core.network

import android.net.Network
import com.myapps.networkmonitor.core.model.LatencyStats
import com.myapps.networkmonitor.core.model.PublicIpInfo
import com.myapps.networkmonitor.core.model.SpeedTestResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

@Serializable
private data class IpWhoIsDto(
    val success: Boolean? = null,
    val ip: String? = null,
    val city: String? = null,
    val country: String? = null,
    val connection: Conn? = null,
) {
    @Serializable
    data class Conn(
        val isp: String? = null,
        @SerialName("org") val org: String? = null,
    )
}

@Singleton
class NetworkDiagnosticsEngine @Inject constructor(
    @DirectIspHttpClient private val httpClient: OkHttpClient,
) {
    private val mutex = Mutex()
    private val internetSamples = ArrayDeque<Double?>(20)
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun measureTcpConnectRtt(
        host: String,
        port: Int,
        timeoutMs: Int = 1500,
        bindNetwork: Network? = null,
    ): Double? = withContext(Dispatchers.IO) {
        if (host.isBlank() || port <= 0) return@withContext null
        val startNs = System.nanoTime()
        val socket = Socket()
        try {
            bindNetwork?.bindSocket(socket)
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(host, port), timeoutMs.coerceAtLeast(100))
            (System.nanoTime() - startNs) / 1_000_000.0
        } catch (ce: ConnectException) {
            // Router actively rejected TCP SYN -> RST: valid local RTT!
            val msg = ce.message?.lowercase() ?: ""
            if (msg.contains("refused") || msg.contains("econnrefused")) {
                (System.nanoTime() - startNs) / 1_000_000.0
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { socket.close() }
        }
    }

    suspend fun probeLatency(gatewayIp: String?, bindNetwork: Network? = null): LatencyStats {
        val internetMs = measureTcpConnectRtt("1.1.1.1", 443, 1500, bindNetwork)
        var gatewayMs: Double? = null
        if (!gatewayIp.isNullOrBlank()) {
            gatewayMs = measureTcpConnectRtt(gatewayIp, 53, 800, bindNetwork)
                ?: measureTcpConnectRtt(gatewayIp, 80, 800, bindNetwork)
        }

        return mutex.withLock {
            if (internetSamples.size >= 20) internetSamples.removeFirst()
            internetSamples.addLast(internetMs)

            val valid = internetSamples.filterNotNull()
            val lost = internetSamples.size - valid.size
            val lossPct = if (internetSamples.isEmpty()) 0.0 else (lost.toDouble() / internetSamples.size) * 100.0
            var jitterSum = 0.0
            var pairs = 0
            for (i in 1 until valid.size) {
                jitterSum += abs(valid[i] - valid[i - 1])
                pairs++
            }
            val jitter = if (pairs > 0) jitterSum / pairs else 0.0
            LatencyStats(gatewayMs, internetMs, jitter, lossPct)
        }
    }

    suspend fun fetchPublicIpInfo(urlOverride: String = "https://ipwho.is/"): PublicIpInfo? = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder().url(urlOverride).get().header("Cache-Control", "no-cache").build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string() ?: return@use null
                val dto = json.decodeFromString<IpWhoIsDto>(body)
                if (dto.success == false || dto.ip.isNullOrBlank()) return@use null
                PublicIpInfo(
                    ip = dto.ip,
                    isp = dto.connection?.isp ?: dto.connection?.org ?: "Unknown ISP",
                    city = dto.city?.takeIf { it.isNotBlank() },
                    country = dto.country?.takeIf { it.isNotBlank() },
                )
            }
        }.getOrNull()
    }

    suspend fun runSpeedTest(
        downUrl: String = "https://speed.cloudflare.com/__down?bytes=10000000",
        upUrl: String = "https://speed.cloudflare.com/__up",
        onProgress: (SpeedTestResult) -> Unit,
    ): SpeedTestResult = withContext(Dispatchers.IO) {
        var state = SpeedTestResult(phase = "Measuring Ping...")
        onProgress(state)

        val ping = measureTcpConnectRtt("1.1.1.1", 443, 2000)
        state = state.copy(pingMs = ping, phase = "Testing Download (10 MB)...")
        onProgress(state)

        try {
            val downStart = System.nanoTime()
            var downloadedBytes = 0L
            httpClient.newCall(Request.Builder().url(downUrl).get().build()).execute().use { resp ->
                if (!resp.isSuccessful) error("Download HTTP ${resp.code}")
                val stream = resp.body?.byteStream() ?: error("Empty body")
                val buf = ByteArray(32_768)
                while (true) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    downloadedBytes += n
                }
            }
            val downSec = ((System.nanoTime() - downStart) / 1_000_000_000.0).coerceAtLeast(0.001)
            val downBps = downloadedBytes / downSec

            state = state.copy(downloadBps = downBps, phase = "Testing Upload (2 MB)...")
            onProgress(state)

            val payload = ByteArray(2_000_000)
            val upStart = System.nanoTime()
            val reqBody = payload.toRequestBody("application/octet-stream".toMediaType())
            httpClient.newCall(Request.Builder().url(upUrl).post(reqBody).build()).execute().use { resp ->
                if (!resp.isSuccessful) error("Upload HTTP ${resp.code}")
            }
            val upSec = ((System.nanoTime() - upStart) / 1_000_000_000.0).coerceAtLeast(0.001)
            val upBps = payload.size / upSec

            state = state.copy(uploadBps = upBps, phase = "Completed")
            onProgress(state)
            state
        } catch (e: Exception) {
            state = state.copy(phase = "Failed", error = e.message ?: "Speed test error")
            onProgress(state)
            state
        }
    }
}
