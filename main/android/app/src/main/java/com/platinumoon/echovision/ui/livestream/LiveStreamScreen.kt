package com.platinumoon.echovision.ui.livestream

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.platinumoon.echovision.connection.pi.PiConnectionManager

@Composable
fun LiveStreamScreen() {
    var isLiveStreaming by remember { mutableStateOf(false) }
    
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("Hub-Driven Inference (Live Stream)", style = MaterialTheme.typography.titleLarge)
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            "Move all compute logic from Raspberry Pi to Android device. Disables local edge inference.",
            style = MaterialTheme.typography.bodySmall,
            color = Color.Gray,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(24.dp))
        
        Button(
            onClick = {
                isLiveStreaming = !isLiveStreaming
                PiConnectionManager.setLiveStreamMode(isLiveStreaming)
            },
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isLiveStreaming) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
            )
        ) {
            Text(if (isLiveStreaming) "Stop Live Stream" else "Start High-Bandwidth P2P Stream")
        }
        
        Spacer(modifier = Modifier.height(32.dp))
        
        if (isLiveStreaming) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(4f/3f)
                    .background(Color.DarkGray),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = Color.White)
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        "Receiving P2P MJPEG Stream...\n(Running Android YOLOv8 & Logic)",
                        color = Color.White,
                        textAlign = TextAlign.Center
                    )
                }
            }
        } else {
            Text(
                "Edge Inference is currently managing the environment natively to save power and bandwidth.",
                textAlign = TextAlign.Center
            )
        }
    }
}
