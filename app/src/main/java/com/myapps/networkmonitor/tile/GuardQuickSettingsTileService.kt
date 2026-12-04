package com.myapps.networkmonitor.tile

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.myapps.networkmonitor.core.model.VodafoneGatewayMode
import com.myapps.networkmonitor.core.vpn.VpnGuardController
import com.myapps.networkmonitor.service.MonitorRuntimeHub
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

@EntryPoint
@InstallIn(SingletonComponent::class)
interface TileEntryPoint {
    fun runtimeHub(): MonitorRuntimeHub
    fun vpnGuardController(): VpnGuardController
}

class GuardQuickSettingsTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val entryPoint: TileEntryPoint by lazy {
        EntryPointAccessors.fromApplication(applicationContext, TileEntryPoint::class.java)
    }

    override fun onStartListening() {
        super.onStartListening()
        scope.launch {
            entryPoint.runtimeHub().ensureLoaded()
            refreshTileVisuals()
        }
    }

    override fun onClick() {
        super.onClick()
        val hub = entryPoint.runtimeHub()
        val vpn = entryPoint.vpnGuardController()
        scope.launch {
            hub.ensureLoaded()
            val currentMode = hub.uiState.value.vodafoneState.gatewayConfig.mode
            val nextMode = when (currentMode) {
                VodafoneGatewayMode.BYPASS -> VodafoneGatewayMode.MONITOR
                VodafoneGatewayMode.MONITOR -> VodafoneGatewayMode.DATA_SAVER
                VodafoneGatewayMode.DATA_SAVER -> VodafoneGatewayMode.KILL_SWITCH
                VodafoneGatewayMode.KILL_SWITCH -> VodafoneGatewayMode.MONITOR
            }
            hub.setGatewayModeAndNotify(nextMode)
            vpn.setGuardMode(nextMode, hub.uiState.value.vodafoneState.gatewayConfig.customBlockedDomains)
            refreshTileVisuals()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun refreshTileVisuals() {
        val tile = qsTile ?: return
        val mode = entryPoint.runtimeHub().uiState.value.vodafoneState.gatewayConfig.mode
        tile.label = "Vodafone Guard"
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = mode.arabicLabel
        }
        tile.state = if (mode == VodafoneGatewayMode.KILL_SWITCH || mode == VodafoneGatewayMode.DATA_SAVER) {
            Tile.STATE_ACTIVE
        } else {
            Tile.STATE_INACTIVE
        }
        tile.updateTile()
    }
}
