package com.platinumoon.echovision.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.*
import com.platinumoon.echovision.data.prefs.PreferencesManager
import com.platinumoon.echovision.ui.logs.LogsScreen
import com.platinumoon.echovision.ui.settings.SettingsScreen
import com.platinumoon.echovision.ui.livestream.LiveStreamScreen
import com.platinumoon.echovision.ui.status.StatusScreen
import com.platinumoon.echovision.ui.setup.PairingScreen
import com.platinumoon.echovision.ui.faces.FacesScreen
import com.platinumoon.echovision.ui.documents.DocumentsScreen

private data class NavItem(
    val route: String,
    val label: String,
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val desc: String
)

private val NAV_ITEMS = listOf(
    NavItem("Status",    "Status",    Icons.Filled.Visibility,      "Navigate to Status screen"),
    NavItem("Logs",      "Logs",      Icons.Filled.List,            "Navigate to Logs screen"),
    NavItem("Faces",     "Faces",     Icons.Filled.Face,            "Navigate to Faces screen"),
    NavItem("Documents", "Docs",      Icons.Filled.Description,     "Navigate to Documents screen"),
    NavItem("Settings",  "Settings",  Icons.Filled.Settings,        "Navigate to Settings screen"),
    NavItem("Live",      "Live",      Icons.Filled.Sensors,         "Navigate to Live Stream screen"),
)

@Composable
fun MainApp() {
    val context       = LocalContext.current
    val prefs         = remember { PreferencesManager.getInstance(context) }
    val pairedDeviceId by prefs.pairedDeviceId.collectAsState(initial = null)

    val navController = rememberNavController()

    // Determine start destination based on whether a device is already paired
    // null means still loading; empty string means not paired
    val startDest = when {
        pairedDeviceId == null -> null           // still loading — show nothing yet
        pairedDeviceId!!.isEmpty() -> "Pairing"  // not paired: show QR screen
        else -> "Status"                          // paired: go straight to main app
    }

    if (startDest == null) {
        // Brief loading state while DataStore resolves
        return
    }

    if (startDest == "Pairing") {
        // Full-screen pairing flow — no bottom nav
        PairingScreen(onPaired = {
            navController.navigate("Status") {
                popUpTo("Pairing") { inclusive = true }
            }
        })
        return
    }

    Scaffold(
        bottomBar = {
            NavigationBar {
                val entry   by navController.currentBackStackEntryAsState()
                val current = entry?.destination?.route
                NAV_ITEMS.forEach { item ->
                    NavigationBarItem(
                        icon = { Icon(item.icon, contentDescription = null) },
                        label = { Text(item.label) },
                        selected = current == item.route,
                        onClick = {
                            navController.navigate(item.route) {
                                popUpTo(navController.graph.startDestinationId) { saveState = true }
                                launchSingleTop = true
                                restoreState    = true
                            }
                        },
                        modifier = Modifier.semantics { contentDescription = item.desc }
                    )
                }
            }
        },
        modifier = Modifier.padding(8.dp, 36.dp, 8.dp, 8.dp)
    ) { padding ->
        NavHost(
            navController    = navController,
            startDestination = "Status",
            modifier         = Modifier.padding(padding)
        ) {
            composable("Status")   { StatusScreen() }
            composable("Logs")     { LogsScreen() }
            composable("Settings") {
                SettingsScreen(onForgetDevice = {
                    // Navigate to pairing screen after forgetting
                    navController.navigate("Pairing") {
                        popUpTo(0) { inclusive = true }
                    }
                })
            }
            composable("Live")      { LiveStreamScreen() }
            composable("Faces")     { FacesScreen() }
            composable("Documents") { DocumentsScreen() }
            composable("Pairing")  {
                PairingScreen(onPaired = {
                    navController.navigate("Status") {
                        popUpTo("Pairing") { inclusive = true }
                    }
                })
            }
        }
    }
}
