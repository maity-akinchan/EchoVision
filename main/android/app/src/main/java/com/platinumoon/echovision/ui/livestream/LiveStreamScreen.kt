package com.platinumoon.echovision.ui.livestream

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.Log
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.platinumoon.echovision.connection.pi.PiConnectionManager
import org.json.JSONObject

private const val TAG = "LiveStreamScreen"

/**
 * BUG 2 FIX: Actual MJPEG rendering instead of stub.
 *
 * Flow:
 * 1. User toggles live stream → Pi disables inference, starts sending JPEG chunks over BLE
 * 2. Each frame is split into 400-byte base64 chunks: {"type":"stream_chunk","idx":N,"total":T,"data":"<b64>"}
 * 3. This screen reassembles chunks into complete base64 strings → decodes to Bitmap
 * 4. Target: ~2 fps (BLE bandwidth constraint)
 */
@Composable
fun LiveStreamScreen() {
    var isLiveStreaming by remember { mutableStateOf(false) }
    var currentBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var frameCount by remember { mutableIntStateOf(0) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    // Reassembly buffer
    val chunkBuffer = remember { mutableMapOf<Int, String>() }
    var expectedTotal by remember { mutableIntStateOf(0) }

    // Observe stream chunks from PiConnectionManager
    val streamChunks by PiConnectionManager.streamChunks.collectAsState()

    // Process new chunks as they arrive
    LaunchedEffect(streamChunks) {
        if (!isLiveStreaming || streamChunks.isEmpty()) return@LaunchedEffect

        // Process the latest chunk (last element)
        val latestChunk = streamChunks.lastOrNull() ?: return@LaunchedEffect
        try {
            val json = JSONObject(latestChunk)
            if (json.optString("type") != "stream_chunk") return@LaunchedEffect

            val idx = json.getInt("idx")
            val total = json.getInt("total")
            val data = json.getString("data")

            expectedTotal = total
            chunkBuffer[idx] = data

            // Check if we have all chunks for this frame
            if (chunkBuffer.size >= total) {
                // Reassemble base64 string in order
                val fullBase64 = buildString {
                    for (i in 0 until total) {
                        append(chunkBuffer[i] ?: "")
                    }
                }
                chunkBuffer.clear()

                // Decode JPEG
                val bytes = Base64.decode(fullBase64, Base64.DEFAULT)
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (bitmap != null) {
                    currentBitmap?.recycle()
                    currentBitmap = bitmap
                    frameCount++
                    errorMsg = null
                } else {
                    errorMsg = "Failed to decode frame"
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Chunk parse error: ${e.message}")
        }
    }

    // Cleanup on dispose
    DisposableEffect(Unit) {
        onDispose {
            if (isLiveStreaming) {
                PiConnectionManager.setLiveStreamMode(false)
            }
            currentBitmap?.recycle()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .semantics { contentDescription = "Live stream screen" },
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            "Hub-Driven Inference (Live Stream)",
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.semantics { contentDescription = "Live stream page heading" }
        )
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
                if (!isLiveStreaming) {
                    currentBitmap?.recycle()
                    currentBitmap = null
                    chunkBuffer.clear()
                    frameCount = 0
                    errorMsg = null
                }
            },
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isLiveStreaming) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
            ),
            modifier = Modifier.semantics {
                contentDescription = if (isLiveStreaming) "Stop live stream" else "Start live stream"
            }
        ) {
            Text(if (isLiveStreaming) "Stop Live Stream" else "Start High-Bandwidth P2P Stream")
        }

        Spacer(modifier = Modifier.height(24.dp))

        if (isLiveStreaming) {
            // Frame display area
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(4f / 3f)
                    .background(Color.DarkGray),
                contentAlignment = Alignment.Center
            ) {
                if (currentBitmap != null) {
                    Image(
                        bitmap = currentBitmap!!.asImageBitmap(),
                        contentDescription = "Live camera feed from Pi",
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit
                    )
                } else {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = Color.White)
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            "Waiting for frames from Pi…\n(~2 fps over BLE)",
                            color = Color.White,
                            textAlign = TextAlign.Center,
                            fontSize = 13.sp
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Status bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    "Frames: $frameCount",
                    style = MaterialTheme.typography.labelMedium,
                    color = Color(0xFF4CAF50),
                    modifier = Modifier.semantics { contentDescription = "Frames received: $frameCount" }
                )
                if (expectedTotal > 0) {
                    Text(
                        "Chunks: ${chunkBuffer.size}/$expectedTotal",
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.Gray
                    )
                }
            }

            if (errorMsg != null) {
                Text(
                    errorMsg!!,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.labelSmall
                )
            }
        } else {
            Text(
                "Edge Inference is currently managing the environment natively to save power and bandwidth.",
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { contentDescription = "Edge inference mode active" }
            )
        }
    }
}
