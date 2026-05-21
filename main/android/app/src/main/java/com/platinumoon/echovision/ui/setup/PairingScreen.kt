package com.platinumoon.echovision.ui.setup

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.animation.core.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap

import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatWriter
import com.platinumoon.echovision.connection.pi.PiConnectionManager
import com.platinumoon.echovision.data.prefs.PreferencesManager
import com.platinumoon.echovision.ui.theme.Purple40
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.security.SecureRandom

private val AccentPurple = com.platinumoon.echovision.ui.theme.EchoPrimary
private val BgDark       = com.platinumoon.echovision.ui.theme.EchoBgDark
private val TextSub      = com.platinumoon.echovision.ui.theme.EchoTextSecondary

/**
 * PairingScreen — shown on first launch and when the user taps "Forget & Re-Pair".
 *
 * Flow:
 *   1. Android generates a random 32-byte HMAC secret.
 *   2. A QR code is rendered on screen containing:
 *        {"s": "<hex_secret>", "id": "<device_android_id>", "v": "1.0.0"}
 *   3. The user holds the phone up to the Pi camera.
 *   4. The Pi scans it (qr_pairing.py), saves the secret, and blinks green.
 *   5. User taps "I've scanned it" — secret is saved locally and BLE connect begins.
 *
 * onPaired() is called once the user confirms the Pi has scanned the QR.
 */
@Composable
fun PairingScreen(onPaired: () -> Unit) {
    val context = LocalContext.current
    val scope   = rememberCoroutineScope()
    val prefs   = remember { PreferencesManager.getInstance(context) }
    val connStatus by PiConnectionManager.connectionStatus.collectAsState()

    // Generate a fresh secret each time this screen is shown
    val secret  = remember { generateSecret() }
    val deviceId = remember { android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ANDROID_ID) ?: "android" }
    var qrBitmap by remember { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(secret, deviceId) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            qrBitmap = buildQrBitmap(secret, deviceId)
        }
    }

    var confirmed  by remember { mutableStateOf(false) }
    var saving     by remember { mutableStateOf(false) }

    // Pulsing animation for the QR border
    val pulse = rememberInfiniteTransition(label = "qr_pulse")
    val pulseAlpha by pulse.animateFloat(
        initialValue = 0.4f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(900, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "alpha"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BgDark)
            .padding(horizontal = 28.dp, vertical = 48.dp)
            .semantics { contentDescription = "Pairing screen" },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        Text(
            "Pair EchoVision",
            fontSize = 26.sp,
            color = androidx.compose.ui.graphics.Color.Magenta,
            modifier = Modifier.semantics { contentDescription = "Pair EchoVision heading" }
        )

        Text(
            "Hold your phone so the Pi camera can see this QR code.\n\nThe Pi's LED will blink green when paired successfully.",
            style = MaterialTheme.typography.bodyMedium,
            color = TextSub,
            textAlign = TextAlign.Center
        )

        Card(
            colors = CardDefaults.cardColors(
                containerColor = when {
                    connStatus.contains("Connected") -> com.platinumoon.echovision.ui.theme.EchoSuccess.copy(alpha = 0.15f)
                    connStatus.contains("Scanning") || connStatus.contains("Connecting") -> AccentPurple.copy(alpha = 0.15f)
                    else -> MaterialTheme.colorScheme.surfaceVariant
                }
            ),
            shape = RoundedCornerShape(12.dp)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(androidx.compose.foundation.shape.CircleShape)
                        .background(
                            when {
                                connStatus.contains("Connected") -> com.platinumoon.echovision.ui.theme.EchoSuccess
                                connStatus.contains("Scanning") || connStatus.contains("Connecting") -> AccentPurple
                                else -> androidx.compose.ui.graphics.Color.Gray
                            }
                        )
                )
                Text(
                    text = "Status: $connStatus",
                    style = MaterialTheme.typography.labelMedium,
                    color = when {
                        connStatus.contains("Connected") -> com.platinumoon.echovision.ui.theme.EchoSuccess
                        connStatus.contains("Scanning") || connStatus.contains("Connecting") -> AccentPurple
                        else -> TextSub
                    }
                )
            }
        }

        // QR code display
            if (qrBitmap != null) {
                Box(
                    modifier = Modifier
                        .size(260.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .padding(6.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(androidx.compose.ui.graphics.Color.White)
                        .semantics { contentDescription = "QR code for pairing" },
                    contentAlignment = Alignment.Center
                ) {
                Image(
                    bitmap = qrBitmap!!.asImageBitmap(),
                    contentDescription = "Pairing QR code",
                    modifier = Modifier.fillMaxSize().padding(8.dp)
                )
            }
        } else {
            Box(
                modifier = Modifier.size(260.dp).background(androidx.compose.ui.graphics.Color.DarkGray, RoundedCornerShape(16.dp)),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(color = androidx.compose.ui.graphics.Color.Red)
            }
        }

        Text(
            "Alternatively, SSH into your Pi and run:\n  python qr_pairing.py --reset",
            style = MaterialTheme.typography.labelSmall,
            color = TextSub.copy(alpha = 0.7f),
            textAlign = TextAlign.Center
        )

        Spacer(Modifier.weight(1f))

        if (!confirmed) {
            Button(
                onClick = {
                    saving = true
                    scope.launch {
                        prefs.saveSecret(secret, deviceId)
                        confirmed = true
                        saving = false
                        PiConnectionManager.connect()
                        onPaired()
                    }
                },
                enabled = !saving,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .semantics { contentDescription = "Confirm Pi has scanned QR code" },
                colors = ButtonDefaults.buttonColors(containerColor = Purple40)
            ) {
                if (saving) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        color = androidx.compose.ui.graphics.Color.White,
                        strokeWidth = 2.dp
                    )
                } else {
                    Icon(Icons.Filled.CheckCircle, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Pi scanned it — Connect!")
                }
            }

            TextButton(
                onClick = {
                    // Regenerating: just navigate back to rebuild (secret is re-generated in remember)
                    // In practice the user can tap back; here we trigger a parent recompose signal
                },
                modifier = Modifier.semantics { contentDescription = "Generate a new QR code" }
            ) {
                Icon(Icons.Filled.Refresh, contentDescription = null, tint = TextSub)
                Spacer(Modifier.width(4.dp))
                Text("Generate new QR", color = TextSub)
            }
        } else {
            Text(
                "✓ Saved — connecting to Pi…",
                color = com.platinumoon.echovision.ui.theme.EchoSuccess,
                style = MaterialTheme.typography.bodyLarge
            )
        }
    }
}

// ── Helpers ───────────────────────────────────────────────────────────────────

fun generateSecret(): String {
    val bytes = ByteArray(32)
    SecureRandom().nextBytes(bytes)
    return bytes.joinToString("") { "%02x".format(it) }
}

fun buildQrBitmap(secret: String, deviceId: String): Bitmap? {
    return try {
        val payload = JSONObject().apply {
            put("s",  secret)
            put("id", deviceId)
            put("v",  "1.0.0")
        }.toString()

        val hints = mapOf(EncodeHintType.MARGIN to 1)
        val matrix = MultiFormatWriter().encode(
            payload, BarcodeFormat.QR_CODE, 512, 512, hints
        )
        val width = matrix.width
        val height = matrix.height
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            val offset = y * width
            for (x in 0 until width) {
                pixels[offset + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
            }
        }
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.setPixels(pixels, 0, width, 0, 0, width, height)
        bmp
    } catch (e: Exception) {
        null
    }
}
