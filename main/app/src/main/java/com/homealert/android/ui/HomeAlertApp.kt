package com.homealert.android.ui

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.homealert.android.data.model.MonitoringState
import com.homealert.android.ui.screens.GalleryScreen
import com.homealert.android.ui.screens.MonitorScreen
import com.homealert.android.ui.screens.SettingsScreen
import com.homealert.android.ui.screens.StealthBlackoutOverlay
import com.homealert.android.ui.theme.ElevatedSurface
import com.homealert.android.ui.theme.ObsidianCanvas

private enum class HomeAlertTab(val title: String, val icon: ImageVector) {
    MONITOR("Monitor", Icons.Default.Videocam),
    GALLERY("Gallery", Icons.Default.PhotoLibrary),
    SETTINGS("Settings", Icons.Default.Settings)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeAlertApp(
    viewModel: HomeAlertViewModel,
    hasCameraPermission: Boolean,
    onRequestPermissions: () -> Unit,
    onKeepScreenOnChanged: (Boolean) -> Unit,
    onStealthBrightnessChanged: (Boolean) -> Unit
) {
    val settings by viewModel.settings.collectAsState()
    val monitoringState by viewModel.monitoringState.collectAsState()
    val exitDelayRemaining by viewModel.exitDelayRemaining.collectAsState()
    val stealthActive by viewModel.stealthActive.collectAsState()
    val telemetry by viewModel.telemetry.collectAsState()
    val networkHealth by viewModel.networkHealth.collectAsState()
    val snapshots by viewModel.snapshots.collectAsState()
    val availableSims by viewModel.availableSims.collectAsState()
    val diagnosticLogs by viewModel.diagnosticLogs.collectAsState()
    val diagnosticRunning by viewModel.diagnosticRunning.collectAsState()
    val lastBanner by viewModel.lastBannerMessage.collectAsState()
    val pendingDeleteConsent by viewModel.pendingDeleteConsent.collectAsState()

    var currentTab by remember { mutableStateOf(HomeAlertTab.MONITOR) }
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(monitoringState, stealthActive) {
        onKeepScreenOnChanged(monitoringState != MonitoringState.IDLE || stealthActive)
    }

    LaunchedEffect(stealthActive) {
        onStealthBrightnessChanged(stealthActive)
    }

    LaunchedEffect(lastBanner) {
        lastBanner?.let { msg ->
            snackbarHostState.showSnackbar(msg)
            viewModel.clearBanner()
        }
    }

    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    val renderTabContent: @Composable () -> Unit = {
        when (currentTab) {
            HomeAlertTab.MONITOR -> MonitorScreen(
                settings = settings,
                monitoringState = monitoringState,
                exitDelayRemaining = exitDelayRemaining,
                telemetry = telemetry,
                networkHealth = networkHealth,
                snapshotCount = snapshots.size,
                hasCameraPermission = hasCameraPermission,
                onRequestPermissions = onRequestPermissions,
                onBindCamera = viewModel::bindCamera,
                onUpdateSettings = viewModel::updateSettings,
                onToggleMonitoring = viewModel::toggleMonitoring,
                onActivateStealth = { viewModel.toggleStealthMode(true) }
            )

            HomeAlertTab.GALLERY -> GalleryScreen(
                snapshots = snapshots,
                pendingDeleteConsent = pendingDeleteConsent,
                onDeleteConsentHandled = viewModel::onDeleteConsentHandled,
                onRefresh = viewModel::refreshGallery,
                onDeleteSnapshot = viewModel::deleteSnapshot
            )

            HomeAlertTab.SETTINGS -> SettingsScreen(
                settings = settings,
                availableSims = availableSims,
                diagnosticLogs = diagnosticLogs,
                diagnosticRunning = diagnosticRunning,
                onUpdateSettings = viewModel::updateSettings,
                onTestWifi = viewModel::runDiagnosticWifi,
                onTestTelcoData = viewModel::runDiagnosticTelcoData,
                onTestFallbackSms = viewModel::runDiagnosticSms,
                onRequestRuntimePermissions = onRequestPermissions
            )
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        if (isLandscape) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .background(ObsidianCanvas)
            ) {
                NavigationRail(containerColor = ElevatedSurface) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "HomeAlert",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    HomeAlertTab.entries.forEach { tab ->
                        NavigationRailItem(
                            selected = currentTab == tab,
                            onClick = {
                                currentTab = tab
                                if (tab == HomeAlertTab.GALLERY) viewModel.refreshGallery()
                                if (tab == HomeAlertTab.SETTINGS) {
                                    viewModel.refreshSims()
                                    viewModel.refreshNetworkHealth()
                                }
                            },
                            icon = { Icon(tab.icon, contentDescription = tab.title) },
                            label = { Text(tab.title) }
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                ) {
                    renderTabContent()
                }
            }
        } else {
            Scaffold(
                containerColor = ObsidianCanvas,
                topBar = {
                    CenterAlignedTopAppBar(
                        title = { Text("HomeAlert") },
                        colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
                            containerColor = ElevatedSurface
                        )
                    )
                },
                bottomBar = {
                    NavigationBar(containerColor = ElevatedSurface) {
                        HomeAlertTab.entries.forEach { tab ->
                            NavigationBarItem(
                                selected = currentTab == tab,
                                onClick = {
                                    currentTab = tab
                                    if (tab == HomeAlertTab.GALLERY) viewModel.refreshGallery()
                                    if (tab == HomeAlertTab.SETTINGS) {
                                        viewModel.refreshSims()
                                        viewModel.refreshNetworkHealth()
                                    }
                                },
                                icon = { Icon(tab.icon, contentDescription = tab.title) },
                                label = { Text(tab.title) }
                            )
                        }
                    }
                }
            ) { innerPadding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                ) {
                    renderTabContent()
                }
            }
        }

        if (stealthActive) {
            StealthBlackoutOverlay(
                monitoringState = monitoringState,
                networkHealth = networkHealth,
                snapshotCount = snapshots.size,
                onUnlock = { viewModel.toggleStealthMode(false) }
            )
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 16.dp)
        )
    }
}
