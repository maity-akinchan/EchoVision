package com.platinumoon.echovision.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.platinumoon.echovision.connection.pi.PiConnectionManager
import com.platinumoon.echovision.data.prefs.PreferenceKeys
import com.platinumoon.echovision.data.prefs.PreferencesManager
import kotlinx.coroutines.launch
import java.util.Locale

private val LANGUAGES = listOf(
    "en" to "English",
    "hi" to "हिन्दी (Hindi)",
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

    // ── Local UI state ─────────────────────────────────────────────────────
    var volume          by remember { mutableStateOf(50f) }
    var inferenceDelay  by remember { mutableStateOf(0.05f) }
    var edgeEnabled     by remember { mutableStateOf(true) }
    var showForgetDlg   by remember { mutableStateOf(false) }
    var langExpanded    by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp).padding(top = 42.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        Text("Settings", fontSize = 22.sp, color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.semantics { contentDescription = "Settings page" })

        // ── Edge inference ─────────────────────────────────────────────────
        SectionLabel("Edge Device")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Edge Inference", modifier = Modifier.semantics { contentDescription = "Toggle native edge inference on Pi" })
            Switch(
                checked = edgeEnabled,
                onCheckedChange = {
                    edgeEnabled = it
                    PiConnectionManager.sendCommand("""{"action":"update_settings","data":{"inference_running":$it}}""")
                },
                modifier = Modifier.semantics { contentDescription = if (edgeEnabled) "Edge inference enabled" else "Edge inference disabled" }
            )
        }

        SettingSlider("Pi Audio Volume", volume.toInt().toString() + "%", volume, 0f..100f,
            onFinished = {
                volume = it
                PiConnectionManager.sendCommand("""{"action":"update_settings","data":{"volume":${it.toInt()}}}""")
            }
        )

        SettingSlider("Inference Delay", String.format("%.2fs", inferenceDelay), inferenceDelay, 0.01f..2.0f,
            onFinished = {
                inferenceDelay = it
                PiConnectionManager.sendCommand("""{"action":"update_settings","data":{"inference_delay":$it}}""")
            }
        )

        Divider()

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

        Divider()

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

        Divider()

        // ── Device pairing ─────────────────────────────────────────────────
        SectionLabel("Device")
        OutlinedButton(
            onClick = { showForgetDlg = true },
            modifier = Modifier.fillMaxWidth().height(52.dp)
                .semantics { contentDescription = "Forget paired Pi device and start pairing process again" },
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
        ) {
            Icon(Icons.Filled.LinkOff, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text("Forget Device & Re-Pair")
        }
    }

    if (showForgetDlg) {
        AlertDialog(
            onDismissRequest = { showForgetDlg = false },
            icon = { Icon(Icons.Filled.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
            title = { Text("Forget Device?") },
            text = { Text("This will clear the pairing secret. You will need to scan the QR code on the Pi again to reconnect. The Pi LED will flash purple indicating pairing mode.") },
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
    Text(text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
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
