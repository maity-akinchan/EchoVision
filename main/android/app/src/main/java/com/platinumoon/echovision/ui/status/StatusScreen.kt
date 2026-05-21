package com.platinumoon.echovision.ui.status

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.platinumoon.echovision.connection.pi.PiConnectionManager
import com.platinumoon.echovision.ml.LocalLlmProcessor
import org.json.JSONObject

@Composable
fun StatusScreen() {
    val connectionStatus by PiConnectionManager.connectionStatus.collectAsState()
    val activeFeature    by PiConnectionManager.activeFeature.collectAsState()
    val edgeVersion      by PiConnectionManager.edgeVersion.collectAsState()
    val standaloneMode   by PiConnectionManager.standaloneMode.collectAsState()
    val lastHb           by PiConnectionManager.lastHeartbeatMs.collectAsState()
    val logs             by PiConnectionManager.logs.collectAsState()
    val llmDescription   by LocalLlmProcessor.description.collectAsState()
    val llmAvailable     by LocalLlmProcessor.isAvailable.collectAsState()
    val enginesRunning   by PiConnectionManager.enginesRunning.collectAsState()

    // Human-readable heartbeat
    val hbAgoMs = if (lastHb > 0) System.currentTimeMillis() - lastHb else -1L
    val hbText  = when {
        lastHb == 0L    -> "Waiting…"
        hbAgoMs < 6000  -> "${hbAgoMs / 1000}s ago"
        else            -> "${hbAgoMs / 1000}s ago ⚠"
    }
    val hbColor = when {
        lastHb == 0L    -> Color(0xFF888888)
        hbAgoMs < 6000  -> Color(0xFF4CAF50)
        hbAgoMs < 12000 -> Color(0xFFFFC107)
        else            -> Color(0xFFF44336)
    }

    // Parse latest environment detection
    val latestDetections = remember(logs) {
        logs.reversed().firstOrNull { it.contains("\"type\":") && it.contains("environment") }
            ?.let { parseDetections(it) } ?: emptyList()
    }

    var showRegisterDialog by remember { mutableStateOf(false) }
    var newFaceName        by remember { mutableStateOf("") }
    var snackbarMessage    by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp, 42.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            "EchoVision Status",
            fontSize = 22.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { contentDescription = "EchoVision Status page" }
        )

        // ── Connection card ────────────────────────────────────────────────
        Card(modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Connection status: $connectionStatus" }) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        if (connectionStatus == "Connected") Icons.Filled.Bluetooth else Icons.Filled.BluetoothDisabled,
                        contentDescription = null,
                        tint = if (connectionStatus == "Connected") Color(0xFF2196F3) else Color(0xFF888888)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(connectionStatus, fontWeight = FontWeight.SemiBold)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Favorite, contentDescription = null, tint = hbColor, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Heartbeat: $hbText", color = hbColor, fontSize = 13.sp)
                }
                Text("Edge version: $edgeVersion", fontSize = 12.sp, color = Color(0xFF888888))
                Text("Mode: $activeFeature", fontSize = 12.sp)
                if (standaloneMode) {
                    Text(
                        "⚠ Standalone Mode — Pi offline",
                        color = MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics { contentDescription = "Warning: Pi is offline, standalone mode active" }
                    )
                }
            }
        }

        // ── Engine Control card ────────────────────────────────────────────
        if (connectionStatus == "Connected") {
            val enginesColor = when (enginesRunning) {
                "true"     -> Color(0xFF4CAF50)
                "starting" -> Color(0xFFFFC107)
                "stopping" -> Color(0xFFFFC107)
                "false"    -> Color(0xFF888888)
                else       -> Color(0xFF888888)
            }
            val enginesLabel = when (enginesRunning) {
                "true"     -> "Inference stack running"
                "starting" -> "Starting engines…"
                "stopping" -> "Stopping engines…"
                "false"    -> "Inference stack idle"
                else       -> "Engine status unknown"
            }
            Card(
                modifier = Modifier.fillMaxWidth()
                    .semantics { contentDescription = "Inference engine control: $enginesLabel" }
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            if (enginesRunning == "true") Icons.Filled.PlayArrow else Icons.Filled.Stop,
                            contentDescription = null,
                            tint = enginesColor
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(enginesLabel, color = enginesColor, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { PiConnectionManager.startEngines() },
                            enabled = enginesRunning == "false" || enginesRunning == "unknown",
                            modifier = Modifier.weight(1f)
                                .semantics { contentDescription = "Start Pi inference stack" }
                        ) {
                            Icon(Icons.Filled.PlayArrow, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text("Start Engines", fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = { PiConnectionManager.stopEngines() },
                            enabled = enginesRunning == "true",
                            modifier = Modifier.weight(1f)
                                .semantics { contentDescription = "Stop Pi inference stack" },
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
                        ) {
                            Icon(Icons.Filled.Stop, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text("Stop Engines", fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        // ── Environment detections ─────────────────────────────────────────
        Text("Environment", fontWeight = FontWeight.SemiBold)
        if (latestDetections.isEmpty()) {
            Text(
                "Waiting for scene data…",
                color = Color(0xFF888888),
                modifier = Modifier.semantics { contentDescription = "No environment data yet" }
            )
        } else {
            latestDetections.forEach { desc ->
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = desc },
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Text(desc, modifier = Modifier.padding(10.dp), fontSize = 14.sp)
                }
            }
        }

        // ── LLM Scene Description ──────────────────────────────────────────
        if (!llmDescription.isNullOrBlank()) {
            Text(
                if (llmAvailable) "Scene (Local LLM)" else "Scene Description",
                fontWeight = FontWeight.SemiBold
            )
            Card(
                modifier = Modifier.fillMaxWidth()
                    .semantics { contentDescription = "Scene description: $llmDescription" },
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
            ) {
                Text(llmDescription!!, modifier = Modifier.padding(10.dp), fontSize = 14.sp)
            }
        }

        // Parse latest OCR result — prefer live OcrProcessor state, fallback to log
        val liveOcrResult by com.platinumoon.echovision.ml.OcrProcessor.latestResult.collectAsState()
        val ocrProcessing by com.platinumoon.echovision.ml.OcrProcessor.isProcessing.collectAsState()

        val latestOcrResult = remember(logs) {
            logs.reversed().firstOrNull { it.contains("\"type\":") && it.contains("ocr_result") }
                ?.let { runCatching { org.json.JSONObject(it) }.getOrNull() }
        }

        val ocrText = liveOcrResult?.fullText ?: latestOcrResult?.optString("text", "")
        val ocrTextType = liveOcrResult?.textType?.displayName ?: latestOcrResult?.optString("text_type", "")
        val ocrConfidence = liveOcrResult?.confidence ?: latestOcrResult?.optDouble("confidence", 0.0)?.toFloat()
        val ocrScript = liveOcrResult?.detectedScript ?: latestOcrResult?.optString("script", "")
        val ocrBlockCount = liveOcrResult?.textBlocks?.size ?: latestOcrResult?.optInt("block_count", 0)

        if (!ocrText.isNullOrBlank() || ocrProcessing) {
            Text("Text Recognition", fontWeight = FontWeight.SemiBold)

            if (ocrProcessing) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
                ) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text("Processing text…", fontSize = 14.sp)
                    }
                }
            }

            if (!ocrText.isNullOrBlank()) {
                Card(
                    modifier = Modifier.fillMaxWidth()
                        .semantics { contentDescription = "OCR result: $ocrText" },
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
                ) {
                    Column(Modifier.padding(12.dp)) {
                        // Header with type badge
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                when (ocrTextType) {
                                    "Sign" -> Icons.Filled.Signpost
                                    "Document" -> Icons.Filled.Description
                                    "Label" -> Icons.Filled.Label
                                    "Screen" -> Icons.Filled.PhoneAndroid
                                    else -> Icons.Filled.TextFields
                                },
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                ocrTextType ?: "Text",
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Spacer(Modifier.width(8.dp))
                            if (ocrConfidence != null && ocrConfidence > 0) {
                                Text(
                                    "${(ocrConfidence * 100).toInt()}%",
                                    fontSize = 11.sp,
                                    color = Color(0xFF888888)
                                )
                            }
                            if (!ocrScript.isNullOrBlank() && ocrScript != "und") {
                                Spacer(Modifier.width(6.dp))
                                Text("• $ocrScript", fontSize = 11.sp, color = Color(0xFF888888))
                            }
                            if (ocrBlockCount != null && ocrBlockCount > 1) {
                                Spacer(Modifier.width(6.dp))
                                Text("• ${ocrBlockCount} blocks", fontSize = 11.sp, color = Color(0xFF888888))
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(ocrText, fontSize = 14.sp)
                    }
                }
            }
        }

        Spacer(Modifier.weight(1f))

        // ── Device Actions ────────────────────────────────────────────────
        Text("Device Actions", fontWeight = FontWeight.SemiBold)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { PiConnectionManager.sendCalibrationCommand("exposure") },
                modifier = Modifier.weight(1f).semantics { contentDescription = "Calibrate camera exposure on Pi" }
            ) { Text("Calibrate Exposure", fontSize = 12.sp) }

            OutlinedButton(
                onClick = { PiConnectionManager.resetMotionBaseline() },
                modifier = Modifier.weight(1f).semantics { contentDescription = "Reset motion detection baseline on Pi" }
            ) { Text("Reset Motion", fontSize = 12.sp) }
        }

        // Feature 4: OCR button
        OutlinedButton(
            onClick = {
                PiConnectionManager.sendCommand("""{"action":"capture_ocr_frame"}""")
                snackbarMessage = "OCR capture requested — waiting for frame…"
            },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Request OCR text scan from Pi camera" }
        ) {
            Icon(Icons.Filled.TextFields, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text("OCR / Read Text")
        }

        // Feature 2: Face registration with null check
        Button(
            onClick = {
                if (PiConnectionManager.faceEngine?.lastUnrecognizedEmbedding != null) {
                    showRegisterDialog = true
                } else {
                    snackbarMessage = "No unrecognized face in memory yet"
                }
            },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Register the last unrecognized face with a name" }
        ) {
            Icon(Icons.Filled.PersonAdd, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text("Register Last Unrecognized Face")
        }

        // Snackbar for feedback
        if (snackbarMessage != null) {
            Snackbar(
                modifier = Modifier.padding(4.dp),
                action = {
                    TextButton(onClick = { snackbarMessage = null }) { Text("OK") }
                }
            ) { Text(snackbarMessage!!) }
            LaunchedEffect(snackbarMessage) {
                kotlinx.coroutines.delay(3000)
                snackbarMessage = null
            }
        }

        if (showRegisterDialog) {
            AlertDialog(
                onDismissRequest = { showRegisterDialog = false },
                title = { Text("Register Face") },
                text = {
                    Column {
                        Text("Enter the name for the last detected person:")
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            value = newFaceName,
                            onValueChange = { newFaceName = it },
                            label = { Text("Name") },
                            singleLine = true,
                            modifier = Modifier.semantics { contentDescription = "Enter person name field" }
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            if (newFaceName.isNotBlank()) {
                                val success = PiConnectionManager.faceEngine?.registerLastFace(newFaceName.trim()) ?: false
                                snackbarMessage = if (success) "\"${newFaceName.trim()}\" registered" else "Registration failed"
                            }
                            showRegisterDialog = false
                            newFaceName = ""
                        },
                        modifier = Modifier.semantics { contentDescription = "Save face registration" }
                    ) { Text("Save") }
                },
                dismissButton = {
                    TextButton(onClick = { showRegisterDialog = false }) { Text("Cancel") }
                }
            )
        }
    }
}

/** Convert JSON detection log entry into human-readable strings. */
private fun parseDetections(json: String): List<String> {
    return try {
        val obj   = JSONObject(json)
        val arr   = obj.getJSONArray("detections")
        (0 until arr.length()).map { i ->
            val d       = arr.getJSONObject(i)
            val label   = d.optString("label", "object").replaceFirstChar { it.uppercaseChar() }
            val prox    = d.optString("proximity", "nearby")
            val dir     = d.optString("direction", "ahead")
            val conf    = (d.optDouble("confidence", 0.0) * 100).toInt()
            // Feature 4: Enrich traffic light with color info
            val extra = if (label == "Traffic light" && d.has("traffic_light_color")) {
                " — ${d.optString("traffic_light_color")}"
            } else ""
            "$label detected $prox, to the $dir ($conf%)$extra"
        }
    } catch (e: Exception) { listOf("Could not parse detection data") }
}
