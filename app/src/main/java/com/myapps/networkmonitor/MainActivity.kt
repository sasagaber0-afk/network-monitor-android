package com.myapps.networkmonitor

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.content.ContextCompat
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.myapps.networkmonitor.service.MonitorRuntimeHub
import com.myapps.networkmonitor.service.NetworkMonitorService
import com.myapps.networkmonitor.ui.NetworkMonitorApp
import com.myapps.networkmonitor.ui.theme.NetworkMonitorTheme
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @Inject
    lateinit var runtimeHub: MonitorRuntimeHub

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        runCatching {
            val svc = Intent(this, NetworkMonitorService::class.java).apply {
                action = NetworkMonitorService.ACTION_START
            }
            ContextCompat.startForegroundService(this, svc)
        }
        setContent {
            val prefs by runtimeHub.uiState.collectAsStateWithLifecycle()
            NetworkMonitorTheme(
                themeMode = prefs.preferences.themeMode,
                colorPalette = prefs.preferences.colorPalette,
                amoledBlack = prefs.preferences.amoledBlack,
            ) {
                NetworkMonitorApp()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        runtimeHub.isUiForeground = true
    }

    override fun onStop() {
        runtimeHub.isUiForeground = false
        super.onStop()
    }
}
