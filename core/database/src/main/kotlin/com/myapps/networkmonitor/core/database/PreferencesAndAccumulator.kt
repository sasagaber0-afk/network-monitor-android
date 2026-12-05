package com.myapps.networkmonitor.core.database

import android.content.Context
import android.util.Log
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.myapps.networkmonitor.core.model.MenuBarContentMode
import com.myapps.networkmonitor.core.model.NetworkIdentity
import com.myapps.networkmonitor.core.model.SpeedDisplayUnit
import com.myapps.networkmonitor.core.model.TickerDisplayStyle
import com.myapps.networkmonitor.core.model.TrafficTick
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

private const val PREFS_TAG = "NetworkMonitorPrefs"

private val Context.dataStore by preferencesDataStore(
    name = "network_monitor_prefs",
    corruptionHandler = ReplaceFileCorruptionHandler { err ->
        Log.w(PREFS_TAG, "Preferences DataStore corrupted (${err.javaClass.simpleName}); resetting to defaults")
        emptyPreferences()
    },
)

data class UserPreferences(
    val tickerStyle: TickerDisplayStyle = TickerDisplayStyle.SINGLE_LINE,
    val contentMode: MenuBarContentMode = MenuBarContentMode.DOWN_AND_UP,
    val speedDisplayUnit: SpeedDisplayUnit = SpeedDisplayUnit.BYTES_PER_SECOND,
    val hotspotShieldEnabled: Boolean = false,
    val appLanguage: String = "system", // system | en | ar | mixed
    val launchAtBootEnabled: Boolean = true,
    val themeMode: String = "system", // system | dark | light
    val colorPalette: String = "ocean", // ocean | emerald | sunset | violet | rose | gold | graphite | dynamic
    val amoledBlack: Boolean = false,
)

@Singleton
class PreferencesStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private object Keys {
        val TICKER_STYLE = stringPreferencesKey("statusBarDisplayStyle")
        val CONTENT_MODE = stringPreferencesKey("menuBarContentMode")
        val SPEED_UNIT = stringPreferencesKey("speedDisplayUnit")
        val HOTSPOT_SHIELD = booleanPreferencesKey("hotspotShieldEnabled")
        val LANGUAGE = stringPreferencesKey("appLanguage")
        val LAUNCH_AT_BOOT = booleanPreferencesKey("launchAtBoot")
        val THEME_MODE = stringPreferencesKey("themeMode")
        val COLOR_PALETTE = stringPreferencesKey("colorPalette")
        val AMOLED_BLACK = booleanPreferencesKey("amoledBlack")
    }

    val preferencesFlow: Flow<UserPreferences> = context.dataStore.data
        .catch { err ->
            Log.w(PREFS_TAG, "Preferences read failed (${err.javaClass.simpleName}); emitting defaults")
            emit(emptyPreferences())
        }
        .map { prefs ->
        UserPreferences(
            tickerStyle = TickerDisplayStyle.entries.firstOrNull { it.wireValue == prefs[Keys.TICKER_STYLE] }
                ?: TickerDisplayStyle.SINGLE_LINE,
            contentMode = MenuBarContentMode.entries.firstOrNull { it.wireValue == prefs[Keys.CONTENT_MODE] }
                ?: MenuBarContentMode.DOWN_AND_UP,
            speedDisplayUnit = SpeedDisplayUnit.entries.firstOrNull { it.wireValue == prefs[Keys.SPEED_UNIT] }
                ?: SpeedDisplayUnit.BYTES_PER_SECOND,
            hotspotShieldEnabled = prefs[Keys.HOTSPOT_SHIELD] ?: false,
            appLanguage = prefs[Keys.LANGUAGE] ?: "system",
            launchAtBootEnabled = prefs[Keys.LAUNCH_AT_BOOT] ?: true,
            themeMode = prefs[Keys.THEME_MODE] ?: "system",
            colorPalette = prefs[Keys.COLOR_PALETTE] ?: "ocean",
            amoledBlack = prefs[Keys.AMOLED_BLACK] ?: false,
        )
    }

    suspend fun setSpeedDisplayUnit(unit: SpeedDisplayUnit) {
        context.dataStore.edit { it[Keys.SPEED_UNIT] = unit.wireValue }
    }

    suspend fun setHotspotShieldEnabled(enabled: Boolean) {
        context.dataStore.edit { it[Keys.HOTSPOT_SHIELD] = enabled }
    }

    suspend fun setTickerStyle(style: TickerDisplayStyle) {
        context.dataStore.edit { it[Keys.TICKER_STYLE] = style.wireValue }
    }

    suspend fun setContentMode(mode: MenuBarContentMode) {
        context.dataStore.edit { it[Keys.CONTENT_MODE] = mode.wireValue }
    }

    suspend fun setAppLanguage(lang: String) {
        context.dataStore.edit { it[Keys.LANGUAGE] = lang }
    }

    suspend fun setLaunchAtBoot(enabled: Boolean) {
        context.dataStore.edit { it[Keys.LAUNCH_AT_BOOT] = enabled }
    }

    suspend fun setThemeMode(mode: String) {
        context.dataStore.edit { it[Keys.THEME_MODE] = mode }
    }

    suspend fun setColorPalette(palette: String) {
        context.dataStore.edit { it[Keys.COLOR_PALETTE] = palette }
    }

    suspend fun setAmoledBlack(enabled: Boolean) {
        context.dataStore.edit { it[Keys.AMOLED_BLACK] = enabled }
    }
}

enum class FlushTrigger(val wireValue: String) {
    TIMER("timer_elapsed"),
    VOLUME_DELTA("volume_delta_10mb"),
    NETWORK_HANDOVER("network_handover"),
    SYSTEM_SLEEP("system_sleep"),
    TERMINATION("app_termination"),
    MANUAL("manual"),
}

data class HourlyUsageDelta(
    val networkId: String,
    val bucketStartEpochSec: Long,
    val bytesIn: Long,
    val bytesOut: Long,
    val connectionType: String = "unknown",
    val measurementSource: String = "unavailable",
    val measurementQuality: String = "unavailable",
)

private data class BucketKey(
    val networkId: String,
    val bucketStartEpochSec: Long,
    val connectionType: String,
)
private data class MutableDelta(
    var bytesIn: Long = 0L,
    var bytesOut: Long = 0L,
    var measurementSource: String = "unavailable",
    var measurementQuality: String = "unavailable",
)

/**
 * In-RAM hourly usage buffer matching UsageAccumulator.swift:
 * batches 1Hz ticks into 3600s buckets and flushes on timer (15s default),
 * 10 MiB threshold, network handover, system sleep/screen-off, and service teardown.
 * Retains uncommitted RAM deltas safely if a SQLite flush fails.
 */
@Singleton
class UsageAccumulator(
    private val flushIntervalMs: Long = 15_000L,
    private val volumeThresholdBytes: Long = 10L * 1024L * 1024L,
    private val onEnsureNetwork: suspend (NetworkIdentity) -> Unit,
    private val onFlushBuckets: suspend (List<HourlyUsageDelta>) -> Unit,
    private val onLoadLifetimeBytes: suspend (String) -> Pair<Long, Long>,
) {
    private val mutex = Mutex()
    private val flushMutex = Mutex()
    private val buffer = linkedMapOf<BucketKey, MutableDelta>()
    private var uncommittedIn = 0L
    private var uncommittedOut = 0L
    private var activeNetwork: NetworkIdentity? = null
    private var activeLifetimeIn = 0L
    private var activeLifetimeOut = 0L
    private var lastFlushMs = System.currentTimeMillis()
    private var timerJob: Job? = null

    fun start(scope: CoroutineScope) {
        if (timerJob?.isActive == true) return
        val checkStepMs = flushIntervalMs.coerceIn(200L, 5_000L)
        timerJob = scope.launch(Dispatchers.Default) {
            while (isActive) {
                delay(checkStepMs)
                val shouldFlush = mutex.withLock {
                    (uncommittedIn + uncommittedOut) > 0L && (System.currentTimeMillis() - lastFlushMs) >= flushIntervalMs
                }
                if (shouldFlush) {
                    runCatching { flush(FlushTrigger.TIMER) }
                }
            }
        }
    }

    suspend fun stop() {
        timerJob?.cancel()
        timerJob = null
        runCatching { flush(FlushTrigger.TERMINATION) }
    }

    suspend fun setActiveNetwork(network: NetworkIdentity?) {
        val (sameNetwork, attrChanged, handoverFlushNeeded) = mutex.withLock {
            val prev = activeNetwork
            val same = prev?.fingerprintId == network?.fingerprintId
            val attrsDiffer = prev?.connectionType != network?.connectionType ||
                prev?.measurementSource != network?.measurementSource ||
                prev?.measurementQuality != network?.measurementQuality ||
                prev?.isHotspot != network?.isHotspot ||
                prev?.userFriendlyName != network?.userFriendlyName
            if (same) {
                activeNetwork = network
            }
            Triple(same, same && attrsDiffer, !same && (uncommittedIn + uncommittedOut) > 0L)
        }
        if (sameNetwork) {
            if (attrChanged && network != null) {
                runCatching { onEnsureNetwork(network) }
            }
            return
        }
        if (handoverFlushNeeded) {
            runCatching { flush(FlushTrigger.NETWORK_HANDOVER) }
        }
        if (network != null) {
            runCatching { onEnsureNetwork(network) }
        }
        val loaded = if (network != null) runCatching { onLoadLifetimeBytes(network.fingerprintId) }.getOrDefault(0L to 0L) else (0L to 0L)
        mutex.withLock {
            activeNetwork = network
            activeLifetimeIn = loaded.first
            activeLifetimeOut = loaded.second
        }
    }

    suspend fun discardNetwork(networkId: String) = mutex.withLock {
        val keys = buffer.keys.filter { it.networkId == networkId }
        for (k in keys) {
            val removed = buffer.remove(k)
            if (removed != null) {
                uncommittedIn = (uncommittedIn - removed.bytesIn).coerceAtLeast(0L)
                uncommittedOut = (uncommittedOut - removed.bytesOut).coerceAtLeast(0L)
            }
        }
        if (activeNetwork?.fingerprintId == networkId) {
            activeNetwork = null
            activeLifetimeIn = 0L
            activeLifetimeOut = 0L
        }
    }

    suspend fun record(tick: TrafficTick) {
        if (tick.bytesInDelta <= 0L && tick.bytesOutDelta <= 0L) return
        val hitThreshold = mutex.withLock {
            val net = activeNetwork ?: return@withLock false
            val epochSec = tick.timestampEpochMs / 1000L
            val bucketStart = (epochSec / 3600L) * 3600L
            val key = BucketKey(net.fingerprintId, bucketStart, net.connectionType.wireValue)
            val delta = buffer.getOrPut(key) { MutableDelta() }
            delta.bytesIn += tick.bytesInDelta
            delta.bytesOut += tick.bytesOutDelta
            delta.measurementSource = net.measurementSource.wireValue
            delta.measurementQuality = net.measurementQuality.wireValue
            uncommittedIn += tick.bytesInDelta
            uncommittedOut += tick.bytesOutDelta
            activeLifetimeIn += tick.bytesInDelta
            activeLifetimeOut += tick.bytesOutDelta
            (uncommittedIn + uncommittedOut) >= volumeThresholdBytes
        }
        if (hitThreshold) {
            runCatching { flush(FlushTrigger.VOLUME_DELTA) }
        }
    }

    suspend fun uncommittedTotalFor(
        networkId: String,
        sinceEpochSec: Long = 0L,
        untilEpochSec: Long = Long.MAX_VALUE,
    ): Pair<Long, Long> = mutex.withLock {
        val sinceBucket = (sinceEpochSec / 3600L) * 3600L
        var sumIn = 0L
        var sumOut = 0L
        for ((k, v) in buffer) {
            if (k.networkId == networkId && k.bucketStartEpochSec >= sinceBucket && k.bucketStartEpochSec <= untilEpochSec) {
                sumIn += v.bytesIn
                sumOut += v.bytesOut
            }
        }
        sumIn to sumOut
    }

    suspend fun uncommittedAllTotals(): Map<String, Pair<Long, Long>> = mutex.withLock {
        val map = linkedMapOf<String, Pair<Long, Long>>()
        for ((k, v) in buffer) {
            val prev = map[k.networkId] ?: (0L to 0L)
            map[k.networkId] = (prev.first + v.bytesIn) to (prev.second + v.bytesOut)
        }
        map
    }

    suspend fun uncommittedSnapshot(): List<HourlyUsageDelta> = mutex.withLock {
        buffer.entries.map { (k, v) ->
            HourlyUsageDelta(
                networkId = k.networkId,
                bucketStartEpochSec = k.bucketStartEpochSec,
                bytesIn = v.bytesIn,
                bytesOut = v.bytesOut,
                connectionType = k.connectionType,
                measurementSource = v.measurementSource,
                measurementQuality = v.measurementQuality,
            )
        }
    }

    suspend fun activeLifetimeTotals(): Pair<Long, Long> = mutex.withLock {
        activeLifetimeIn to activeLifetimeOut
    }

    suspend fun flush(@Suppress("UNUSED_PARAMETER") trigger: FlushTrigger = FlushTrigger.MANUAL) = flushMutex.withLock {
        val snapshot = mutex.withLock {
            if (buffer.isEmpty()) return@withLock emptyList()
            buffer.entries.map { (k, v) ->
                HourlyUsageDelta(
                    networkId = k.networkId,
                    bucketStartEpochSec = k.bucketStartEpochSec,
                    bytesIn = v.bytesIn,
                    bytesOut = v.bytesOut,
                    connectionType = k.connectionType,
                    measurementSource = v.measurementSource,
                    measurementQuality = v.measurementQuality,
                )
            }
        }
        if (snapshot.isEmpty()) return@withLock
        // Perform SQLite commit outside RAM lock, serialized by flushMutex so deltas are never double-committed!
        onFlushBuckets(snapshot)

        mutex.withLock {
            for (item in snapshot) {
                val key = BucketKey(item.networkId, item.bucketStartEpochSec, item.connectionType)
                val live = buffer[key] ?: continue
                live.bytesIn = (live.bytesIn - item.bytesIn).coerceAtLeast(0L)
                live.bytesOut = (live.bytesOut - item.bytesOut).coerceAtLeast(0L)
                if (live.bytesIn == 0L && live.bytesOut == 0L) {
                    buffer.remove(key)
                }
                uncommittedIn = (uncommittedIn - item.bytesIn).coerceAtLeast(0L)
                uncommittedOut = (uncommittedOut - item.bytesOut).coerceAtLeast(0L)
            }
            lastFlushMs = Instant.now().toEpochMilli()
        }
    }
}
