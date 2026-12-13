package com.platinumoon.echovision.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.platinumoon.echovision.connection.pi.PiConnectionManager
import com.platinumoon.echovision.data.prefs.PreferenceKeys
import com.platinumoon.echovision.data.prefs.PreferencesManager
import com.platinumoon.echovision.ui.theme.*
import com.platinumoon.echovision.util.LogExporter
import kotlinx.coroutines.launch

private data class ModelOption(
    val id: String,
    val displayName: String,
    val requiresAndroid: Boolean = false
)

private val MODEL_OPTIONS = listOf(
    ModelOption("yolo11n_float16", "YOLO11n (Recommended, Float16)"),
    ModelOption("yolox", "YOLOX (Legacy)"),
    ModelOption("yolov8n_float32", "YOLOv8n (Android Standalone)", requiresAndroid = true),
    ModelOption("rf_detr", "RF-DETR (Accurate, Android only)", requiresAndroid = true),
    ModelOption("yolo26n_float16", "YOLO26n (Compact, Float16)"),
    ModelOption("yolo26n_float32", "YOLO26n (Precise, Float32)"),
    ModelOption("densenet121", "DenseNet121 (Alternative Classifier)"),
    ModelOption("face_attrib_net", "FaceAttrib (Age/Emotion Detector)"),
    ModelOption("gear_guard_net", "GearGuard (PPE/Safety Detector)"),
    ModelOption("mobilenet_v3_large", "MobileNetV3 (Light)")
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AdvancedSettingsScreen(onBack: () -> Unit, onForgetDevice: () -> Unit = {}) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { PreferencesManager.getInstance(context) }

    val volumePref by prefs.volume.collectAsState(initial = 50)
    val syncCharging by prefs.syncOnCharging.collectAsState(initial = true)
    val localLlmEnabled by prefs.localLlmEnabled.collectAsState(initial = true)
    val llmAvailable by com.platinumoon.echovision.ml.LocalLlmProcessor.isAvailable.collectAsState()
    val verboseLogging by prefs.verboseLogging.collectAsState(initial = false)
    val twsAudioEnabled by prefs.twsAudioEnabled.collectAsState(initial = false)
    val inferenceModel by prefs.inferenceModel.collectAsState(initial = "yolo11n_float16")
    val standaloneMode by PiConnectionManager.standaloneMode.collectAsState()
    val geminiApiKey = remember { mutableStateOf(prefs.getGeminiApiKey() ?: "") }

    var showForgetDlg by remember { mutableStateOf(false) }
    var modelExpanded by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp).padding(top = 20.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        // ── Header ──────────────────────────────────────────────────────────
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.semantics { contentDescription = "Advanced Settings page" }
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.Filled.ArrowBack, contentDescription = "Go back")
            }
            Spacer(Modifier.width(8.dp))
            Text(
                "Advanced Settings",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground
            )
        }

        // ── Gemini Configuration ───────────────────────────────────────────
        SectionLabel("Cloud Services")
        OutlinedTextField(
            value = geminiApiKey.value,
            onValueChange = { 
                geminiApiKey.value = it
                prefs.saveGeminiApiKey(it)
            },
            label = { Text("Gemini API Key") },
            placeholder = { Text("AIzaSy...") },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            singleLine = true
        )
        Text(
            "Required for Option 2 (Full Android Inference with Gemini). Keep this secret.",
            style = MaterialTheme.typography.labelSmall,
            color = EchoTextMuted
        )

        HorizontalDivider()

        // ── Feature 1: Inference Model ────────────────────────────────────
        SectionLabel("Inference Model")
        ExposedDropdownMenuBox(
            expanded = modelExpanded,
            onExpandedChange = { modelExpanded = it },
            modifier = Modifier.semantics { contentDescription = "Inference model selector" }
        ) {
            OutlinedTextField(
                value = MODEL_OPTIONS.firstOrNull { it.id == inferenceModel }?.displayName ?: "YOLO11n (Recommended, Float16)",
                onValueChange = {},
                readOnly = true,
                label = { Text("Active Edge Model") },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(modelExpanded) },
                modifier = Modifier.fillMaxWidth().menuAnchor()
            )
            ExposedDropdownMenu(expanded = modelExpanded, onDismissRequest = { modelExpanded = false }) {
                MODEL_OPTIONS.forEach { option ->
                    val enabled = !option.requiresAndroid || standaloneMode
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(option.displayName, fontWeight = FontWeight.Medium)
                            }
                        },
                        onClick = {
                            scope.launch { prefs.set(PreferenceKeys.INFERENCE_MODEL, option.id) }
                            if (!option.requiresAndroid) PiConnectionManager.sendCommand("""{"action":"update_settings","data":{"inference_model":"${option.id}"}}""")
                            modelExpanded = false
                        },
                        enabled = enabled,
                        leadingIcon = {
                            if (option.id == inferenceModel) {
                                Icon(Icons.Filled.Check, contentDescription = null, tint = EchoPrimary)
                            }
                        }
                    )
                }
            }
        }
        
        HorizontalDivider()

        // ── Audio ──────────────────────────────────────────────────────────
        SectionLabel("Audio")
        SettingSlider("Pi Audio Volume", "${volumePref}%", volumePref.toFloat(), 0f..100f,
            onFinished = {
                val vol = it.toInt()
                scope.launch { prefs.set(PreferenceKeys.VOLUME, vol) }
                PiConnectionManager.sendCommand("""{"action":"update_settings","data":{"volume":$vol}}""")
            }
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Use as Bluetooth Speaker", modifier = Modifier.semantics { contentDescription = "Toggle TWS Bluetooth speaker mode" })
                Text("Route all phone audio to the glasses", style = MaterialTheme.typography.labelSmall, color = EchoTextMuted)
            }
            Switch(
                checked = twsAudioEnabled,
                onCheckedChange = { 
                    scope.launch { prefs.set(PreferenceKeys.TWS_AUDIO_ENABLED, it) }
                    PiConnectionManager.sendCommand("""{"action":"update_settings","data":{"tws_audio_enabled":$it}}""")
                },
                modifier = Modifier.semantics { contentDescription = if (twsAudioEnabled) "Speaker mode enabled" else "Speaker mode disabled" }
            )
        }

        HorizontalDivider()

        // ── Feature 4: Local LLM ──────────────────────────────────────────
        SectionLabel("Local LLM (On-Device)")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Scene Description", modifier = Modifier.semantics { contentDescription = "Toggle local LLM scene descriptions" })
                Text(
                    if (llmAvailable) "Gemma-3 1B active on device" else "Model not found — push via adb",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (llmAvailable) EchoSuccess else EchoTextMuted
                )
            }
            Switch(
                checked = localLlmEnabled,
                onCheckedChange = { scope.launch { prefs.set(PreferenceKeys.LOCAL_LLM_ENABLED, it) } },
                modifier = Modifier.semantics { contentDescription = if (localLlmEnabled) "Local LLM enabled" else "Local LLM disabled" }
            )
        }

        HorizontalDivider()

        // ── Sync ───────────────────────────────────────────────────────────
        SectionLabel("Data Sync")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Sync Logs on Charging Only", modifier = Modifier.semantics { contentDescription = "Only sync error logs to local database when device is charging" })
            Switch(
                checked = syncCharging,
                onCheckedChange = { scope.launch { prefs.set(PreferenceKeys.SYNC_ON_CHARGING, it) } },
                modifier = Modifier.semantics { contentDescription = if (syncCharging) "Sync on charging enabled" else "Sync on charging disabled" }
            )
        }

        HorizontalDivider()

        // ── Debugging & Logs ────────────────────────────────────────────────
        SectionLabel("Debugging & Logs")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Verbose Logging", modifier = Modifier.semantics { contentDescription = "Toggle verbose logging for debugging" })
            Switch(
                checked = verboseLogging,
                onCheckedChange = {
                    scope.launch { prefs.set(PreferenceKeys.VERBOSE_LOGGING, it) }
                    PiConnectionManager.sendCommand("""{"action":"update_settings","data":{"verbose_logging":$it}}""")
                },
                modifier = Modifier.semantics { contentDescription = if (verboseLogging) "Verbose logging enabled" else "Verbose logging disabled" }
            )
        }
        
        OutlinedButton(
            onClick = {
                scope.launch {
                    val uri = LogExporter.exportLogs(context)
                    if (uri != null) {
                        val shareIntent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(android.content.Intent.EXTRA_STREAM, uri)
                            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        context.startActivity(android.content.Intent.createChooser(shareIntent, "Share System Logs"))
                    }
                }
            },
            modifier = Modifier.fillMaxWidth().height(52.dp)
                .semantics { contentDescription = "Export system logs" }
        ) {
            Icon(Icons.Filled.Share, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text("Export System Logs")
        }

        HorizontalDivider()

        // ── Device pairing ─────────────────────────────────────────────────
        SectionLabel("Device Pairing")
        OutlinedButton(
            onClick = { showForgetDlg = true },
            modifier = Modifier.fillMaxWidth().height(52.dp)
                .semantics { contentDescription = "Forget paired Pi device and start pairing process again" },
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = EchoError)
        ) {
            Icon(Icons.Filled.LinkOff, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text("Forget Device & Re-Pair", style = MaterialTheme.typography.labelLarge)
        }

        HorizontalDivider()

        // ── Remote Management ──────────────────────────────────────────────
        SectionLabel("Remote Management")

        val connectionStatus by PiConnectionManager.connectionStatus.collectAsState()
        val gitPullStatus by PiConnectionManager.gitPullStatus.collectAsState()
        val gitPullOutput by PiConnectionManager.gitPullOutput.collectAsState()

        OutlinedButton(
            onClick = { PiConnectionManager.requestGitPullRestart() },
            enabled = connectionStatus == "Connected" && gitPullStatus != "pulling",
            modifier = Modifier.fillMaxWidth().height(48.dp)
                .semantics { contentDescription = "Pull latest code from git and restart Pi services" },
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = EchoSecondary)
        ) {
            if (gitPullStatus == "pulling") {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = EchoSecondary)
                Spacer(Modifier.width(8.dp))
                Text("Pulling latest code…", style = MaterialTheme.typography.labelLarge)
            } else {
                Icon(Icons.Filled.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Git Pull & Restart Edge", style = MaterialTheme.typography.labelLarge)
            }
        }
        if (gitPullOutput.isNotBlank()) {
            val statusColor = if (gitPullStatus == "done") EchoSuccess else if (gitPullStatus == "error") EchoError else EchoTextSecondary
            Text(gitPullOutput, style = MaterialTheme.typography.bodySmall, color = statusColor, maxLines = 3)
        }

        OutlinedButton(
            onClick = { PiConnectionManager.resetP2p() },
            modifier = Modifier.fillMaxWidth().height(48.dp)
                .semantics { contentDescription = "Reset WiFi-Direct P2P connections" },
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = EchoTertiary)
        ) {
            Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Reset WiFi-Direct / P2P", style = MaterialTheme.typography.labelLarge)
        }

        // Bottom spacer for scroll
        Spacer(Modifier.height(32.dp))
    }

    if (showForgetDlg) {
        AlertDialog(
            onDismissRequest = { showForgetDlg = false },
            icon = { Icon(Icons.Filled.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
            title = { Text("Forget Device?") },
            text = { Text("This will disconnect and unpair this device. The glasses will become available for any other device running the app to connect.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        PiConnectionManager.forgetDevice()
                        showForgetDlg = false
                        onForgetDevice()
                    },
                    modifier = Modifier.semantics { contentDescription = "Confirm forget device" }
                ) { Text("Forget", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showForgetDlg = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary
    )
}

@Composable
private fun SettingSlider(
    label: String, valueLabel: String, value: Float,
    range: ClosedFloatingPointRange<Float>,
    onFinished: (Float) -> Unit
) {
    var local by remember(value) { mutableStateOf(value) }
    Column {
        Text("$label: $valueLabel", fontSize = 14.sp,
            modifier = Modifier.semantics { contentDescription = "$label is $valueLabel" })
        Slider(
            value = local,
            onValueChange = { local = it },
            onValueChangeFinished = { onFinished(local) },
            valueRange = range,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "$label slider" }
        )
    }
}
