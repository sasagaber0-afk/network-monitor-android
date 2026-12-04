package com.myapps.networkmonitor.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.filled.Analytics
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Router
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SimCard
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.myapps.networkmonitor.ui.screens.AnalyticsScreen
import com.myapps.networkmonitor.ui.screens.AppsAndVpnScreen
import com.myapps.networkmonitor.ui.screens.IspWebLoginScreen
import com.myapps.networkmonitor.ui.screens.OverviewScreen
import com.myapps.networkmonitor.ui.screens.QualityScreen
import com.myapps.networkmonitor.ui.screens.RouterScreen
import com.myapps.networkmonitor.ui.screens.SettingsScreen
import com.myapps.networkmonitor.ui.screens.SetupPermissionsScreen
import com.myapps.networkmonitor.ui.screens.UserGuideScreen
import com.myapps.networkmonitor.ui.screens.VodafoneScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private object Routes {
    const val OVERVIEW = "overview"
    const val APPS = "apps"
    const val ROUTER = "router"
    const val VODAFONE = "vodafone"
    const val QUALITY = "quality"
    const val ANALYTICS = "analytics"
    const val SETTINGS = "settings"
    const val ISP_WEB_LOGIN = "isp_web_login"
    const val SETUP = "setup"
    const val USER_GUIDE = "user_guide"
}

internal val ALL_APP_ROUTES = listOf(
    Routes.OVERVIEW,
    Routes.APPS,
    Routes.ROUTER,
    Routes.VODAFONE,
    Routes.QUALITY,
    Routes.ANALYTICS,
    Routes.SETTINGS,
    Routes.ISP_WEB_LOGIN,
    Routes.SETUP,
    Routes.USER_GUIDE,
)

private data class BottomTab(val route: String, val label: String, val icon: ImageVector)

private val bottomTabs = listOf(
    BottomTab(Routes.OVERVIEW, "Overview", Icons.Default.Home),
    BottomTab(Routes.APPS, "Apps", Icons.Default.Security),
    BottomTab(Routes.ROUTER, "Router", Icons.Default.Router),
    BottomTab(Routes.VODAFONE, "Vodafone", Icons.Default.SimCard),
    BottomTab(Routes.QUALITY, "Quality", Icons.Default.Speed),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NetworkMonitorApp(viewModel: MainViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val navController = rememberNavController()
    val snackbarHostState = remember { SnackbarHostState() }
    val ioScope = rememberCoroutineScope()

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        if (!state.hasUsageStatsPermission) {
            runCatching { context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
        }
    }

    val vpnPrepareLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            viewModel.onVpnPermissionGranted()
        }
    }

    val harPickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            ioScope.launch(Dispatchers.IO) {
                runCatching {
                    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    if (bytes != null) viewModel.importVodafoneHarBytes(bytes)
                }.onFailure { err ->
                    android.util.Log.w("NetworkMonitorUI", "HAR open failed: ${err.javaClass.simpleName}")
                }
            }
        }
    }

    LaunchedEffect(state.statusBannerMessage) {
        val msg = state.statusBannerMessage
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            viewModel.clearBannerMessage()
        }
    }

    val layoutDir = if (state.preferences.appLanguage == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr
    val backStack by navController.currentBackStackEntryAsState()
    val currentRoute = backStack?.destination?.route ?: Routes.OVERVIEW
    val showScaffoldChrome = currentRoute != Routes.ISP_WEB_LOGIN

    CompositionLocalProvider(LocalLayoutDirection provides layoutDir) {
        Scaffold(
            topBar = {
                if (showScaffoldChrome) {
                    TopAppBar(
                        title = {
                            Text(
                                when (currentRoute) {
                                    Routes.ANALYTICS -> "Usage Analytics & Export"
                                    Routes.SETTINGS -> "Settings & Updates"
                                    Routes.SETUP -> "Permissions & Setup"
                                    Routes.USER_GUIDE -> "User Guide • دليل الاستخدام"
                                    else -> "NetworkMonitor"
                                }
                            )
                        },
                        navigationIcon = {
                            if (
                                currentRoute == Routes.ANALYTICS ||
                                currentRoute == Routes.SETTINGS ||
                                currentRoute == Routes.SETUP ||
                                currentRoute == Routes.USER_GUIDE
                            ) {
                                IconButton(onClick = { navController.popBackStack() }) {
                                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                                }
                            }
                        },
                        actions = {
                            IconButton(onClick = {
                                navController.navigate(Routes.USER_GUIDE) { launchSingleTop = true }
                            }) {
                                Icon(Icons.AutoMirrored.Filled.HelpOutline, contentDescription = "User Guide")
                            }
                            IconButton(onClick = {
                                viewModel.refreshKnownNetworksAndAnalytics()
                                navController.navigate(Routes.ANALYTICS) { launchSingleTop = true }
                            }) {
                                Icon(Icons.Default.Analytics, contentDescription = "Analytics")
                            }
                            IconButton(onClick = {
                                navController.navigate(Routes.SETTINGS) { launchSingleTop = true }
                            }) {
                                Icon(Icons.Default.Settings, contentDescription = "Settings")
                            }
                        },
                    )
                }
            },
            snackbarHost = { SnackbarHost(snackbarHostState) },
            bottomBar = {
                if (showScaffoldChrome) {
                    NavigationBar {
                        bottomTabs.forEach { tab ->
                            NavigationBarItem(
                                selected = currentRoute == tab.route,
                                onClick = {
                                    navController.navigate(tab.route) {
                                        popUpTo(Routes.OVERVIEW) { saveState = true }
                                        launchSingleTop = true
                                        restoreState = true
                                    }
                                },
                                icon = { Icon(tab.icon, contentDescription = tab.label) },
                                label = { Text(tab.label) },
                            )
                        }
                    }
                }
            },
        ) { innerPadding ->
            val contentModifier = if (showScaffoldChrome) Modifier.padding(innerPadding) else Modifier
            NavHost(
                navController = navController,
                startDestination = Routes.OVERVIEW,
                modifier = contentModifier,
            ) {
                composable(Routes.OVERVIEW) {
                    OverviewScreen(
                        state = state,
                        onRequestPermissions = {
                            val reqs = buildList {
                                if (Build.VERSION.SDK_INT >= 33) {
                                    add(Manifest.permission.POST_NOTIFICATIONS)
                                    add(Manifest.permission.NEARBY_WIFI_DEVICES)
                                }
                                add(Manifest.permission.ACCESS_FINE_LOCATION)
                            }.toTypedArray()
                            runCatching { permLauncher.launch(reqs) }
                        },
                        onOpenSetup = { navController.navigate(Routes.SETUP) { launchSingleTop = true } },
                        onOpenUserGuide = { navController.navigate(Routes.USER_GUIDE) { launchSingleTop = true } },
                        onToggleHotspotOverride = viewModel::setHotspotOverride,
                        onOpenVodafoneTab = {
                            navController.navigate(Routes.VODAFONE) {
                                popUpTo(Routes.OVERVIEW) { saveState = true }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                        onOpenRouterTab = {
                            navController.navigate(Routes.ROUTER) {
                                popUpTo(Routes.OVERVIEW) { saveState = true }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                    )
                }
                composable(Routes.APPS) {
                    AppsAndVpnScreen(
                        state = state,
                        onToggleVpn = { start ->
                            val consent = viewModel.startOrStopVpn(start)
                            if (consent != null) runCatching { vpnPrepareLauncher.launch(consent) }
                        },
                        onToggleProxy = viewModel::toggleLocalProxyServer,
                        onSetGuardMode = { mode -> viewModel.setGuardMode(mode) },
                        onAddBlockedDomain = viewModel::addCustomBlockedDomain,
                        onRemoveBlockedDomain = viewModel::removeCustomBlockedDomain,
                        onToggleAppBlocked = { pkg, label, blocked ->
                            viewModel.toggleAppBlocked(pkg, label, blocked)
                        },
                        onSetAppLimit = { pkg, label, capBps ->
                            viewModel.setAppBandwidthLimit(pkg, label, capBps)
                        },
                        onSetGlobalLimit = viewModel::setGlobalSpeedLimit,
                        onSetAppQuota = { pkg, label, mb, period, action, slow ->
                            viewModel.setAppQuota(pkg, label, mb, period, action, slow)
                        },
                    )
                }
                composable(Routes.ROUTER) {
                    RouterScreen(
                        state = state,
                        onConnectPassword = viewModel::connectRouterWithPassword,
                        onRefresh = viewModel::refreshRouterDetails,
                        onToggleMobileData = viewModel::toggleRouterMobileData,
                        onBlockDevice = viewModel::toggleRouterDeviceBlock,
                        onPinStaticIp = viewModel::pinDeviceStaticIp,
                        onApplyDnsPreset = viewModel::applyCleanBrowsingDns,
                        onVerifyCleanBrowsing = viewModel::verifyCleanBrowsingOnRouter,
                        onToggleDoHBlock = viewModel::toggleDoHBypassBlocking,
                        onSaveBlockedWebsites = viewModel::saveBlockedWebsites,
                        onBlockSiteForDevice = viewModel::blockWebsiteForDevice,
                        onSetNetMode = viewModel::setRouterNetMode,
                        onSetAntennaMode = viewModel::setRouterAntennaMode,
                        onSaveTimeRule = viewModel::saveRouterTimeRule,
                        onDeleteTimeRule = viewModel::deleteRouterTimeRule,
                        onSendSms = viewModel::sendRouterSms,
                        onDeleteSms = viewModel::deleteRouterSms,
                        onRunUssd = viewModel::runRouterUssd,
                        onSetRouterQuota = viewModel::setRouterMonthlyQuota,
                        onRebootRouter = viewModel::rebootRouter,
                    )
                }
                composable(Routes.VODAFONE) {
                    VodafoneScreen(
                        state = state,
                        onOpenWebPortalLogin = {
                            navController.navigate(Routes.ISP_WEB_LOGIN) { launchSingleTop = true }
                        },
                        onImportCurlText = viewModel::importVodafoneCurls,
                        onLaunchHarPicker = { runCatching { harPickerLauncher.launch(arrayOf("*/*")) } },
                        onSyncNow = viewModel::syncVodafoneNow,
                        onUpdateGuardConfig = viewModel::updateVodafoneGuardConfig,
                        onSetGatewayMode = { mode -> viewModel.setGuardMode(mode) },
                        onSaveCompanionConfig = viewModel::updateCompanionConfig,
                        onTestTelegram = viewModel::testTelegramNotification,
                        onPushCloudflare = viewModel::pushToCloudflare,
                    )
                }
                composable(Routes.QUALITY) {
                    QualityScreen(
                        state = state,
                        onRunProbe = viewModel::runQualityProbe,
                        onRunSpeedTest = viewModel::runCloudflareSpeedTest,
                    )
                }
                composable(Routes.ANALYTICS) {
                    AnalyticsScreen(
                        state = state,
                        onSelectNetwork = { id, days -> viewModel.refreshKnownNetworksAndAnalytics(id, days) },
                        onSetMonthlyQuota = viewModel::setMonthlyQuota,
                        onDeleteNetwork = viewModel::deleteSavedNetwork,
                        onExportCsv = {
                            viewModel.exportCsvAndShare { shareIntent ->
                                runCatching { context.startActivity(shareIntent) }
                            }
                        },
                        onExportSqlite = {
                            viewModel.exportSqliteAndShare { shareIntent ->
                                runCatching { context.startActivity(shareIntent) }
                            }
                        },
                    )
                }
                composable(Routes.SETTINGS) {
                    SettingsScreen(
                        state = state,
                        isSelfUpdateSupported = viewModel.isSelfUpdateSupported,
                        onSetSpeedUnit = viewModel::setSpeedDisplayUnit,
                        onSetTickerStyle = viewModel::setTickerStyle,
                        onSetContentMode = viewModel::setContentMode,
                        onSetLanguage = viewModel::setLanguage,
                        onSetLaunchAtBoot = viewModel::setLaunchAtBoot,
                        onSetThemeMode = viewModel::setThemeMode,
                        onSetPalette = viewModel::setColorPalette,
                        onSetAmoled = viewModel::setAmoledBlack,
                        onOpenSetup = { navController.navigate(Routes.SETUP) { launchSingleTop = true } },
                        onOpenUserGuide = { navController.navigate(Routes.USER_GUIDE) { launchSingleTop = true } },
                        onStopMonitoring = viewModel::stopMonitoringService,
                        onCheckUpdate = { viewModel.checkForUpdate(forceRefresh = true) },
                        onDownloadInstallUpdate = { manifest ->
                            viewModel.downloadAndInstallUpdate(manifest) {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                    runCatching {
                                        context.startActivity(
                                            Intent(
                                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                                Uri.parse("package:${context.packageName}"),
                                            )
                                        )
                                    }
                                }
                            }
                        },
                    )
                }
                composable(Routes.SETUP) {
                    SetupPermissionsScreen(
                        state = state,
                        onRequestRuntimePermissions = {
                            val reqs = buildList {
                                if (Build.VERSION.SDK_INT >= 33) {
                                    add(Manifest.permission.POST_NOTIFICATIONS)
                                    add(Manifest.permission.NEARBY_WIFI_DEVICES)
                                }
                                add(Manifest.permission.ACCESS_FINE_LOCATION)
                            }.toTypedArray()
                            runCatching { permLauncher.launch(reqs) }
                        },
                        onRequestVpnConsent = {
                            viewModel.startOrStopVpn(true)?.let { runCatching { vpnPrepareLauncher.launch(it) } }
                        },
                    )
                }
                composable(Routes.USER_GUIDE) {
                    UserGuideScreen(
                        state = state,
                        onNavigateRoute = { target ->
                            val isBottomTab = bottomTabs.any { it.route == target }
                            if (target == Routes.ANALYTICS) {
                                viewModel.refreshKnownNetworksAndAnalytics()
                            }
                            navController.navigate(target) {
                                if (isBottomTab) {
                                    popUpTo(Routes.OVERVIEW) { saveState = true }
                                    restoreState = true
                                }
                                launchSingleTop = true
                            }
                        },
                    )
                }
                composable(Routes.ISP_WEB_LOGIN) {
                    IspWebLoginScreen(
                        onBack = { navController.popBackStack() },
                        onCapturedEvent = { ev -> viewModel.handleWebCaptureEvent(ev) },
                    )
                }
            }
        }
    }
}
