package com.myapps.networkmonitor.tile

import android.app.Activity
import android.net.VpnService
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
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
import kotlinx.coroutines.launch

@EntryPoint
@InstallIn(SingletonComponent::class)
interface VpnConsentEntryPoint {
    fun runtimeHub(): MonitorRuntimeHub
    fun vpnGuardController(): VpnGuardController
}

class VpnConsentActivity : ComponentActivity() {
    companion object {
        const val EXTRA_NEXT_MODE = "next_mode"
    }

    private val entryPoint: VpnConsentEntryPoint by lazy {
        EntryPointAccessors.fromApplication(applicationContext, VpnConsentEntryPoint::class.java)
    }

    private val vpnConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            applyModeAndStart()
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prepIntent = runCatching { VpnService.prepare(this) }.getOrNull()
        if (prepIntent != null) {
            runCatching { vpnConsentLauncher.launch(prepIntent) }.onFailure { finish() }
        } else {
            applyModeAndStart()
            finish()
        }
    }

    private fun applyModeAndStart() {
        val hub = entryPoint.runtimeHub()
        val vpn = entryPoint.vpnGuardController()
        val requestedName = intent?.getStringExtra(EXTRA_NEXT_MODE)
        val mode = requestedName?.let { raw ->
            VodafoneGatewayMode.entries.firstOrNull { it.name == raw }
        } ?: VodafoneGatewayMode.DATA_SAVER

        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            hub.ensureLoaded()
            hub.setGatewayModeAndNotify(mode)
            vpn.setGuardMode(mode, hub.uiState.value.vodafoneState.gatewayConfig.customBlockedDomains)
            vpn.startVpnService()
        }
    }
}
