package com.platinumoon.echovision.ui

import androidx.compose.animation.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.*
import com.platinumoon.echovision.connection.pi.PiConnectionManager
import com.platinumoon.echovision.data.prefs.PreferencesManager
import com.platinumoon.echovision.ui.logs.LogsScreen
import com.platinumoon.echovision.ui.settings.AdvancedSettingsScreen
import com.platinumoon.echovision.ui.settings.SettingsScreen
import com.platinumoon.echovision.ui.livestream.LiveStreamScreen
import com.platinumoon.echovision.ui.status.StatusScreen
import com.platinumoon.echovision.ui.setup.PairingScreen
import com.platinumoon.echovision.ui.faces.FacesScreen
import com.platinumoon.echovision.ui.documents.DocumentsScreen
import com.platinumoon.echovision.ui.theme.*

private data class NavItem(
    val route: String,
    val label: String,
    val selectedIcon: androidx.compose.ui.graphics.vector.ImageVector,
    val unselectedIcon: androidx.compose.ui.graphics.vector.ImageVector,
    val desc: String
)

private val NAV_ITEMS = listOf(
    NavItem("Status",    "Status",    Icons.Filled.Visibility,   Icons.Outlined.Visibility,   "Navigate to Status screen"),
    NavItem("Logs",      "Logs",      Icons.Filled.Terminal,     Icons.Outlined.Terminal,      "Navigate to Logs screen"),
    NavItem("Faces",     "Faces",     Icons.Filled.Face,         Icons.Outlined.Face,          "Navigate to Faces screen"),
    NavItem("Documents", "Docs",      Icons.Filled.Description,  Icons.Outlined.Description,  "Navigate to Documents screen"),
    NavItem("Settings",  "Settings",  Icons.Filled.Settings,     Icons.Outlined.Settings,      "Navigate to Settings screen"),
    NavItem("Live",      "Live",      Icons.Filled.Sensors,      Icons.Outlined.Sensors,       "Navigate to Live Stream screen"),
)

@Composable
fun MainApp() {
    val context       = LocalContext.current
    val prefs         = remember { PreferencesManager.getInstance(context) }
    val pairedDeviceId by prefs.pairedDeviceId.collectAsState(initial = null)

    val navController = rememberNavController()

    // Show a loading frame while DataStore hydrates
    if (pairedDeviceId == null) return

    // Determine initial destination once when preferences are loaded
    val startDest = remember {
        if (pairedDeviceId!!.isEmpty()) "Pairing" else "Status"
    }

    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route

    // Observe connection status directly in MainApp — the composable that
    // owns navController — so navigation is never triggered from a callback
    // that could fire before NavHost finishes its first composition frame.
    val connStatus by PiConnectionManager.connectionStatus.collectAsState()

    // THE definitive guard: both conditions must be true at the same time.
    //  • connStatus == "Connected"  → BLE handshake complete
    //  • currentRoute == "Pairing"  → NavHost IS fully composed; its graph IS
    //                                  set (currentRoute is null until NavHost
    //                                  attaches the first back-stack entry).
    LaunchedEffect(connStatus, currentRoute) {
        if (connStatus == "Connected" && currentRoute == "Pairing") {
            navController.navigate("Status") {
                popUpTo("Pairing") { inclusive = true }
            }
        }
    }

    Scaffold(
        floatingActionButton = {
            if (currentRoute != "Pairing") {
                FloatingActionButton(
                    onClick = {
                        com.platinumoon.echovision.connection.pi.PiConnectionManager.unifiedProcessor?.triggerVoiceAgent()
                    },
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                ) {
                    Icon(Icons.Filled.Mic, contentDescription = "Trigger Voice Agent")
                }
            }
        },
        bottomBar = {
            if (currentRoute != "Pairing") {
                NavigationBar(
                    containerColor = MaterialTheme.colorScheme.surface,
                    tonalElevation = 0.dp
                ) {
                    val entry   by navController.currentBackStackEntryAsState()
                    val current = entry?.destination?.route
                    NAV_ITEMS.forEach { item ->
                        val selected = current == item.route
                        NavigationBarItem(
                            icon = {
                                Icon(
                                    if (selected) item.selectedIcon else item.unselectedIcon,
                                    contentDescription = null
                                )
                            },
                            label = { Text(item.label) },
                            selected = selected,
                            onClick = {
                                navController.navigate(item.route) {
                                    popUpTo(navController.graph.startDestinationId) { saveState = true }
                                    launchSingleTop = true
                                    restoreState    = true
                                }
                            },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = MaterialTheme.colorScheme.primary,
                                selectedTextColor = MaterialTheme.colorScheme.primary,
                                indicatorColor    = MaterialTheme.colorScheme.primaryContainer,
                                unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                            ),
                            modifier = Modifier.semantics { contentDescription = item.desc }
                        )
                    }
                }
            }
        },
        containerColor = MaterialTheme.colorScheme.background
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            NavHost(
                navController    = navController,
                startDestination = startDest,
            ) {
                composable("Status")   { StatusScreen() }
                composable("Logs")     { LogsScreen() }
                composable("Settings") {
                    SettingsScreen(
                        onNavigateToAdvanced = { navController.navigate("AdvancedSettings") },
                        onForgetDevice = {
                            navController.navigate("Pairing") {
                                popUpTo(0) { inclusive = true }
                            }
                        }
                    )
                }
                composable("AdvancedSettings") {
                    AdvancedSettingsScreen(
                        onBack = { navController.popBackStack() },
                        onForgetDevice = {
                            navController.navigate("Pairing") {
                                popUpTo(0) { inclusive = true }
                            }
                        }
                    )
                }
                composable("Live")      { LiveStreamScreen() }
                composable("Faces")     { FacesScreen() }
                composable("Documents") { DocumentsScreen() }
                composable("Pairing")  {
                    // onPaired is intentionally a no-op: navigation is driven
                    // by the LaunchedEffect above that observes connStatus AND
                    // currentRoute together, guaranteeing the NavHost graph is
                    // fully set before navigate() is ever called.
                    PairingScreen(onPaired = {})
                }
            }
        }
    }
}
