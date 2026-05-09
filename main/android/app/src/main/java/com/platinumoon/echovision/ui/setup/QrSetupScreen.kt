package com.platinumoon.echovision.ui.setup

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.platinumoon.echovision.data.prefs.PreferencesManager
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.Executors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QrSetupScreen(onPaired: () -> Unit) {
    val context       = LocalContext.current
    val lifecycle     = LocalLifecycleOwner.current
    val scope         = rememberCoroutineScope()
    val prefs         = remember { PreferencesManager.getInstance(context) }

    var hasCameraPermission by remember { mutableStateOf(false) }
    var scanning            by remember { mutableStateOf(false) }
    var statusMsg           by remember { mutableStateOf("") }
    var errorMsg            by remember { mutableStateOf("") }

    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> hasCameraPermission = granted; if (granted) scanning = true }

    Column(
        modifier = Modifier.fillMaxSize().background(Color(0xFF0D0D1A)).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Spacer(Modifier.height(24.dp))

        Icon(
            Icons.Filled.QrCodeScanner,
            contentDescription = "QR Scanner icon",
            tint = Color(0xFF7C4DFF),
            modifier = Modifier.size(72.dp)
        )

        Text(
            "Pair with EchoVision Pi",
            style = MaterialTheme.typography.headlineSmall,
            color = Color.White,
            textAlign = TextAlign.Center
        )

        Text(
            "On your Raspberry Pi, run:\n  python qr_pairing.py\n\nThen scan the QR code shown on the Pi's screen or visit the URL printed in the terminal.",
            style = MaterialTheme.typography.bodyMedium,
            color = Color(0xFFB0B0C0),
            textAlign = TextAlign.Center
        )

        if (scanning && hasCameraPermission) {
            // ── Camera preview ─────────────────────────────────────────────
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .background(Color.Black, RoundedCornerShape(12.dp))
                    .semantics { contentDescription = "Camera viewfinder for QR code scanning" }
            ) {
                val cameraProviderFuture = remember { ProcessCameraProvider.getInstance(context) }
                val executor             = remember { Executors.newSingleThreadExecutor() }
                val barcodeScanner       = remember { BarcodeScanning.getClient() }

                AndroidView(
                    factory = { ctx ->
                        val preview = PreviewView(ctx)
                        cameraProviderFuture.addListener({
                            val provider = cameraProviderFuture.get()
                            val previewUseCase = Preview.Builder().build().also {
                                it.setSurfaceProvider(preview.surfaceProvider)
                            }
                            val analysis = ImageAnalysis.Builder()
                                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                .build()
                            analysis.setAnalyzer(executor) { imageProxy ->
                                val mediaImage = imageProxy.image
                                if (mediaImage != null) {
                                    val img = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
                                    barcodeScanner.process(img)
                                        .addOnSuccessListener { barcodes ->
                                            barcodes.firstOrNull { it.format == Barcode.FORMAT_QR_CODE }
                                                ?.rawValue?.let { raw ->
                                                    try {
                                                        val json   = JSONObject(raw)
                                                        val secret = json.getString("s")
                                                        val devId  = json.getString("id")
                                                        scanning = false
                                                        statusMsg = "Pairing with $devId…"
                                                        scope.launch {
                                                            prefs.saveSecret(secret, devId)
                                                            statusMsg = "✓ Paired with $devId"
                                                            kotlinx.coroutines.delay(1_000)
                                                            onPaired()
                                                        }
                                                        provider.unbindAll()
                                                    } catch (e: Exception) {
                                                        errorMsg = "Invalid QR: ${e.message}"
                                                    }
                                                }
                                        }
                                        .addOnCompleteListener { imageProxy.close() }
                                } else imageProxy.close()
                            }
                            provider.bindToLifecycle(lifecycle, CameraSelector.DEFAULT_BACK_CAMERA, previewUseCase, analysis)
                        }, ContextCompat.getMainExecutor(ctx))
                        preview
                    },
                    modifier = Modifier.fillMaxSize()
                )

                // Scanning overlay
                Box(Modifier.align(Alignment.BottomCenter).padding(12.dp)) {
                    Card(colors = CardDefaults.cardColors(containerColor = Color(0xCC000000))) {
                        Text("Point at QR code", color = Color.White, modifier = Modifier.padding(8.dp))
                    }
                }
            }
        }

        if (statusMsg.isNotEmpty()) {
            Text(statusMsg, color = Color(0xFF7C4DFF), style = MaterialTheme.typography.bodyLarge)
        }
        if (errorMsg.isNotEmpty()) {
            Text(errorMsg, color = MaterialTheme.colorScheme.error)
        }

        if (!scanning) {
            Button(
                onClick = {
                    errorMsg = ""
                    if (hasCameraPermission) scanning = true
                    else cameraLauncher.launch(Manifest.permission.CAMERA)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .semantics { contentDescription = "Scan QR code to pair with Pi device" },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF7C4DFF))
            ) {
                Icon(Icons.Filled.QrCodeScanner, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Scan QR Code")
            }
        }
    }
}
