package com.platinumoon.echovision.ui.status

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.platinumoon.echovision.connection.pi.PiConnectionManager
import com.platinumoon.echovision.ml.LocalLlmProcessor
import com.platinumoon.echovision.ui.theme.*
import org.json.JSONObject
import kotlinx.coroutines.launch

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
        lastHb == 0L    -> EchoTextMuted
        hbAgoMs < 6000  -> EchoSuccess
        hbAgoMs < 12000 -> EchoWarning
        else            -> EchoError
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
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // ── Header with gradient accent ─────────────────────────────────────
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.semantics { contentDescription = "EchoVision Status page" }
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(
                        Brush.linearGradient(listOf(GradientStart, GradientEnd))
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Filled.Visibility,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(22.dp)
                )
            }
            Spacer(Modifier.width(12.dp))
            Column {
                Text(
                    "EchoVision",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    "System Status",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // ── Connection card ─────────────────────────────────────────────────
        GlassCard(
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = "Connection status: $connectionStatus" }
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // Animated connection indicator dot
                    val dotColor = when (connectionStatus) {
                        "Connected" -> StatusConnected
                        "Scanning…", "Connecting…" -> StatusConnecting
                        else -> StatusDisconnected
                    }
                    val pulse = rememberInfiniteTransition(label = "conn_pulse")
                    val alpha by pulse.animateFloat(
                        initialValue = 0.4f, targetValue = 1f,
                        animationSpec = infiniteRepeatable(
                            tween(1000, easing = FastOutSlowInEasing),
                            RepeatMode.Reverse
                        ), label = "pulse_alpha"
                    )
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(
                                if (connectionStatus == "Connected") dotColor
                                else dotColor.copy(alpha = alpha)
                            )
                    )
                    Spacer(Modifier.width(10.dp))
                    Icon(
                        if (connectionStatus == "Connected") Icons.Filled.BluetoothConnected
                        else Icons.Filled.BluetoothDisabled,
                        contentDescription = null,
                        tint = dotColor,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        connectionStatus,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    StatusChip(Icons.Filled.Favorite, "Heartbeat", hbText, hbColor)
                    StatusChip(Icons.Filled.Memory, "Edge", edgeVersion, EchoSecondary)
                }

                Text(
                    "Mode: $activeFeature",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (standaloneMode) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(EchoError.copy(alpha = 0.1f))
                            .padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Filled.Warning, null, tint = EchoError, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "Standalone Mode — Pi offline",
                            color = EchoError,
                            fontWeight = FontWeight.SemiBold,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.semantics {
                                contentDescription = "Warning: Pi is offline, standalone mode active"
                            }
                        )
                    }
                }
            }
        }

        // ── Engine Control card ─────────────────────────────────────────────
        if (connectionStatus == "Connected") {
            val enginesColor = when (enginesRunning) {
                "true"     -> EchoSuccess
                "starting" -> EchoWarning
                "stopping" -> EchoWarning
                "false"    -> EchoTextMuted
                else       -> EchoTextMuted
            }
            val enginesLabel = when (enginesRunning) {
                "true"     -> "Inference stack running"
                "starting" -> "Starting engines…"
                "stopping" -> "Stopping engines…"
                "false"    -> "Inference stack idle"
                else       -> "Engine status unknown"
            }
            GlassCard(
                modifier = Modifier.fillMaxWidth()
                    .semantics { contentDescription = "Inference engine control: $enginesLabel" }
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            if (enginesRunning == "true") Icons.Filled.PlayArrow else Icons.Filled.StopCircle,
                            contentDescription = null,
                            tint = enginesColor,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            enginesLabel,
                            color = enginesColor,
                            fontWeight = FontWeight.SemiBold,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = { PiConnectionManager.startEngines() },
                            enabled = enginesRunning == "false" || enginesRunning == "unknown",
                            modifier = Modifier.weight(1f)
                                .semantics { contentDescription = "Start Pi inference stack" },
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = EchoSuccess,
                                contentColor = Color.White
                            )
                        ) {
                            Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Start", style = MaterialTheme.typography.labelLarge)
                        }
                        OutlinedButton(
                            onClick = { PiConnectionManager.stopEngines() },
                            enabled = enginesRunning == "true",
                            modifier = Modifier.weight(1f)
                                .semantics { contentDescription = "Stop Pi inference stack" },
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = EchoError
                            )
                        ) {
                            Icon(Icons.Filled.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Stop", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }

        // ── Environment detections ──────────────────────────────────────────
        SectionHeader(icon = Icons.Filled.Explore, title = "Environment")
        if (latestDetections.isEmpty()) {
            Text(
                "Waiting for scene data…",
                color = EchoTextMuted,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { contentDescription = "No environment data yet" }
            )
        } else {
            latestDetections.forEach { desc ->
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = desc },
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(EchoSecondary)
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            desc,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
        }

        // ── LLM Scene Description ───────────────────────────────────────────
        if (!llmDescription.isNullOrBlank()) {
            SectionHeader(
                icon = Icons.Filled.AutoAwesome,
                title = if (llmAvailable) "Scene (Local LLM)" else "Scene Description"
            )
            Card(
                modifier = Modifier.fillMaxWidth()
                    .semantics { contentDescription = "Scene description: $llmDescription" },
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(
                    containerColor = EchoPrimary.copy(alpha = 0.08f)
                )
            ) {
                Row(Modifier.padding(14.dp)) {
                    Icon(
                        Icons.Filled.AutoAwesome,
                        contentDescription = null,
                        tint = EchoPrimary,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        llmDescription!!,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }

        // ── OCR Results ─────────────────────────────────────────────────────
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
            SectionHeader(icon = Icons.Filled.TextFields, title = "Text Recognition")

            if (ocrProcessing) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = EchoSecondary.copy(alpha = 0.08f)
                    )
                ) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = EchoSecondary
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            "Processing text…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = EchoSecondary
                        )
                    }
                }
            }

            if (!ocrText.isNullOrBlank()) {
                Card(
                    modifier = Modifier.fillMaxWidth()
                        .semantics { contentDescription = "OCR result: $ocrText" },
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = EchoTertiary.copy(alpha = 0.08f)
                    )
                ) {
                    Column(Modifier.padding(14.dp)) {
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
                                tint = EchoTertiary,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                ocrTextType ?: "Text",
                                fontWeight = FontWeight.SemiBold,
                                style = MaterialTheme.typography.labelLarge,
                                color = EchoTertiary
                            )
                            Spacer(Modifier.width(8.dp))
                            if (ocrConfidence != null && ocrConfidence > 0) {
                                Surface(
                                    shape = RoundedCornerShape(4.dp),
                                    color = EchoTextMuted.copy(alpha = 0.2f)
                                ) {
                                    Text(
                                        "${(ocrConfidence * 100).toInt()}%",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = EchoTextSecondary,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                    )
                                }
                            }
                            if (!ocrScript.isNullOrBlank() && ocrScript != "und") {
                                Spacer(Modifier.width(6.dp))
                                Text("• $ocrScript", style = MaterialTheme.typography.labelSmall, color = EchoTextMuted)
                            }
                            if (ocrBlockCount != null && ocrBlockCount > 1) {
                                Spacer(Modifier.width(6.dp))
                                Text("• ${ocrBlockCount} blocks", style = MaterialTheme.typography.labelSmall, color = EchoTextMuted)
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            ocrText,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
        }

        Spacer(Modifier.weight(1f))

        // ── Device Actions ──────────────────────────────────────────────────
        SectionHeader(icon = Icons.Filled.TouchApp, title = "Device Actions")

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ActionButton(
                text = "Calibrate",
                icon = Icons.Filled.Tune,
                color = EchoSecondary,
                modifier = Modifier.weight(1f)
                    .semantics { contentDescription = "Calibrate camera exposure on Pi" }
            ) { PiConnectionManager.sendCalibrationCommand("exposure") }

            ActionButton(
                text = "Reset Motion",
                icon = Icons.Filled.RestartAlt,
                color = EchoTertiary,
                modifier = Modifier.weight(1f)
                    .semantics { contentDescription = "Reset motion detection baseline on Pi" }
            ) { PiConnectionManager.resetMotionBaseline() }
        }

        // Feature 4: OCR button — uses edge camera
        OutlinedButton(
            onClick = {
                PiConnectionManager.sendCommand("""{"action":"capture_ocr_frame"}""")
                snackbarMessage = "OCR capture requested — waiting for edge camera frame…"
            },
            modifier = Modifier.fillMaxWidth()
                .height(48.dp)
                .semantics { contentDescription = "Request OCR text scan from edge camera" },
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.outlinedButtonColors(
                contentColor = EchoTertiary
            )
        ) {
            Icon(Icons.Filled.TextFields, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("OCR / Read Text (Edge Camera)", style = MaterialTheme.typography.labelLarge)
        }

        // Feature 2: Face registration with null check
        val scope = rememberCoroutineScope()
        var faceToName by remember { mutableStateOf<com.platinumoon.echovision.data.db.FaceEntry?>(null) }
        
        Button(
            onClick = {
                scope.launch {
                    val face = PiConnectionManager.faceRepository?.getMostRecentUnnamedFace()
                    if (face != null) {
                        faceToName = face
                        showRegisterDialog = true
                    } else {
                        snackbarMessage = "No unrecognized face in memory yet"
                    }
                }
            },
            modifier = Modifier.fillMaxWidth()
                .height(48.dp)
                .semantics { contentDescription = "Register the last unrecognized face with a name" },
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = EchoPrimary,
                contentColor = Color.White
            )
        ) {
            Icon(Icons.Filled.PersonAdd, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Register Last Unrecognized Face", style = MaterialTheme.typography.labelLarge)
        }

        // Snackbar for feedback
        if (snackbarMessage != null) {
            Snackbar(
                modifier = Modifier.padding(4.dp),
                shape = RoundedCornerShape(12.dp),
                containerColor = MaterialTheme.colorScheme.inverseSurface,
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
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.semantics { contentDescription = "Enter person name field" }
                        )
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            if (newFaceName.isNotBlank() && faceToName != null) {
                                scope.launch {
                                    try {
                                        PiConnectionManager.faceRepository?.setUserLabel(faceToName!!.id, newFaceName.trim())
                                        snackbarMessage = "\"${newFaceName.trim()}\" registered"
                                    } catch (e: Exception) {
                                        snackbarMessage = "Registration failed"
                                    }
                                }
                            }
                            showRegisterDialog = false
                            newFaceName = ""
                        },
                        modifier = Modifier.semantics { contentDescription = "Save face registration" }
                    ) { Text("Save") }
                },
                dismissButton = {
                    TextButton(onClick = { showRegisterDialog = false }) { Text("Cancel") }
                },
                shape = RoundedCornerShape(20.dp)
            )
        }

        Spacer(Modifier.height(8.dp))
    }
}

// ═══════════════════════════════════════════════════════════════════════════════
// Reusable components
// ═══════════════════════════════════════════════════════════════════════════════

@Composable
private fun GlassCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        content()
    }
}

@Composable
private fun StatusChip(
    icon: ImageVector,
    label: String,
    value: String,
    color: Color
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(color.copy(alpha = 0.1f))
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(6.dp))
        Column {
            Text(label, style = MaterialTheme.typography.labelSmall, color = color.copy(alpha = 0.7f))
            Text(value, style = MaterialTheme.typography.labelMedium, color = color, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun SectionHeader(icon: ImageVector, title: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.width(8.dp))
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onBackground
        )
    }
}

@Composable
private fun ActionButton(
    text: String,
    icon: ImageVector,
    color: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.height(44.dp),
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = color)
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(text, style = MaterialTheme.typography.labelMedium)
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
