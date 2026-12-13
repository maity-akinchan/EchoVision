package com.platinumoon.echovision.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import kotlinx.coroutines.launch

private data class InferenceModeOption(
    val id: String,
    val displayName: String,
    val description: String,
    val isExperimental: Boolean = false
)

private val DEVICE_STATES = listOf(
    InferenceModeOption("mixed_inference", "Option 1: Mixed Inference", "Basic inference + OCR + RetinaFace on Edge. Optimized for low crashes."),
    InferenceModeOption("full_android_inference", "Option 2: Full Android Inference", "Edge streams high-res frames. Gemini handles inference. Audio TWS to edge."),
    InferenceModeOption("android_as_edge", "Option 3: Android as Edge", "Advanced ML Kit + Android local models. Edge streams high-res frames.", isExperimental = true)
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onNavigateToAdvanced: () -> Unit, onForgetDevice: () -> Unit = {}) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { PreferencesManager.getInstance(context) }

    // Inference mode
    val inferenceMode by prefs.inferenceMode.collectAsState(initial = "mixed_inference")
    
    val script by prefs.ocrScript.collectAsState(initial = "auto")
    val scanOcr by prefs.docScannerAutoOcr.collectAsState(initial = true)
    // Option 1 Specific Settings
    val inferenceDelayPref by prefs.inferenceDelay.collectAsState(initial = 0.05f)
    val autoOcrEnabled by prefs.autoOcrEnabled.collectAsState(initial = true)
    val reinforcementEnabled by prefs.reinforcementEngineEnabled.collectAsState(initial = false)

    // Option 2 Gemini Dialog
    var showGeminiKeyDialog by remember { mutableStateOf(false) }
    var tempGeminiKey by remember { mutableStateOf("") }
    


    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp).padding(top = 20.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        // ── Header ──────────────────────────────────────────────────────────
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Settings page" },
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Brush.linearGradient(listOf(EchoTextMuted, EchoPrimary))),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Filled.Settings, contentDescription = null, tint = Color.White, modifier = Modifier.size(22.dp))
                }
                Spacer(Modifier.width(12.dp))
                Text("Settings", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            }
            
            FilledTonalButton(
                onClick = onNavigateToAdvanced,
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(Icons.Filled.Build, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Advanced")
            }
        }

        // ── Device Running States ──────────────────────────────────────────
        SectionLabel("Device Running State")
        
        DEVICE_STATES.forEach { mode ->
            val isSelected = inferenceMode == mode.id
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(
                        width = if (isSelected) 2.dp else 1.dp,
                        color = if (isSelected) EchoPrimary else MaterialTheme.colorScheme.outlineVariant,
                        shape = RoundedCornerShape(12.dp)
                    )
                    .clip(RoundedCornerShape(12.dp))
                    .clickable {
                        scope.launch { prefs.set(PreferenceKeys.INFERENCE_MODE, mode.id) }
                        when (mode.id) {
                            "mixed_inference" -> {
                                PiConnectionManager.setLiveStreamMode(false, mode.id) // Only on demand via LiveStreamScreen
                                PiConnectionManager.sendCommand("""{"action":"update_settings","data":{"inference_running":true}}""")
                            }
                            "full_android_inference" -> {
                                PiConnectionManager.setLiveStreamMode(true, mode.id) // Always stream for Gemini
                                val currentKey = prefs.getGeminiApiKey()
                                if (currentKey.isNullOrBlank()) {
                                    showGeminiKeyDialog = true
                                }
                            }
                            "android_as_edge" -> {
                                PiConnectionManager.setLiveStreamMode(true, mode.id) // Always stream for local ML Kit
                            }
                        }
                    },
                colors = CardDefaults.cardColors(
                    containerColor = if (isSelected) EchoPrimary.copy(alpha = 0.1f) else MaterialTheme.colorScheme.surface
                )
            ) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = isSelected, onClick = null)
                        Spacer(Modifier.width(8.dp))
                        Text(mode.displayName, fontWeight = FontWeight.SemiBold)
                        if (mode.isExperimental) {
                            Spacer(Modifier.width(8.dp))
                            Surface(color = EchoWarning.copy(alpha = 0.2f), shape = RoundedCornerShape(4.dp)) {
                                Text("Experimental", style = MaterialTheme.typography.labelSmall, color = EchoWarning, modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp))
                            }
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(mode.description, style = MaterialTheme.typography.bodySmall, color = EchoTextMuted, modifier = Modifier.padding(start = 32.dp))
                }
            }
        }

        // ── Option 1 Settings (Only visible if Option 1 is selected) ────────
        Text("Text recognition", style = MaterialTheme.typography.titleMedium)
        listOf("auto" to "Automatic", "latin" to "Latin", "devanagari" to "Devanagari").forEach { (id, label) ->
            Row(Modifier.fillMaxWidth().clickable {
                scope.launch { prefs.set(PreferenceKeys.OCR_SCRIPT, id) }
            }, verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = script == id, onClick = {
                    scope.launch { prefs.set(PreferenceKeys.OCR_SCRIPT, id) }
                })
                Text(label)
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Read scanned documents", Modifier.weight(1f))
            Switch(checked = scanOcr, onCheckedChange = { enabled ->
                scope.launch { prefs.set(PreferenceKeys.DOC_SCANNER_AUTO_OCR, enabled) }
            })
        }

        if (inferenceMode == "mixed_inference") {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text("Option 1 Tuning", fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
                    
                    SettingSlider("Inference Delay", String.format("%.2fs", inferenceDelayPref), inferenceDelayPref, 0.05f..2.0f,
                        onFinished = {
                            scope.launch { prefs.set(PreferenceKeys.INFERENCE_DELAY, it) }
                            PiConnectionManager.sendCommand("""{"action":"update_settings","data":{"inference_delay":$it}}""")
                        }
                    )
                    
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Auto OCR")
                            Text("Auto-detect text on Pi frames", style = MaterialTheme.typography.labelSmall, color = EchoTextMuted)
                        }
                        Switch(
                            checked = autoOcrEnabled,
                            onCheckedChange = {
                                scope.launch { prefs.set(PreferenceKeys.AUTO_OCR_ENABLED, it) }
                                PiConnectionManager.sendCommand("""{"action":"update_settings","data":{"auto_ocr_enabled":$it}}""")
                            }
                        )
                    }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Face Recognition Auto-Tune")
                            Text("Adjust thresholds dynamically", style = MaterialTheme.typography.labelSmall, color = EchoTextMuted)
                        }
                        Switch(
                            checked = reinforcementEnabled,
                            onCheckedChange = { enabled ->
                                scope.launch { prefs.set(PreferenceKeys.REINFORCEMENT_ENGINE_ENABLED, enabled) }
                                PiConnectionManager.setReinforcementEngineEnabled(enabled)
                            }
                        )
                    }
                }
            }
        }


    }

    if (showGeminiKeyDialog) {
        AlertDialog(
            onDismissRequest = { showGeminiKeyDialog = false },
            title = { Text("Gemini API Key Required") },
            text = {
                Column {
                    Text("Option 2 runs inference via the Gemini Cloud API. Please enter your personal API Key.")
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = tempGeminiKey,
                        onValueChange = { tempGeminiKey = it },
                        label = { Text("API Key") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    prefs.saveGeminiApiKey(tempGeminiKey)
                    showGeminiKeyDialog = false
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { showGeminiKeyDialog = false }) { Text("Cancel") }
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
