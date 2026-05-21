package com.platinumoon.echovision.ui.setup

import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.platinumoon.echovision.connection.pi.PiConnectionManager
import com.platinumoon.echovision.ui.theme.*

/**
 * PairingScreen — shown on first launch.
 *
 * Headphone-style pairing: no QR code, no manual steps.
 * The app scans for EchoVision glasses and connects automatically
 * via BLE. The Pi sends the device secret in the connect_ack
 * notification, which is saved to secure prefs automatically.
 *
 * onPaired() is called once the BLE connection reaches "Connected".
 */
@Composable
fun PairingScreen(onPaired: () -> Unit) {
    val connStatus by PiConnectionManager.connectionStatus.collectAsState()

    // Auto-start scanning as soon as this screen appears
    LaunchedEffect(Unit) {
        PiConnectionManager.connect()
    }

    // Navigate away once connected
    LaunchedEffect(connStatus) {
        if (connStatus == "Connected") {
            onPaired()
        }
    }

    val isScanning = connStatus.contains("Scanning") || connStatus.contains("Connecting") || connStatus.contains("Reconnecting")

    // Pulsing ring animation
    val infiniteTransition = rememberInfiniteTransition(label = "bt_pulse")
    val ring1Scale by infiniteTransition.animateFloat(
        initialValue = 1f, targetValue = 2.0f,
        animationSpec = infiniteRepeatable(tween(1600, easing = LinearEasing), RepeatMode.Restart),
        label = "ring1"
    )
    val ring1Alpha by infiniteTransition.animateFloat(
        initialValue = 0.5f, targetValue = 0f,
        animationSpec = infiniteRepeatable(tween(1600, easing = LinearEasing), RepeatMode.Restart),
        label = "ring1a"
    )
    val ring2Scale by infiniteTransition.animateFloat(
        initialValue = 1f, targetValue = 2.0f,
        animationSpec = infiniteRepeatable(tween(1600, 800, easing = LinearEasing), RepeatMode.Restart),
        label = "ring2"
    )
    val ring2Alpha by infiniteTransition.animateFloat(
        initialValue = 0.5f, targetValue = 0f,
        animationSpec = infiniteRepeatable(tween(1600, 800, easing = LinearEasing), RepeatMode.Restart),
        label = "ring2a"
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(EchoBgDark, EchoBgDarkElevated)
                )
            )
            .semantics { contentDescription = "Pairing screen" },
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(32.dp),
            modifier = Modifier.padding(horizontal = 40.dp)
        ) {

            // Pulsing Bluetooth icon
            Box(contentAlignment = Alignment.Center) {
                if (isScanning) {
                    Box(
                        modifier = Modifier
                            .size(100.dp)
                            .scale(ring1Scale)
                            .background(EchoPrimary.copy(alpha = ring1Alpha), CircleShape)
                    )
                    Box(
                        modifier = Modifier
                            .size(100.dp)
                            .scale(ring2Scale)
                            .background(EchoPrimary.copy(alpha = ring2Alpha), CircleShape)
                    )
                }
                Box(
                    modifier = Modifier
                        .size(100.dp)
                        .background(EchoPrimary.copy(alpha = 0.15f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Filled.Bluetooth,
                        contentDescription = null,
                        tint = EchoPrimary,
                        modifier = Modifier.size(52.dp)
                    )
                }
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    "Looking for EchoVision Glasses",
                    fontSize = 22.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = EchoTextPrimary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.semantics { contentDescription = "Searching for glasses" }
                )
                Text(
                    "Make sure the glasses are powered on and nearby.\nThey will connect automatically — just like headphones.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = EchoTextSecondary,
                    textAlign = TextAlign.Center,
                    lineHeight = 22.sp
                )
            }

            // Status chip
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = when {
                        connStatus.contains("Connected") -> EchoSuccess.copy(alpha = 0.15f)
                        connStatus.contains("Error")     -> MaterialTheme.colorScheme.errorContainer
                        else                             -> EchoPrimary.copy(alpha = 0.1f)
                    }
                ),
                shape = RoundedCornerShape(50.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (isScanning) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                            color = EchoPrimary
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .background(
                                    when {
                                        connStatus.contains("Connected") -> EchoSuccess
                                        connStatus.contains("Error")     -> MaterialTheme.colorScheme.error
                                        else                             -> EchoTextSecondary
                                    },
                                    CircleShape
                                )
                        )
                    }
                    Text(
                        text = connStatus,
                        style = MaterialTheme.typography.labelLarge,
                        color = when {
                            connStatus.contains("Connected") -> EchoSuccess
                            connStatus.contains("Error")     -> MaterialTheme.colorScheme.error
                            else                             -> EchoPrimary
                        }
                    )
                }
            }

            // Retry button — only shown on error / not found states
            if (!isScanning && !connStatus.contains("Connected")) {
                OutlinedButton(
                    onClick = { PiConnectionManager.connect() },
                    modifier = Modifier.semantics { contentDescription = "Retry connection" }
                ) {
                    Text("Retry")
                }
            }
        }
    }
}
