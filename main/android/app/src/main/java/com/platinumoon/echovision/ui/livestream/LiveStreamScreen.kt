package com.platinumoon.echovision.ui.livestream

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.Log
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Sensors
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.platinumoon.echovision.connection.pi.PiConnectionManager
import com.platinumoon.echovision.data.prefs.PreferencesManager
import com.platinumoon.echovision.ml.AndroidInferenceEngine
import com.platinumoon.echovision.ui.theme.*
import kotlinx.coroutines.*
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.Executors

private const val TAG = "LiveStream"
private const val STREAM_PORT = 8989

/**
 * LiveStreamScreen — Two modes:
 * 1. Wi-Fi Direct stream from Pi (when edge inference is ON and live mode toggled)
 * 2. Android camera + on-device YOLO inference (when edge inference is OFF)
 *
 * In mode 2, frames are analyzed with AndroidInferenceEngine and detections
 * are overlaid on the camera preview in real-time.
 */
@Composable
fun LiveStreamScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val prefs = remember { PreferencesManager.getInstance(context) }
    val edgeEnabled by prefs.edgeInferenceEnabled.collectAsState(initial = true)
    val inferenceModel by prefs.inferenceModel.collectAsState(initial = "yolo11n_float16")
    val logs by PiConnectionManager.logs.collectAsState()
    val edgeDetections = remember(logs) { parseLatestEdgeDetections(logs) }

    var isLiveStreaming by remember { mutableStateOf(false) }
    var latestFrame by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    var frameCount by remember { mutableIntStateOf(0) }
    var statusMsg by remember { mutableStateOf("Idle") }
    var serverJob by remember { mutableStateOf<Job?>(null) }
    var detections by remember { mutableStateOf<List<AndroidInferenceEngine.Detection>>(emptyList()) }

    val inferenceEngine = remember(inferenceModel) { AndroidInferenceEngine(context, inferenceModel) }
    val scope = rememberCoroutineScope()
    val currentIsLiveStreaming by rememberUpdatedState(isLiveStreaming)
    val currentEdgeEnabled by rememberUpdatedState(edgeEnabled)
    val currentServerJob by rememberUpdatedState(serverJob)
    val currentLatestFrame by rememberUpdatedState(latestFrame)

    DisposableEffect(Unit) {
        onDispose {
            currentServerJob?.cancel()
            if (currentIsLiveStreaming && currentEdgeEnabled) {
                PiConnectionManager.setLiveStreamMode(false)
            }
            currentLatestFrame?.recycle()
            inferenceEngine.shutdown()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(20.dp)
            .semantics { contentDescription = "Live stream screen" },
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // ── Header ──────────────────────────────────────────────────────────
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "Live stream heading" }
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(androidx.compose.foundation.shape.RoundedCornerShape(12.dp))
                    .background(
                        Brush.linearGradient(listOf(EchoError, EchoTertiary))
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Filled.Sensors,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(22.dp)
                )
            }
            Spacer(Modifier.width(12.dp))
            Column {
                Text(
                    "Live Camera",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    if (edgeEnabled) "Wi-Fi Direct stream from Pi"
                    else "Android camera with on-device YOLO",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Spacer(modifier = Modifier.height(16.dp))

        Button(
            onClick = {
                val starting = !isLiveStreaming
                isLiveStreaming = starting
                if (edgeEnabled) {
                    if (starting) {
                        statusMsg = "Starting TCP server on port $STREAM_PORT…"
                        frameCount = 0
                        detections = emptyList()
                        serverJob?.cancel()
                        serverJob = scope.launch(Dispatchers.IO) {
                            runStreamServer(
                                onListening = {
                                    PiConnectionManager.setLiveStreamMode(true)
                                },
                                onFrame = { bitmap ->
                                    withContext(Dispatchers.Main) {
                                        latestFrame?.recycle()
                                        latestFrame = bitmap
                                        frameCount++
                                    }
                                },
                                onStatus = { status -> scope.launch { statusMsg = status } }
                            )
                        }
                    } else {
                        PiConnectionManager.setLiveStreamMode(false)
                        serverJob?.cancel()
                        serverJob = null
                        latestFrame?.recycle()
                        latestFrame = null
                        frameCount = 0
                        detections = emptyList()
                        statusMsg = "Stopped"
                    }
                } else if (starting) {
                    statusMsg = "Android camera inference running"
                } else {
                    detections = emptyList()
                    frameCount = 0
                    statusMsg = "Stopped"
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
                .semantics {
                    contentDescription = if (isLiveStreaming) "Stop live stream" else "Start live stream"
                },
            shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isLiveStreaming) EchoError else EchoPrimary,
                contentColor = Color.White
            )
        ) {
            Text(
                if (isLiveStreaming) "Stop"
                else if (edgeEnabled) "Start Wi-Fi Direct Stream"
                else "Start Android Inference",
                style = MaterialTheme.typography.labelLarge
            )
        }

        Spacer(modifier = Modifier.height(10.dp))
        Text(statusMsg, style = MaterialTheme.typography.labelMedium, color = EchoTextSecondary)
        Spacer(modifier = Modifier.height(10.dp))

        // ── Mode 1: Pi stream with detection overlay ──────────────────────
        if (edgeEnabled && isLiveStreaming) {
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
                    DetectionOverlay(detections = edgeDetections, modifier = Modifier.fillMaxSize())
                } else {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(color = Color.White)
                        Spacer(modifier = Modifier.height(12.dp))
                        Text("Waiting for Pi to connect…", color = Color.White, fontSize = 13.sp)
                    }
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                "Frames: $frameCount | Detections: ${edgeDetections.size}",
                style = MaterialTheme.typography.labelMedium,
                color = EchoSuccess,
                modifier = Modifier.semantics { contentDescription = "Frames received: $frameCount" }
            )
        }

        // ── Mode 2: Android camera with on-device inference ───────────────
        if (!edgeEnabled && isLiveStreaming) {
            AndroidCameraInference(
                inferenceEngine = inferenceEngine,
                onDetections = { dets ->
                    detections = dets
                    frameCount++
                    if (dets.isNotEmpty()) {
                        // Notify connection manager about local detections
                        val detectionsJson = dets.joinToString(",", "[", "]") { d ->
                            detectionToJson(d)
                        }
                        // Post to logs so StatusScreen can show them
                        PiConnectionManager.postLocalDetections(detectionsJson)
                    }
                }
            )
            Spacer(modifier = Modifier.height(8.dp))
            if (detections.isNotEmpty()) {
                Text(
                    detections.take(3).joinToString(" · ") { "${it.label} (${(it.confidence * 100).toInt()}%)" },
                    style = MaterialTheme.typography.labelMedium,
                    color = EchoSuccess
                )
            }
        }

        if (!isLiveStreaming && edgeEnabled) {
            Text(
                "Edge inference is managing the environment natively to save power.",
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { contentDescription = "Edge inference mode active" }
            )
        } else if (!isLiveStreaming && !edgeEnabled) {
            Text(
                "Android inference is paused.",
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { contentDescription = "Android inference paused" }
            )
        }
    }
}

/** Camera preview with real-time YOLO inference overlay. */
@Composable
private fun AndroidCameraInference(
    inferenceEngine: AndroidInferenceEngine,
    onDetections: (List<AndroidInferenceEngine.Detection>) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var detections by remember { mutableStateOf<List<AndroidInferenceEngine.Detection>>(emptyList()) }
    val executor = remember { Executors.newSingleThreadExecutor() }

    DisposableEffect(Unit) {
        onDispose { executor.shutdown() }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(4f / 3f)
            .background(Color.Black)
    ) {
        AndroidView(
            factory = { ctx ->
                val previewView = PreviewView(ctx)
                val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
                cameraProviderFuture.addListener({
                    val cameraProvider = cameraProviderFuture.get()
                    val preview = Preview.Builder().build().also {
                        it.setSurfaceProvider(previewView.surfaceProvider)
                    }
                    val imageAnalysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                    imageAnalysis.setAnalyzer(executor) { imageProxy ->
                        val rawBitmap = imageProxy.toBitmap()
                        // Rotate 90° CCW to match physical camera mounting
                        val matrix = Matrix().apply { postRotate(-90f) }
                        val bitmap = Bitmap.createBitmap(
                            rawBitmap, 0, 0, rawBitmap.width, rawBitmap.height, matrix, true
                        )
                        rawBitmap.recycle()
                        val dets = inferenceEngine.detectObjects(bitmap)
                        bitmap.recycle()
                        imageProxy.close()
                        ContextCompat.getMainExecutor(ctx).execute {
                            detections = dets
                            onDetections(dets)
                        }
                    }
                    try {
                        cameraProvider.unbindAll()
                        cameraProvider.bindToLifecycle(
                            lifecycleOwner,
                            CameraSelector.DEFAULT_BACK_CAMERA,
                            preview,
                            imageAnalysis
                        )
                    } catch (e: Exception) {
                        Log.e(TAG, "Camera bind failed: ${e.message}")
                    }
                }, ContextCompat.getMainExecutor(ctx))
                previewView
            },
            modifier = Modifier.fillMaxSize()
        )
        DetectionOverlay(detections = detections, modifier = Modifier.fillMaxSize())
    }
}

/** Canvas overlay that draws bounding boxes and labels for detections. */
@Composable
private fun DetectionOverlay(
    detections: List<AndroidInferenceEngine.Detection>,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        detections.forEach { det ->
            val (ymin, xmin, ymax, xmax) = det.box.let {
                arrayOf(it[0], it[1], it[2], it[3])
            }
            val left = xmin * size.width
            val top = ymin * size.height
            val right = xmax * size.width
            val bottom = ymax * size.height

            val boxColor = when (det.label) {
                "person" -> Color(0xFF2196F3)
                "traffic light" -> Color(0xFFFFC107)
                "stop sign" -> Color(0xFFF44336)
                else -> Color(0xFF4CAF50)
            }

            drawRect(
                color = boxColor,
                topLeft = Offset(left, top),
                size = Size(right - left, bottom - top),
                style = Stroke(width = 3f)
            )
            drawRect(
                color = boxColor.copy(alpha = 0.3f),
                topLeft = Offset(left, top - 24f),
                size = Size(right - left, 24f)
            )
        }
    }
}

/**
 * TCP server that accepts one connection from the Pi and reads length-prefixed JPEG frames.
 */
private suspend fun runStreamServer(
    onListening: suspend () -> Unit,
    onFrame: suspend (android.graphics.Bitmap) -> Unit,
    onStatus: (String) -> Unit
) {
    var server: ServerSocket? = null
    try {
        server = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress("0.0.0.0", STREAM_PORT))
        }
        server.soTimeout = 0
        onStatus("Listening on port $STREAM_PORT — waiting for Pi…")

        onListening()

        while (currentCoroutineContext().isActive) {
            val socket = server.accept()
            onStatus("Pi connected from ${socket.inetAddress.hostAddress}")
            try {
                val input = DataInputStream(socket.getInputStream())
                while (currentCoroutineContext().isActive) {
                    val len = input.readInt()
                    if (len <= 0 || len > 5_000_000) continue
                    val buf = ByteArray(len)
                    input.readFully(buf)
                    val bitmap = BitmapFactory.decodeByteArray(buf, 0, len)
                    if (bitmap != null) {
                        onFrame(bitmap)
                    }
                }
            } catch (e: Exception) {
                if (currentCoroutineContext().isActive) {
                    onStatus("Disconnected — waiting for Pi…")
                }
            } finally {
                try { socket.close() } catch (_: Exception) {}
            }
        }
    } catch (e: Exception) {
        if (currentCoroutineContext().isActive) onStatus("Server error: ${e.message}")
    } finally {
        try { server?.close() } catch (_: Exception) {}
    }
}

private fun detectionToJson(d: AndroidInferenceEngine.Detection): String =
    org.json.JSONObject().apply {
        put("label", d.label)
        put("confidence", d.confidence)
        put("direction", d.direction)
        put("proximity", d.proximity)
        put("box", org.json.JSONArray(d.box))
    }.toString()

private fun parseLatestEdgeDetections(logs: List<String>): List<AndroidInferenceEngine.Detection> {
    val latest = logs.asReversed().firstOrNull {
        it.contains("\"type\"") && it.contains("environment") && !it.contains("\"source\":\"android\"")
    } ?: return emptyList()

    return runCatching {
        val arr = org.json.JSONObject(latest).optJSONArray("detections") ?: return emptyList()
        (0 until arr.length()).mapNotNull { i ->
            val obj = arr.optJSONObject(i) ?: return@mapNotNull null
            val box = obj.optJSONArray("box") ?: return@mapNotNull null
            if (box.length() < 4) return@mapNotNull null
            AndroidInferenceEngine.Detection(
                label = obj.optString("label", "object"),
                confidence = obj.optDouble("confidence", 0.0).toFloat(),
                box = FloatArray(4) { idx -> box.optDouble(idx, 0.0).toFloat() },
                direction = obj.optString("direction", "center"),
                proximity = obj.optString("proximity", "near")
            )
        }
    }.getOrDefault(emptyList())
}
