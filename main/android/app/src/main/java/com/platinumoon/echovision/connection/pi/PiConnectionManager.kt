package com.platinumoon.echovision.connection.pi

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import com.juul.kable.*
import com.platinumoon.echovision.MainActivity
import com.platinumoon.echovision.data.db.EchoVisionDatabase
import com.platinumoon.echovision.data.db.ErrorLog
import com.platinumoon.echovision.data.prefs.PreferencesManager
import com.platinumoon.echovision.ml.FaceRecognitionEngine
import com.platinumoon.echovision.ml.OcrProcessor
import com.platinumoon.echovision.p2p.P2pManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONObject
import java.util.Locale

private const val TAG = "PiConnectionManager"
private const val HEARTBEAT_TIMEOUT_MS = 12_000L
private const val RECONNECT_DELAYS_MS  = 3_000L

object PiConnectionManager {

    // ── BLE UUIDs ─────────────────────────────────────────────────────────────
    private val serviceUuid = java.util.UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb")
    private val txChar    = characteristicOf("0000ffe0-0000-1000-8000-00805f9b34fb", "0000ffe1-0000-1000-8000-00805f9b34fb")
    private val rxChar    = characteristicOf("0000ffe0-0000-1000-8000-00805f9b34fb", "0000ffe2-0000-1000-8000-00805f9b34fb")
    private val triggerChar = characteristicOf("0000ffe0-0000-1000-8000-00805f9b34fb", "0000ffe3-0000-1000-8000-00805f9b34fb")

    // ── State ─────────────────────────────────────────────────────────────────
    private var peripheral: Peripheral? = null
    private var p2pManager: P2pManager? = null
    var faceEngine: FaceRecognitionEngine? = null

    private var appContext: Context? = null
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _logs             = MutableStateFlow<List<String>>(emptyList())
    private val _connectionStatus = MutableStateFlow("Disconnected")
    private val _activeFeature    = MutableStateFlow("Edge Inference")
    private val _edgeVersion      = MutableStateFlow("–")
    private val _standaloneMode   = MutableStateFlow(false)
    private val _lastHeartbeatMs  = MutableStateFlow(0L)
    // BUG 2 FIX: Stream chunks for live stream frame reassembly
    private val _streamChunks     = MutableStateFlow<List<String>>(emptyList())

    val logs:             StateFlow<List<String>>  = _logs
    val connectionStatus: StateFlow<String>        = _connectionStatus
    val activeFeature:    StateFlow<String>        = _activeFeature
    val edgeVersion:      StateFlow<String>        = _edgeVersion
    val standaloneMode:   StateFlow<Boolean>       = _standaloneMode
    val lastHeartbeatMs:  StateFlow<Long>          = _lastHeartbeatMs
    val streamChunks:     StateFlow<List<String>>  = _streamChunks

    // ── Init ──────────────────────────────────────────────────────────────────
    fun init(context: Context) {
        appContext = context.applicationContext
        if (p2pManager == null) {
            p2pManager = P2pManager(context.applicationContext)
            faceEngine = FaceRecognitionEngine(context.applicationContext) { text ->
                sendTtsCommand(text)
            }
        }
        createNotificationChannel(context)
        // Initialize local LLM (no-op if model not present)
        com.platinumoon.echovision.ml.LocalLlmProcessor.init(context)
    }

    // ── Connect with exponential backoff ──────────────────────────────────────
    fun connect() {
        if (_connectionStatus.value == "Connected") return
        scope.launch {
            var attempt = 0
            var delay = RECONNECT_DELAYS_MS
            while (isActive) {
                attempt++
                _connectionStatus.value = if (attempt == 1) "Scanning…" else "Reconnecting… (#$attempt)"
                try {
                    val scanner = Scanner { filters = listOf(Filter.Service(serviceUuid)) }
                    val advert  = withTimeoutOrNull(8_000) { scanner.advertisements.first() }

                    if (advert == null) {
                        _connectionStatus.value = "Pi not found"
                        delay(delay)
                        delay = minOf(delay * 2, 30_000)
                        continue
                    }

                    _connectionStatus.value = "Connecting…"
                    val peri = peripheral(advert)
                    peri.connect()
                    peripheral = peri
                    delay = RECONNECT_DELAYS_MS  // reset on success

                    _connectionStatus.value = "Connected"
                    _standaloneMode.value   = false
                    attempt = 0

                    // Send CONNECT command + get MAC for pair_confirm
                    peri.write(rxChar, "CONNECT".toByteArray(), WriteType.WithResponse)

                    // Send language setting
                    val prefs = PreferencesManager.getInstance(appContext!!)
                    val lang  = prefs.language.firstOrNull() ?: "en"
                    sendCommand("""{"action":"set_language","language":"$lang"}""")

                    // Send local IP address for streaming fallback
                    val ip = getLocalIpAddress()
                    if (ip != null) {
                        Log.i(TAG, "Sending local IP to Pi: $ip")
                        sendCommand("""{"action":"update_settings","data":{"stream_host":"$ip"}}""")
                    }

                    // Launch observers
                    val j1 = launch { observeTrigger(peri) }
                    val j2 = launch { observeTx(peri) }
                    val j3 = launch { heartbeatWatchdog() }

                    // Wait for disconnect
                    peri.state.first { it is State.Disconnected }
                    j1.cancel(); j2.cancel(); j3.cancel()

                    _connectionStatus.value = "Disconnected"
                    Log.w(TAG, "BLE disconnected — will retry")

                } catch (e: CancellationException) {
                    break
                } catch (e: Exception) {
                    Log.e(TAG, "BLE error: ${e.message}")
                    _connectionStatus.value = "Error: ${e.message}"
                }
                delay(delay)
                delay = minOf(delay * 2, 30_000)
            }
        }
    }

    // ── Trigger observer ──────────────────────────────────────────────────────
    private suspend fun observeTrigger(peri: Peripheral) {
        peri.observe(triggerChar).collect { data ->
            if (data.isEmpty()) return@collect
            when (data[0]) {
                '1'.code.toByte() -> {
                    // Trigger '1' = person detected → open TCP server for face image
                    p2pManager?.startGroupAndReceiveImage { bitmap ->
                        faceEngine?.processImage(bitmap)
                    }
                }
                '2'.code.toByte() -> {
                    // Trigger '2' = OCR frame ready → open TCP server for OCR image
                    Log.i(TAG, "OCR frame trigger received")
                    p2pManager?.startOcrReceiver { bitmap ->
                        OcrProcessor.processImage(bitmap) { text ->
                            if (text.isNotBlank()) {
                                Log.i(TAG, "OCR result: $text")
                                _logs.value = (_logs.value + """{"type":"ocr_result","text":"${text.replace("\"","'").take(200)}"}""").takeLast(100)
                                faceEngine?.speakOcr(text.take(300))
                            } else {
                                _logs.value = (_logs.value + """{"type":"ocr_result","text":"No text detected"}""").takeLast(100)
                            }
                            bitmap.recycle()
                        }
                    }
                }
            }
        }
    }

    // ── TX observer + message dispatch ────────────────────────────────────────
    private suspend fun observeTx(peri: Peripheral) {
        peri.observe(txChar).collect { data ->
            val str = String(data)
            _logs.value = (_logs.value + str).takeLast(100)

            try {
                val json = JSONObject(str)
                when (json.optString("type")) {
                    "connect_ack" -> {
                        _edgeVersion.value = json.optString("edge_version", "–")
                        Log.i(TAG, "Edge version: ${_edgeVersion.value}")
                        // BUG 3 FIX: Parse Pi settings from connect_ack and sync to local prefs
                        val settingsData = json.optJSONObject("data")
                        if (settingsData != null) {
                            val piSettings = mutableMapOf<String, Any?>()
                            if (settingsData.has("volume")) piSettings["volume"] = settingsData.optInt("volume", 50)
                            if (settingsData.has("inference_delay")) piSettings["inference_delay"] = settingsData.optDouble("inference_delay", 0.05)
                            if (settingsData.has("inference_model")) piSettings["inference_model"] = settingsData.optString("inference_model", "yolox")
                            if (settingsData.has("language")) piSettings["language"] = settingsData.optString("language", "en")
                            if (settingsData.has("inference_running")) piSettings["inference_running"] = settingsData.optBoolean("inference_running", true)
                            appContext?.let { ctx ->
                                scope.launch {
                                    PreferencesManager.getInstance(ctx).updateFromPiSettings(piSettings)
                                }
                            }
                        }
                    }
                    "heartbeat" -> {
                        _lastHeartbeatMs.value = System.currentTimeMillis()
                        _standaloneMode.value   = false
                    }
                    "error" -> {
                        val code = json.optString("code", "E?")
                        val msg  = json.optString("msg", "")
                        Log.e(TAG, "Pi error $code: $msg")
                        persistError(code, msg)
                    }
                    "environment" -> {
                        // Already stored in _logs; UI parses from there
                        // Feed to local LLM for scene description
                        try {
                            val dets = json.optJSONArray("detections")
                            if (dets != null && dets.length() > 0) {
                                com.platinumoon.echovision.ml.LocalLlmProcessor.processDetections(
                                    dets.toString(),
                                    faceEngine?.listRegisteredFaces() ?: emptyList()
                                )
                            }
                        } catch (_: Exception) {}
                    }
                    "stream_chunk" -> {
                        // BUG 2 FIX: Forward stream chunks to the stream flow for LiveStreamScreen
                        _streamChunks.value = _streamChunks.value + str
                    }
                    "scene_moved" -> {
                        val sceneId = json.optInt("scene_id", -1)
                        val score = json.optDouble("scene_score", 0.0)
                        Log.i(TAG, "Scene moved #$sceneId (score: $score), resetting face memory")
                        faceEngine?.resetSceneState()
                        com.platinumoon.echovision.ml.LocalLlmProcessor.onSceneChanged()
                    }
                }
            } catch (_: Exception) {}
        }
    }

    // ── Heartbeat watchdog ────────────────────────────────────────────────────
    private suspend fun heartbeatWatchdog() {
        while (true) {
            delay(5_000)
            val elapsed = System.currentTimeMillis() - _lastHeartbeatMs.value
            if (_lastHeartbeatMs.value > 0 && elapsed > HEARTBEAT_TIMEOUT_MS) {
                if (!_standaloneMode.value) {
                    _standaloneMode.value = true
                    Log.w(TAG, "Heartbeat timeout — standalone mode")
                    postStandaloneNotification()
                    
                    // Force disconnect to trigger the reconnection loop
                    try {
                        peripheral?.disconnect()
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to disconnect after heartbeat timeout", e)
                    }
                }
            }
        }
    }

    // ── Send helpers ──────────────────────────────────────────────────────────
    fun sendCommand(json: String) {
        scope.launch {
            try {
                peripheral?.write(rxChar, json.toByteArray(), WriteType.WithResponse)
            } catch (e: Exception) {
                Log.e(TAG, "sendCommand failed: ${e.message}")
            }
        }
    }

    fun sendTtsCommand(text: String) =
        sendCommand("""{"action":"tts","text":"$text"}""")

    fun sendCalibrationCommand(target: String) =
        sendCommand("""{"action":"recalibrate","target":"$target"}""")

    fun resetMotionBaseline() =
        sendCommand("""{"action":"reset_motion_baseline"}""")

    /** Post detections from Android-side inference into the logs flow (same format as Pi). */
    fun postLocalDetections(detectionsJson: String) {
        val msg = """{"type":"environment","source":"android","detections":$detectionsJson}"""
        _logs.value = (_logs.value + msg).takeLast(100)
        com.platinumoon.echovision.ml.LocalLlmProcessor.processDetections(
            detectionsJson,
            faceEngine?.listRegisteredFaces() ?: emptyList()
        )
    }

    fun forgetDevice() {
        sendCommand("FORGET_DEVICE")
        scope.launch {
            appContext?.let { PreferencesManager.getInstance(it).forgetDevice() }
        }
    }

    fun setLanguage(locale: Locale) {
        val tag = if (locale.language == "hi") "hi" else "en"
        sendCommand("""{"action":"set_language","language":"$tag"}""")
        scope.launch {
            appContext?.let { PreferencesManager.getInstance(it).set(
                com.platinumoon.echovision.data.prefs.PreferenceKeys.LANGUAGE, tag
            )}
        }
        faceEngine?.setLanguage(locale)
    }

    fun setLiveStreamMode(enabled: Boolean) {
        sendCommand("""{"action":"update_settings","data":{"inference_running":${!enabled},"live_stream":$enabled}}""")
        _activeFeature.value = if (enabled) "Hub Inference (Live)" else "Edge Inference"
    }

    // ── Room DB persistence ───────────────────────────────────────────────────
    private fun persistError(code: String, msg: String) {
        appContext?.let { ctx ->
            scope.launch {
                EchoVisionDatabase.getInstance(ctx)
                    .errorLogDao()
                    .insert(ErrorLog(code = code, message = msg))
            }
        }
    }

    // ── Standalone mode notification ──────────────────────────────────────────
    private fun postStandaloneNotification() {
        val ctx = appContext ?: return
        val nm  = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val intent = Intent(ctx, MainActivity::class.java).apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK }
        val pi = PendingIntent.getActivity(ctx, 0, intent, PendingIntent.FLAG_IMMUTABLE)

        val notif = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("⚠ EchoVision — Standalone Mode")
            .setContentText("Connection to Pi lost. Local TTS active on device.")
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
        nm.notify(NOTIF_ID_STANDALONE, notif)
    }

    fun cancelStandaloneNotification() {
        val ctx = appContext ?: return
        (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .cancel(NOTIF_ID_STANDALONE)
    }

    // ── Notification channel ──────────────────────────────────────────────────
    private fun createNotificationChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "EchoVision Alerts", NotificationManager.IMPORTANCE_LOW)
            (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        }
    }

    private fun getLocalIpAddress(): String? {
        try {
            val interfaces = java.net.NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (!addr.isLoopbackAddress && addr is java.net.Inet4Address) {
                        val ip = addr.hostAddress
                        // Prefer Wi-Fi or P2P interfaces to avoid mobile data IPs
                        if (iface.name.contains("wlan") || iface.name.contains("p2p")) {
                            return ip
                        }
                    }
                }
            }
        } catch (ex: Exception) {
            Log.e(TAG, "Failed to get local IP: ${ex.message}")
        }
        return null
    }

    private const val CHANNEL_ID         = "echovision_channel"
    private const val NOTIF_ID_STANDALONE = 1001

    fun shutdown() {
        scope.cancel()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        p2pManager?.shutdown()
        p2pManager = null
        faceEngine?.shutdown()
        faceEngine = null
        peripheral = null
        _connectionStatus.value = "Disconnected"
    }
}