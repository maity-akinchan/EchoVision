package com.platinumoon.echovision.ui.livestream

import android.graphics.BitmapFactory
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
import kotlinx.coroutines.*
import java.io.DataInputStream
import java.net.ServerSocket

private const val TAG = "LiveStream"
private const val STREAM_PORT = 8989

/**
 * LiveStreamScreen — Receives MJPEG frames from Pi over Wi-Fi Direct TCP.
 *
 * Protocol: Pi connects to Android on port 8989 and sends:
 *   [4-byte big-endian length][JPEG bytes] per frame.
 * Target: ~8 fps over Wi-Fi Direct (vs ~2 fps over BLE).
 */
@Composable
fun LiveStreamScreen() {
    var isLiveStreaming by remember { mutableStateOf(false) }
    var latestFrame by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    var frameCount by remember { mutableIntStateOf(0) }
    var statusMsg by remember { mutableStateOf("Idle") }
    var serverJob by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()

    // Clean up on screen exit
    DisposableEffect(Unit) {
        onDispose {
            serverJob?.cancel()
            if (isLiveStreaming) {
                PiConnectionManager.setLiveStreamMode(false)
            }
            latestFrame?.recycle()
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
            "Live Camera Stream",
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.semantics { contentDescription = "Live stream heading" }
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            "Streams camera feed from Pi over Wi-Fi Direct TCP.\nDisables edge inference while active.",
            style = MaterialTheme.typography.bodySmall,
            color = Color.Gray,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(24.dp))

        Button(
            onClick = {
                isLiveStreaming = !isLiveStreaming
                PiConnectionManager.setLiveStreamMode(isLiveStreaming)
                if (isLiveStreaming) {
                    statusMsg = "Starting TCP server on port $STREAM_PORT…"
                    serverJob = scope.launch(Dispatchers.IO) {
                        runStreamServer(
                            onFrame = { bitmap ->
                                latestFrame?.recycle()
                                latestFrame = bitmap
                                frameCount++
                            },
                            onStatus = { statusMsg = it }
                        )
                    }
                } else {
                    serverJob?.cancel()
                    serverJob = null
                    latestFrame?.recycle()
                    latestFrame = null
                    frameCount = 0
                    statusMsg = "Stopped"
                }
            },
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isLiveStreaming) MaterialTheme.colorScheme.error
                                 else MaterialTheme.colorScheme.primary
            ),
            modifier = Modifier.semantics {
                contentDescription = if (isLiveStreaming) "Stop live stream" else "Start live stream"
            }
        ) {
            Text(if (isLiveStreaming) "Stop Live Stream" else "Start Wi-Fi Direct Stream")
        }

        Spacer(modifier = Modifier.height(16.dp))

        // Status
        Text(statusMsg, style = MaterialTheme.typography.labelMedium, color = Color.Gray)

        Spacer(modifier = Modifier.height(8.dp))

        if (isLiveStreaming) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(4f / 3f)
                    .background(Color.DarkGray),
                contentAlignment = Alignment.Center
            ) {
                val bmp = latestFrame
                if (bmp != null && !bmp.isRecycled) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "Live camera feed from Pi",
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit
                    )
                } else {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = Color.White)
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            "Waiting for Pi to connect…",
                            color = Color.White,
                            fontSize = 13.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
            Text(
                "Frames: $frameCount",
                style = MaterialTheme.typography.labelMedium,
                color = Color(0xFF4CAF50),
                modifier = Modifier.semantics { contentDescription = "Frames received: $frameCount" }
            )
        } else {
            Text(
                "Edge inference is managing the environment natively to save power.",
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { contentDescription = "Edge inference mode active" }
            )
        }
    }
}

/**
 * TCP server that accepts one connection from the Pi and reads length-prefixed JPEG frames.
 * Runs on Dispatchers.IO, cancelled when user stops the stream.
 */
private suspend fun runStreamServer(
    onFrame: (android.graphics.Bitmap) -> Unit,
    onStatus: (String) -> Unit
) {
    var server: ServerSocket? = null
    try {
        server = ServerSocket(STREAM_PORT)
        server.reuseAddress = true
        server.soTimeout = 0 // block until connection
        onStatus("Listening on port $STREAM_PORT — waiting for Pi…")
        Log.i(TAG, "Stream server listening on port $STREAM_PORT")

        while (currentCoroutineContext().isActive) {
            val socket = server.accept()
            onStatus("Pi connected from ${socket.inetAddress.hostAddress}")
            Log.i(TAG, "Pi connected: ${socket.inetAddress.hostAddress}")

            try {
                val input = DataInputStream(socket.getInputStream())
                while (currentCoroutineContext().isActive) {
                    // Read 4-byte big-endian length
                    val len = input.readInt()
                    if (len <= 0 || len > 5_000_000) {
                        Log.w(TAG, "Invalid frame length: $len — skipping")
                        continue
                    }
                    // Read JPEG bytes
                    val buf = ByteArray(len)
                    input.readFully(buf)
                    // Decode
                    val bitmap = BitmapFactory.decodeByteArray(buf, 0, len)
                    if (bitmap != null) {
                        withContext(Dispatchers.Main) { onFrame(bitmap) }
                    }
                }
            } catch (e: Exception) {
                if (currentCoroutineContext().isActive) {
                    Log.w(TAG, "Stream read error: ${e.message} — waiting for reconnect")
                    onStatus("Disconnected — waiting for Pi…")
                }
            } finally {
                try { socket.close() } catch (_: Exception) {}
            }
        }
    } catch (e: Exception) {
        if (currentCoroutineContext().isActive) {
            Log.e(TAG, "Stream server error: ${e.message}")
            onStatus("Server error: ${e.message}")
        }
    } finally {
        try { server?.close() } catch (_: Exception) {}
        Log.i(TAG, "Stream server stopped")
    }
}
