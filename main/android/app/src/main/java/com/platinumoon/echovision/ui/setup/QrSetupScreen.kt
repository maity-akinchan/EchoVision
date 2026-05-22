package com.platinumoon.echovision.ui.setup

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BluetoothSearching
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

@Composable
fun QrSetupScreen(onPaired: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().background(Color(0xFF0D0D1A)).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            Icons.Filled.BluetoothSearching,
            contentDescription = "Bluetooth Searching",
            tint = Color(0xFF7C4DFF),
            modifier = Modifier.size(72.dp)
        )
        Spacer(Modifier.height(24.dp))
        Text(
            "Searching for Headset...",
            style = MaterialTheme.typography.headlineSmall,
            color = Color.White,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(16.dp))
        Text(
            "Make sure your EchoVision headset is powered on. The app will pair automatically.",
            style = MaterialTheme.typography.bodyMedium,
            color = Color(0xFFB0B0C0),
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(32.dp))
        CircularProgressIndicator(color = Color(0xFF7C4DFF))
    }
}
