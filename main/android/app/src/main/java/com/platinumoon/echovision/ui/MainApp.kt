package com.platinumoon.echovision.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.navigation.compose.*
import com.platinumoon.echovision.ui.logs.LogsScreen
import com.platinumoon.echovision.ui.settings.SettingsScreen
import com.platinumoon.echovision.ui.livestream.LiveStreamScreen
import com.platinumoon.echovision.ui.status.StatusScreen

private data class NavItem(val route: String, val label: String, val icon: androidx.compose.ui.graphics.vector.ImageVector, val desc: String)

private val NAV_ITEMS = listOf(
    NavItem("Status",   "Status",   Icons.Filled.Visibility,  "Navigate to Status screen"),
    NavItem("Logs",     "Logs",     Icons.Filled.List,        "Navigate to Logs screen"),
    NavItem("Settings", "Settings", Icons.Filled.Settings,    "Navigate to Settings screen"),
    NavItem("Live",     "Live",     Icons.Filled.Sensors,     "Navigate to Live Stream screen"),
)

@Composable
fun MainApp() {
    val navController = rememberNavController()

    Scaffold(
        bottomBar = {
            NavigationBar {
                val entry    by navController.currentBackStackEntryAsState()
                val current  = entry?.destination?.route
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
        }
    ) { padding ->
        NavHost(
            navController    = navController,
            startDestination = "Status",
            modifier         = Modifier
        ) {
            composable("Status")   { StatusScreen() }
            composable("Logs")     { LogsScreen() }
            composable("Settings") { SettingsScreen() }
            composable("Live")     { LiveStreamScreen() }
        }
    }
}
