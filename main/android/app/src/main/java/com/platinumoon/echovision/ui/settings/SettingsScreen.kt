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
import androidx.compose.ui.graphics.vector.ImageVector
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
import java.util.Locale

private val LANGUAGES = listOf(
    "en" to "English",
    "hi" to "हिन्दी (Hindi)",
)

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
    ModelOption("mobilenet_v3_large", "MobileNetV3 (Light)"),
)

private data class InferenceModeOption(
    val id: String,
    val displayName: String,
    val description: String
)

private val INFERENCE_MODES = listOf(
    InferenceModeOption("edge", "Complete Edge", "Pi does all inference. Lowest latency."),
    InferenceModeOption("mixed_smart", "Mixed (Smart)", "Pi detects + RE auto-tunes face params."),
    InferenceModeOption("mixed_fixed", "Mixed (Fixed)", "Pi detects + fixed face thresholds."),
    InferenceModeOption("android", "Complete Android", "On-device YOLO + face. No Pi needed."),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onForgetDevice: () -> Unit = {}) {
    val context = LocalContext.current
    val scope   = rememberCoroutineScope()
    val prefs   = remember { PreferencesManager.getInstance(context) }

    // ── Observe preferences ────────────────────────────────────────────────
    val language     by prefs.language.collectAsState(initial = "en")
    val ttsRate      by prefs.ttsRate.collectAsState(initial = 1.0f)
    val ttsPitch     by prefs.ttsPitch.collectAsState(initial = 1.0f)
    val syncCharging by prefs.syncOnCharging.collectAsState(initial = true)
    // BUG 3 FIX: Load volume and inferenceDelay from DataStore (not local state)
    val volumePref        by prefs.volume.collectAsState(initial = 50)
    val inferenceDelayPref by prefs.inferenceDelay.collectAsState(initial = 0.05f)
    val edgeEnabled       by prefs.edgeInferenceEnabled.collectAsState(initial = true)
    // Feature 1: Model selection
    val inferenceModel    by prefs.inferenceModel.collectAsState(initial = "yolo11n_float16")
    // Feature 3: Gemini settings
    val geminiNld         by prefs.geminiNldEnabled.collectAsState(initial = false)
    val geminiImage       by prefs.geminiImageEnabled.collectAsState(initial = false)
    // Feature 4: Local LLM
    val localLlmEnabled   by prefs.localLlmEnabled.collectAsState(initial = true)
    val llmAvailable      by com.platinumoon.echovision.ml.LocalLlmProcessor.isAvailable.collectAsState()
    
    // Extensive Logging
    val verboseLogging    by prefs.verboseLogging.collectAsState(initial = false)
    // Reinforcement Engine
    val reinforcementEnabled by prefs.reinforcementEngineEnabled.collectAsState(initial = false)
    val reStatus          by PiConnectionManager.reinforcementStatus.collectAsState()

    // Standalone mode (from Pi connection)
    val standaloneMode    by PiConnectionManager.standaloneMode.collectAsState()
    // Inference mode
    val inferenceMode     by prefs.inferenceMode.collectAsState(initial = "mixed_smart")
    // TWS Audio
    val twsAudioEnabled   by prefs.twsAudioEnabled.collectAsState(initial = false)

    // ── Local UI state ─────────────────────────────────────────────────────
    var showForgetDlg   by remember { mutableStateOf(false) }
    var langExpanded    by remember { mutableStateOf(false) }
    var modelExpanded   by remember { mutableStateOf(false) }
    var modeExpanded    by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp).padding(top = 20.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        // ── Header ──────────────────────────────────────────────────────────
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.semantics { contentDescription = "Settings page" }
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(
                        Brush.linearGradient(listOf(EchoTextMuted, EchoPrimary))
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Filled.Settings,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(22.dp)
                )
            }
            Spacer(Modifier.width(12.dp))
            Text(
                "Settings",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground
            )
        }

        // ── Edge inference ─────────────────────────────────────────────────
        SectionLabel("Edge Device")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Edge Inference", modifier = Modifier.semantics { contentDescription = "Toggle native edge inference on Pi" })
            Switch(
                checked = edgeEnabled,
                onCheckedChange = {
                    scope.launch { prefs.set(PreferenceKeys.EDGE_INFERENCE_ENABLED, it) }
                    PiConnectionManager.sendCommand("""{"action":"update_settings","data":{"inference_running":$it}}""")
                },
                modifier = Modifier.semantics { contentDescription = if (edgeEnabled) "Edge inference enabled" else "Edge inference disabled" }
            )
        }

        // ── Inference Mode ─────────────────────────────────────────────────\r\n        ExposedDropdownMenuBox(\r\n            expanded = modeExpanded,\r\n            onExpandedChange = { modeExpanded = it },\r\n            modifier = Modifier.semantics { contentDescription = \"Inference mode selector\" }\r\n        ) {\r\n            OutlinedTextField(\r\n                value = INFERENCE_MODES.firstOrNull { it.id == inferenceMode }?.displayName ?: \"Mixed (Smart)\",\r\n                onValueChange = {},\r\n                readOnly = true,\r\n                label = { Text(\"Inference Mode\") },\r\n                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(modeExpanded) },\r\n                modifier = Modifier.menuAnchor().fillMaxWidth(),\r\n                shape = RoundedCornerShape(14.dp)\r\n            )\r\n            ExposedDropdownMenu(expanded = modeExpanded, onDismissRequest = { modeExpanded = false }) {\r\n                INFERENCE_MODES.forEach { mode ->\r\n                    DropdownMenuItem(\r\n                        text = {\r\n                            Column {\r\n                                Text(mode.displayName, fontWeight = FontWeight.Medium)\r\n                                Text(mode.description, style = MaterialTheme.typography.bodySmall, color = EchoTextMuted)\r\n                            }\r\n                        },\r\n                        onClick = {\r\n                            scope.launch { prefs.set(PreferenceKeys.INFERENCE_MODE, mode.id) }\r\n                            modeExpanded = false\r\n                            when (mode.id) {\r\n                                \"edge\" -> {\r\n                                    PiConnectionManager.sendCommand(\"\"\"{\"action\":\"update_settings\",\"data\":{\"inference_running\":true}}\"\"\")\r\n                                    PiConnectionManager.setReinforcementEngineEnabled(false)\r\n                                }\r\n                                \"mixed_smart\" -> {\r\n                                    PiConnectionManager.sendCommand(\"\"\"{\"action\":\"update_settings\",\"data\":{\"inference_running\":true}}\"\"\")\r\n                                    PiConnectionManager.setReinforcementEngineEnabled(true)\r\n                                }\r\n                                \"mixed_fixed\" -> {\r\n                                    PiConnectionManager.sendCommand(\"\"\"{\"action\":\"update_settings\",\"data\":{\"inference_running\":true}}\"\"\")\r\n                                    PiConnectionManager.setReinforcementEngineEnabled(false)\r\n                                }\r\n                                \"android\" -> {\r\n                                    PiConnectionManager.sendCommand(\"\"\"{\"action\":\"update_settings\",\"data\":{\"inference_running\":false}}\"\"\")\r\n                                    PiConnectionManager.setReinforcementEngineEnabled(false)\r\n                                }\r\n                            }\r\n                        },\r\n                        leadingIcon = {\r\n                            if (mode.id == inferenceMode) {\r\n                                Icon(Icons.Filled.Check, contentDescription = null, tint = EchoPrimary)\r\n                            }\r\n                        }\r\n                    )\r\n                }\r\n            }\r\n        }\r\n\r\n        // BUG 3 FIX: Volume slider loads from DataStore and persists on change
        SettingSlider("Pi Audio Volume", "${volumePref}%", volumePref.toFloat(), 0f..100f,
            onFinished = {
                val vol = it.toInt()
                scope.launch { prefs.set(PreferenceKeys.VOLUME, vol) }
                PiConnectionManager.sendCommand("""{"action":"update_settings","data":{"volume":$vol}}""")
            }
        )

        // BUG 3 FIX: Inference delay slider loads from DataStore and persists on change
        SettingSlider("Inference Delay", String.format("%.2fs", inferenceDelayPref), inferenceDelayPref, 0.01f..2.0f,
            onFinished = {
                scope.launch { prefs.set(PreferenceKeys.INFERENCE_DELAY, it) }
                PiConnectionManager.sendCommand("""{"action":"update_settings","data":{"inference_delay":$it}}""")
            }
        )

        HorizontalDivider()        // ── Remote Management ──────────────────────────────────────────────\r\n        SectionLabel(\"Remote Management\")\r\n\r\n        val gitPullStatus by PiConnectionManager.gitPullStatus.collectAsState()\r\n        val gitPullOutput by PiConnectionManager.gitPullOutput.collectAsState()\r\n        val connectionStatus by PiConnectionManager.connectionStatus.collectAsState()\r\n\r\n        OutlinedButton(\r\n            onClick = { PiConnectionManager.requestGitPullRestart() },\r\n            enabled = connectionStatus == \"Connected\" && gitPullStatus != \"pulling\",\r\n            modifier = Modifier.fillMaxWidth().height(48.dp)\r\n                .semantics { contentDescription = \"Pull latest code from git and restart Pi services\" },\r\n            shape = RoundedCornerShape(14.dp),\r\n            colors = ButtonDefaults.outlinedButtonColors(contentColor = EchoSecondary)\r\n        ) {\r\n            if (gitPullStatus == \"pulling\") {\r\n                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = EchoSecondary)\r\n                Spacer(Modifier.width(8.dp))\r\n                Text(\"Pulling latest code\\u2026\", style = MaterialTheme.typography.labelLarge)\r\n            } else {\r\n                Icon(Icons.Filled.Sync, contentDescription = null, modifier = Modifier.size(18.dp))\r\n                Spacer(Modifier.width(8.dp))\r\n                Text(\"Git Pull & Restart Services\", style = MaterialTheme.typography.labelLarge)\r\n            }\r\n        }\r\n        if (gitPullOutput.isNotBlank()) {\r\n            val statusColor = if (gitPullStatus == \"done\") EchoSuccess else if (gitPullStatus == \"error\") EchoError else EchoTextSecondary\r\n            Text(gitPullOutput, style = MaterialTheme.typography.bodySmall, color = statusColor, maxLines = 3)\r\n        }\r\n\r\n        OutlinedButton(\r\n            onClick = { PiConnectionManager.resetP2p() },\r\n            modifier = Modifier.fillMaxWidth().height(48.dp)\r\n                .semantics { contentDescription = \"Reset WiFi-Direct P2P connections\" },\r\n            shape = RoundedCornerShape(14.dp),\r\n            colors = ButtonDefaults.outlinedButtonColors(contentColor = EchoTertiary)\r\n        ) {\r\n            Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))\r\n            Spacer(Modifier.width(8.dp))\r\n            Text(\"Reset WiFi-Direct / P2P\", style = MaterialTheme.typography.labelLarge)\r\n        }\r\n\r\n        HorizontalDivider()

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
                label = { Text("Active Model") },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(modelExpanded) },
                modifier = Modifier.fillMaxWidth().menuAnchor()
            )
            ExposedDropdownMenu(expanded = modelExpanded, onDismissRequest = { modelExpanded = false }) {
                MODEL_OPTIONS.forEach { option ->
                    val enabled = !option.requiresAndroid || !standaloneMode
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(option.displayName)
                                if (option.requiresAndroid) {
                                    Text(
                                        "Requires Android connection",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (standaloneMode) MaterialTheme.colorScheme.error else Color(0xFFFFC107)
                                    )
                                }
                            }
                        },
                        onClick = {
                            if (enabled) {
                                modelExpanded = false
                                scope.launch { prefs.set(PreferenceKeys.INFERENCE_MODEL, option.id) }
                                PiConnectionManager.sendCommand("""{"action":"update_settings","data":{"inference_model":"${option.id}"}}""")
                            }
                        },
                        enabled = enabled,
                        modifier = Modifier.semantics { contentDescription = "Select ${option.displayName}" }
                    )
                }
            }
        }

        HorizontalDivider()

        // ── Language ───────────────────────────────────────────────────────
        SectionLabel("Language & TTS")
        ExposedDropdownMenuBox(
            expanded = langExpanded,
            onExpandedChange = { langExpanded = it },
            modifier = Modifier.semantics { contentDescription = "Language selector" }
        ) {
            OutlinedTextField(
                value = LANGUAGES.firstOrNull { it.first == language }?.second ?: "English",
                onValueChange = {},
                readOnly = true,
                label = { Text("Language") },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(langExpanded) },
                modifier = Modifier.fillMaxWidth().menuAnchor()
            )
            ExposedDropdownMenu(expanded = langExpanded, onDismissRequest = { langExpanded = false }) {
                LANGUAGES.forEach { (code, name) ->
                    DropdownMenuItem(
                        text = { Text(name) },
                        onClick = {
                            langExpanded = false
                            scope.launch { prefs.set(PreferenceKeys.LANGUAGE, code) }
                            PiConnectionManager.setLanguage(Locale(code))
                        },
                        modifier = Modifier.semantics { contentDescription = "Select $name" }
                    )
                }
            }
        }

        SettingSlider("TTS Speech Rate", String.format("%.1fx", ttsRate), ttsRate, 0.5f..2.0f,
            onFinished = {
                scope.launch { prefs.set(PreferenceKeys.TTS_SPEECH_RATE, it) }
                PiConnectionManager.faceEngine?.setSpeechRate(it)
            }
        )

        SettingSlider("TTS Pitch", String.format("%.1fx", ttsPitch), ttsPitch, 0.5f..2.0f,
            onFinished = {
                scope.launch { prefs.set(PreferenceKeys.TTS_PITCH, it) }
                PiConnectionManager.faceEngine?.setPitch(it)
            }
        )

        HorizontalDivider()

        // ── Feature 3: Connected Intelligence ─────────────────────────────
        SectionLabel("Connected Intelligence")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Natural Language Descriptions", modifier = Modifier.semantics { contentDescription = "Toggle Gemini natural language descriptions" })
                Text("Uses Gemini when online", style = MaterialTheme.typography.labelSmall, color = EchoTextMuted)
            }
            Switch(
                checked = geminiNld,
                onCheckedChange = { scope.launch { prefs.set(PreferenceKeys.GEMINI_NLD_ENABLED, it) } },
                modifier = Modifier.semantics { contentDescription = if (geminiNld) "NLD enabled" else "NLD disabled" }
            )
        }

        if (geminiNld) {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Include Camera Image", modifier = Modifier.semantics { contentDescription = "Toggle camera image inclusion in Gemini requests" })
                    Text("Higher accuracy, uses more data", style = MaterialTheme.typography.labelSmall, color = EchoTextMuted)
                }
                Switch(
                    checked = geminiImage,
                    onCheckedChange = { scope.launch { prefs.set(PreferenceKeys.GEMINI_IMAGE_ENABLED, it) } },
                    modifier = Modifier.semantics { contentDescription = if (geminiImage) "Image included" else "Image not included" }
                )
            }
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

        // ── OCR & Document Scanner ────────────────────────────────────────
        SectionLabel("OCR & Document Scanner")

        val autoOcrEnabled by prefs.autoOcrEnabled.collectAsState(initial = true)
        val ocrScript by prefs.ocrScript.collectAsState(initial = "latin")
        val ocrScanInterval by prefs.ocrScanInterval.collectAsState(initial = 5)
        val docAutoOcr by prefs.docScannerAutoOcr.collectAsState(initial = true)
        var scriptExpanded by remember { mutableStateOf(false) }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Auto OCR", modifier = Modifier.semantics { contentDescription = "Toggle automatic text detection from Pi camera" })
                Text("Auto-detect and read text in the environment", style = MaterialTheme.typography.labelSmall, color = EchoTextMuted)
            }
            Switch(
                checked = autoOcrEnabled,
                onCheckedChange = {
                    scope.launch { prefs.set(PreferenceKeys.AUTO_OCR_ENABLED, it) }
                    PiConnectionManager.sendCommand("""{"action":"update_settings","data":{"auto_ocr_enabled":$it}}""")
                },
                modifier = Modifier.semantics { contentDescription = if (autoOcrEnabled) "Auto OCR enabled" else "Auto OCR disabled" }
            )
        }

        if (autoOcrEnabled) {
            SettingSlider("OCR Scan Frequency", "Every ${ocrScanInterval}th frame", ocrScanInterval.toFloat(), 3f..15f,
                onFinished = {
                    val v = it.toInt()
                    scope.launch { prefs.set(PreferenceKeys.OCR_SCAN_INTERVAL, v) }
                    PiConnectionManager.sendCommand("""{"action":"update_settings","data":{"ocr_scan_interval":$v}}""")
                }
            )
        }

        // Script selection dropdown
        ExposedDropdownMenuBox(
            expanded = scriptExpanded,
            onExpandedChange = { scriptExpanded = it },
            modifier = Modifier.semantics { contentDescription = "OCR script selector" }
        ) {
            val scriptNames = mapOf("latin" to "Latin (English)", "devanagari" to "Devanagari (Hindi)", "auto" to "Auto-detect")
            OutlinedTextField(
                value = scriptNames[ocrScript] ?: "Latin (English)",
                onValueChange = {},
                readOnly = true,
                label = { Text("OCR Script") },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(scriptExpanded) },
                modifier = Modifier.fillMaxWidth().menuAnchor()
            )
            ExposedDropdownMenu(expanded = scriptExpanded, onDismissRequest = { scriptExpanded = false }) {
                scriptNames.forEach { (key, name) ->
                    DropdownMenuItem(
                        text = { Text(name) },
                        onClick = {
                            scriptExpanded = false
                            scope.launch { prefs.set(PreferenceKeys.OCR_SCRIPT, key) }
                            // Update OcrProcessor live
                            com.platinumoon.echovision.ml.OcrProcessor.setScript(
                                when (key) {
                                    "devanagari" -> com.platinumoon.echovision.ml.OcrProcessor.Script.DEVANAGARI
                                    "auto" -> com.platinumoon.echovision.ml.OcrProcessor.Script.AUTO
                                    else -> com.platinumoon.echovision.ml.OcrProcessor.Script.LATIN
                                }
                            )
                        },
                        modifier = Modifier.semantics { contentDescription = "Select $name" }
                    )
                }
            }
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Auto-OCR Scanned Documents", modifier = Modifier.semantics { contentDescription = "Toggle automatic OCR on scanned document pages" })
                Text("Extract text when scanning documents", style = MaterialTheme.typography.labelSmall, color = EchoTextMuted)
            }
            Switch(
                checked = docAutoOcr,
                onCheckedChange = {
                    scope.launch { prefs.set(PreferenceKeys.DOC_SCANNER_AUTO_OCR, it) }
                    com.platinumoon.echovision.ml.DocumentScannerManager.autoOcrEnabled = it
                },
                modifier = Modifier.semantics { contentDescription = if (docAutoOcr) "Doc scanner OCR enabled" else "Doc scanner OCR disabled" }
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

        // ── Device pairing ─────────────────────────────────────────────────
        SectionLabel("Device")
        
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
        
        Spacer(Modifier.height(8.dp))
        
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

        // ── Detection Tuning (Reinforcement Engine) ──────────────────────
        SectionLabel("Detection Tuning")
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "Auto-Tune Face Recognition",
                    modifier = Modifier.semantics { contentDescription = "Toggle adaptive face recognition tuning" }
                )
                Text(
                    "Adjusts thresholds for faces too close or too far",
                    style = MaterialTheme.typography.labelSmall,
                    color = EchoTextMuted
                )
            }
            Switch(
                checked = reinforcementEnabled,
                onCheckedChange = { enabled ->
                    scope.launch { prefs.set(PreferenceKeys.REINFORCEMENT_ENGINE_ENABLED, enabled) }
                    PiConnectionManager.setReinforcementEngineEnabled(enabled)
                },
                modifier = Modifier.semantics {
                    contentDescription = if (reinforcementEnabled)
                        "Auto-tune enabled" else "Auto-tune disabled"
                }
            )
        }

        if (reinforcementEnabled) {
            // Live parameter status card
            androidx.compose.material3.Card(
                modifier = Modifier.fillMaxWidth(),
                colors = androidx.compose.material3.CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant
                )
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        "Tuner Status",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        "Similarity: ${"%,.2f".format(reStatus.similarityThreshold)}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "Min face: ${reStatus.minFaceSize}px  |  Crop pad: ${"%,.2f".format(reStatus.cropPaddingFactor)}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "Pi delay: ${"%,.2f".format(reStatus.piInferenceDelay)}s  |  Pi conf: ${"%,.2f".format(reStatus.piConfidenceThreshold)}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    HorizontalDivider(Modifier.padding(vertical = 4.dp))
                    Text(
                        reStatus.lastAdjustmentReason,
                        style = MaterialTheme.typography.labelSmall,
                        color = EchoTextMuted
                    )
                }
            }
            OutlinedButton(
                onClick = {
                    PiConnectionManager.setReinforcementEngineEnabled(false)
                    PiConnectionManager.setReinforcementEngineEnabled(true)
                },
                modifier = Modifier.fillMaxWidth()
                    .semantics { contentDescription = "Reset auto-tune parameters to defaults" }
            ) {
                Icon(Icons.Filled.Refresh, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Reset to Defaults")
            }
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

        // Bottom spacer for scroll
        Spacer(Modifier.height(24.dp))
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
