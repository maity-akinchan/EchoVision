package com.platinumoon.echovision.connection.pi

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import com.juul.kable.*
import com.platinumoon.echovision.p2p.readBlock
import com.platinumoon.echovision.MainActivity
import com.platinumoon.echovision.data.db.EchoVisionDatabase
import com.platinumoon.echovision.data.db.ErrorLog
import com.platinumoon.echovision.data.FaceRepository
import com.platinumoon.echovision.data.prefs.PreferencesManager
import com.platinumoon.echovision.ml.FaceRecognitionEngine
import com.platinumoon.echovision.ml.UnifiedFrameProcessor
import com.platinumoon.echovision.ml.OcrProcessor
import com.platinumoon.echovision.p2p.P2pManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.Locale

private const val TAG = "PiConnectionManager"
private const val HEARTBEAT_TIMEOUT_MS = 12_000L
private const val RECONNECT_DELAYS_MS  = 3_000L
private const val DETECTION_SPEECH_INTERVAL_MS = 5_000L
private const val MIN_SCAN_INTERVAL_MS = 3_000L // Cool-down window to protect the OS BLE stack

object PiConnectionManager {

    // ── BLE UUIDs ─────────────────────────────────────────────────────────────
    private val serviceUuid = java.util.UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb")
    private val txChar    = characteristicOf("0000ffe0-0000-1000-8000-00805f9b34fb", "0000ffe1-0000-1000-8000-00805f9b34fb")
    private val rxChar    = characteristicOf("0000ffe0-0000-1000-8000-00805f9b34fb", "0000ffe2-0000-1000-8000-00805f9b34fb")
    private val triggerChar = characteristicOf("0000ffe0-0000-1000-8000-00805f9b34fb", "0000ffe3-0000-1000-8000-00805f9b34fb")

    // ── State ─────────────────────────────────────────────────────────────────
    private var appContext: Context? = null
    private var peripheral: Peripheral? = null
    private var p2pManager: P2pManager? = null
    var faceEngine: FaceRecognitionEngine? = null
    private var reinforcementEngine: com.platinumoon.echovision.ml.ReinforcementEngine? = null
    var unifiedProcessor: UnifiedFrameProcessor? = null
    var faceRepository: FaceRepository? = null
    private var lastDetectionSpeechMs = 0L
    private var lastDetectionSpeech = ""
    private var lastScanTime = 0L
    /** Latest environment detection JSON from Pi — threaded into unified pipeline frame processing. */
    private var latestPiDetectionsJson: String? = null

    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeMutex = Mutex()
    private var connectionJob: Job? = null
    private val connectionMutex = Mutex()
    
    private var streamListener: java.net.ServerSocket? = null
    private var streamPeer: java.net.Socket? = null
    private var streamServerJob: Job? = null
    private val _lastLiveBitmap = MutableStateFlow<Bitmap?>(null)
    val lastLiveBitmap: StateFlow<Bitmap?> = _lastLiveBitmap.asStateFlow()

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

    /** Live status of the Pi inference stack: "unknown" | "starting" | "true" | "stopping" | "false" */
    private val _enginesRunning = MutableStateFlow("unknown")
    val enginesRunning: StateFlow<String> = _enginesRunning

    /** Git pull status: "idle" | "pulling" | "done" | "error" */
    private val _gitPullStatus = MutableStateFlow("idle")
    val gitPullStatus: StateFlow<String> = _gitPullStatus
    private val _gitPullOutput = MutableStateFlow("")
    val gitPullOutput: StateFlow<String> = _gitPullOutput

    // ── Init ──────────────────────────────────────────────────────────────────
    fun init(context: Context) {
        if (unifiedProcessor != null) {
            connect()
            return
        }
        appContext = context.applicationContext
        if (p2pManager == null) {
            p2pManager = P2pManager()
            val engine = FaceRecognitionEngine(context.applicationContext) { text ->
                sendTtsCommand(text)
            }
            faceEngine = engine

            // Wire up ReinforcementEngine
            val re = com.platinumoon.echovision.ml.ReinforcementEngine()
            re.onParamsChanged = { updatedRe -> engine.applyReinforcedParams(updatedRe) }
            re.onPiSettingsChanged = { json -> sendCommand(json) }
            engine.reinforcementEngine = re
            reinforcementEngine = re
        }
        createNotificationChannel(context)
        // Initialize local LLM (no-op if model not present)
        com.platinumoon.echovision.ml.LocalLlmProcessor.init(context)

        // Initialize ML Kit Pipeline (OCR, Document Scanner, future processors)
        OcrProcessor.init(context)
        val preferences = PreferencesManager.getInstance(context.applicationContext)
        scope.launch {
            preferences.ocrScript.collect { script ->
                OcrProcessor.setScript(when (script) {
                    "latin" -> OcrProcessor.Script.LATIN
                    "devanagari" -> OcrProcessor.Script.DEVANAGARI
                    else -> OcrProcessor.Script.AUTO
                })
            }
        }
        scope.launch {
            preferences.docScannerAutoOcr.collect {
                com.platinumoon.echovision.ml.DocumentScannerManager.autoOcrEnabled = it
            }
        }
        // Initialize EnvironmentContextRepository (Room DB load)
        com.platinumoon.echovision.data.EnvironmentContextRepository.init(context)
        OcrProcessor.onTextDetected = { text -> sendTtsCommand(text) }
        com.platinumoon.echovision.ml.MLKitPipeline.registerProcessor(OcrProcessor)
        com.platinumoon.echovision.ml.MLKitPipeline.enableProcessor("ocr")

        // Initialize FaceRepository (Room DB) and migrate from SharedPreferences
        val repo = FaceRepository(context.applicationContext)
        faceRepository = repo
        faceEngine?.faceRepository = repo
        scope.launch {
            repo.loadCache()
            repo.migrateFromPrefsIfNeeded()
        }

        // Initialize UnifiedFrameProcessor (V2 pipeline)
        unifiedProcessor = UnifiedFrameProcessor(
            context = context.applicationContext,
            faceEngine = faceEngine,
            faceRepository = repo,
            onTtsOutput = { text -> sendTtsCommand(text) }
        )

        // Load saved documents
        com.platinumoon.echovision.ml.DocumentScannerManager.loadDocuments(context)
        com.platinumoon.echovision.ml.DocumentScannerManager.onScanComplete = { text -> sendTtsCommand(text) }

        // Auto-start BLE scanning immediately on init (headphone-style connection)
        connect()
    }

    /** Enable or disable the ReinforcementEngine. When disabled, params are reset to defaults. */
    fun setReinforcementEngineEnabled(enabled: Boolean) {
        val re = reinforcementEngine ?: return
        val engine = faceEngine ?: return
        if (enabled) {
            engine.reinforcementEngine = re
            Log.i(TAG, "ReinforcementEngine enabled")
        } else {
            engine.reinforcementEngine = null
            re.reset()
            engine.applyReinforcedParams(re)  // resets to defaults
            Log.i(TAG, "ReinforcementEngine disabled, params reset")
        }
    }

    /** Expose the current RE status flow for SettingsScreen. */
    val reinforcementStatus: kotlinx.coroutines.flow.StateFlow<com.platinumoon.echovision.ml.ReinforcementStatus>
        get() = reinforcementEngine?.status
            ?: MutableStateFlow(com.platinumoon.echovision.ml.ReinforcementStatus())

    // ── Connect with exponential backoff ──────────────────────────────────────
    fun connect() {
        if (appContext == null) return
        if (_connectionStatus.value == "Connected" || _connectionStatus.value == "Connecting…") return
        scope.launch {
            connectionMutex.withLock {
                if (connectionJob?.isActive == true) return@withLock

                // Disconnect old peripheral cleanly if exists
                try {
                    peripheral?.disconnect()
                } catch (e: Exception) {
                    Log.e(TAG, "Error disconnecting old peripheral: ${e.message}")
                }
                peripheral = null

                connectionJob = scope.launch {
                    var attempt = 0
                    var delay = RECONNECT_DELAYS_MS
                    var peri: Peripheral? = null

                    // FIXED: Instantiated single scanner outside loop to prevent context/slot leak (status=6)
                    val bleScanner = Scanner { filters = listOf(Filter.Service(serviceUuid)) }

                    try {
                        while (isActive) {
                            attempt++
                            _connectionStatus.value = if (attempt == 1) "Scanning…" else "Reconnecting… (#$attempt)"

                            // FIXED: Enforce minimum delay between scan attempts to avoid OS throttling
                            val timeSinceLastScan = System.currentTimeMillis() - lastScanTime
                            if (timeSinceLastScan < MIN_SCAN_INTERVAL_MS) {
                                delay(MIN_SCAN_INTERVAL_MS - timeSinceLastScan)
                            }
                            lastScanTime = System.currentTimeMillis()

                            try {
                                Log.d(TAG, "Starting targeted BLE discovery window...")
                                val advert = withTimeoutOrNull(8_000) { bleScanner.advertisements.first() }

                                if (advert == null) {
                                    _connectionStatus.value = "Pi not found"
                                    delay(delay)
                                    delay = minOf(delay * 2, 30_000)
                                    continue
                                }

                                _connectionStatus.value = "Connecting…"
                                val device = peripheral(advert)
                                peri = device
                                withTimeoutOrNull(25_000) { device.connect(); true } ?: error("BLE connection timed out")
                                peripheral = device
                                delay = RECONNECT_DELAYS_MS
                                _connectionStatus.value = "Connecting…"
                                _standaloneMode.value = false
                                _lastHeartbeatMs.value = System.currentTimeMillis()
                                attempt = 0

                                coroutineScope {
                                    launch { observeTrigger(device) }
                                    val ready = CompletableDeferred<Unit>()
                                    launch { observeTx(device, ready) }
                                    launch { heartbeatWatchdog() }
                                    launch { backgroundAgentPoller() }
                                    try {
                                        delay(100)
                                        val prefs = PreferencesManager.getInstance(requireNotNull(appContext))
                                        val settings = JSONObject().apply {
                                            put("language", prefs.language.first())
                                            put("auto_ocr_enabled", prefs.autoOcrEnabled.first())
                                            put("live_stream", streamServerJob?.isActive == true)
                                            getLocalIpAddress()?.let { put("stream_host", it) }
                                        }
                                        writeMutex.withLock {
                                            device.write(rxChar, "CONNECT".toByteArray(), WriteType.WithResponse)
                                            withTimeoutOrNull(8000) { ready.await() } ?: error("Missing BLE acknowledgement")
                                            _connectionStatus.value = "Connected"
                                            val update = JSONObject().put("action", "update_settings").put("data", settings)
                                            writeMessage(device, update.toString())
                                        }
                                        val mode = prefs.inferenceMode.first()
                                        if (mode == "mixed_inference") {
                                            if (prefs.edgeInferenceEnabled.first()) startEngines()
                                        } else {
                                            setLiveStreamMode(true, mode)
                                        }
                                        device.state.first { it is State.Disconnected }
                                    } finally {
                                        coroutineContext.cancelChildren()
                                        p2pManager?.cancel()
                                        if (_gitPullStatus.value == "pulling") {
                                            _gitPullStatus.value = "error"
                                            _gitPullOutput.value = "Connection lost. Check the installed revision."
                                        }
                                    }
                                }

                                _connectionStatus.value = "Disconnected"
                                Log.w(TAG, "BLE disconnected — will retry")

                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Log.e(TAG, "BLE error: ${e.message}")
                                _connectionStatus.value = "Error: ${e.message}"
                            } finally {
                                if (peripheral === peri) peripheral = null
                                withContext(NonCancellable) {
                                    withTimeoutOrNull(3000) { runCatching { peri?.disconnect() } }
                                }
                                peri = null
                            }
                            delay(delay)
                            delay = minOf(delay * 2, 30_000)
                        }
                    } finally {
                        _connectionStatus.value = "Disconnected"
                    }
                }
            }
        }
    }

    // ── Trigger observer ──────────────────────────────────────────────────────
    private suspend fun observeTrigger(peri: Peripheral) {
        peri.observe(triggerChar).collect { data ->
            if (data.isEmpty() || data[0].toInt() !in '1'.code..'4'.code) return@collect
            p2pManager?.startUnifiedReceiver { bitmap, frameType ->
                when (frameType) {
                    "ocr_frame", "auto_ocr_frame" -> {
                        val isAuto = frameType == "auto_ocr_frame"
                        scope.launch {
                            try {
                                val result = OcrProcessor.recognizeText(bitmap, if (isAuto) "auto_ocr" else "pi_p2p")
                                if (result != null && result.fullText.isNotBlank()) {
                                    Log.i(TAG, "OCR [${result.textType.displayName}]: ${result.fullText.take(100)}")
                                    val logEntry = org.json.JSONObject().apply {
                                        put("type", "ocr_result")
                                        put("text", result.fullText.take(200))
                                        put("text_type", result.textType.name)
                                        put("confidence", result.confidence)
                                        put("script", result.detectedScript)
                                        put("block_count", result.textBlocks.size)
                                        put("auto", isAuto)
                                    }.toString()
                                    _logs.value = (_logs.value + logEntry).takeLast(100)
                                } else {
                                    _logs.value = (_logs.value + """{"type":"ocr_result","text":"No text detected","auto":$isAuto}""").takeLast(100)
                                }
                            } catch (e: Exception) {
                                Log.e(TAG, "OCR processing error: ${e.message}", e)
                            } finally {
                                bitmap.recycle()
                            }
                        }
                    }
                    "doc_scan_frame" -> {
                        appContext?.let { ctx ->
                            com.platinumoon.echovision.ml.DocumentScannerManager
                                .processEdgeCameraFrame(ctx, bitmap)
                        } ?: bitmap.recycle()
                    }
                    else -> unifiedProcessor?.processFrame(bitmap, frameType, latestPiDetectionsJson)
                        ?: bitmap.recycle()
                }
            }
        }
    }

    // ── TX observer + message dispatch ────────────────────────────────────────
    private suspend fun observeTx(peri: Peripheral, ready: CompletableDeferred<Unit>) {
        val decoder = BleDecoder()
        peri.observe(txChar).collect { data ->
            val str = String(decoder.accept(data) ?: return@collect, Charsets.UTF_8)
            _logs.value = (_logs.value + str).takeLast(100)

            try {
                val json = JSONObject(str)
                when (json.optString("type")) {
                    "connect_ack" -> {
                        ready.complete(Unit)
                        _edgeVersion.value = json.optString("edge_version", "–")
                        Log.i(TAG, "Edge version: ${_edgeVersion.value}")

                        appContext?.let { ctx ->
                            scope.launch {
                                val prefs = PreferencesManager.getInstance(ctx)
                                val currentPairedId = prefs.pairedDeviceId.first()
                                if (currentPairedId.isEmpty()) {
                                    val deviceId = android.provider.Settings.Secure.getString(
                                        ctx.contentResolver,
                                        android.provider.Settings.Secure.ANDROID_ID
                                    ) ?: "android"
                                    prefs.saveDeviceId(deviceId)
                                    Log.i(TAG, "Saved device ID to clear pairing screen")
                                }
                            }
                        }

                        // Parse Pi settings from connect_ack and sync to local prefs
                        val settingsData = json.optJSONObject("data")
                        if (settingsData != null) {
                            val piSettings = mutableMapOf<String, Any?>()
                            if (settingsData.has("volume")) piSettings["volume"] = settingsData.optInt("volume", 50)
                            if (settingsData.has("inference_delay")) piSettings["inference_delay"] = settingsData.optDouble("inference_delay", 0.05)
                            if (settingsData.has("inference_model")) piSettings["inference_model"] = settingsData.optString("inference_model", "yolo11n_float16")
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
                                val detsJson = dets.toString()

                                // Cache for unified pipeline — trigger '1' fires right after this
                                // message, so the frame processor picks up person-detection context.
                                latestPiDetectionsJson = detsJson

                                // Store detection events in EnvironmentContextRepository for recent voice query context
                                val list = mutableListOf<Map<String, Any>>()
                                for (i in 0 until dets.length()) {
                                    val obj = dets.getJSONObject(i)
                                    val map = mutableMapOf<String, Any>()
                                    val keys = obj.keys()
                                    while (keys.hasNext()) {
                                        val key = keys.next()
                                        map[key] = obj.get(key)
                                    }
                                    list.add(map)
                                }
                                com.platinumoon.echovision.data.EnvironmentContextRepository.addDetectionEvent(list)

                                com.platinumoon.echovision.ml.LocalLlmProcessor.processDetections(
                                    detsJson,
                                    faceEngine?.listRegisteredFaces() ?: emptyList()
                                )
                            }
                        } catch (_: Exception) {}
                    }
                    "stream_chunk" -> {
                        // CRIT-04: Cap to 60 entries to prevent unbounded OOM growth
                        _streamChunks.value = (_streamChunks.value + str).takeLast(60)
                    }
                    "engines_status" -> {
                        val running = json.optString("running", "unknown")
                        _enginesRunning.value = running
                        Log.i(TAG, "Pi engines status: $running")
                    }
                    "git_pull_status" -> {
                        val status = json.optString("status", "idle")
                        val output = json.optString("output", "")
                        _gitPullStatus.value = status
                        _gitPullOutput.value = output
                        Log.i(TAG, "Git pull status: $status — $output")
                    }
                    "scene_moved" -> {
                        val sceneId = json.optInt("scene_id", -1)
                        val score = json.optDouble("scene_score", 0.0)
                        Log.i(TAG, "Scene moved #$sceneId (score: $score), resetting face memory")
                        faceEngine?.resetSceneState()
                        unifiedProcessor?.onSceneChanged()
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
            if (_connectionStatus.value == "Connected") sendCommand("PING")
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

    // ── Voice Agent Background Poller ─────────────────────────────────────────
    private suspend fun backgroundAgentPoller() {
        while (true) {
            delay(10_000)
            if (appContext == null) continue
            val prefs = PreferencesManager.getInstance(appContext!!)
            val edgeEnabled = prefs.edgeInferenceEnabled.firstOrNull() ?: true
            if (!edgeEnabled && !_standaloneMode.value) {
                // Trigger '2' captures a high-res frame on the Pi and sends it via TCP
                Log.d(TAG, "Polling frame for Voice Agent (Edge Inference is OFF)")
                sendCommand(JSONObject().apply { put("action", "trigger"); put("value", "2") }.toString())
                // Let UnifiedFrameProcessor handle the description
                delay(2000) // Wait for frame to arrive
                unifiedProcessor?.onAutoAgentTick()
            }
        }
    }

    // ── Send helpers ──────────────────────────────────────────────────────────
    private suspend fun writeMessage(device: Peripheral, message: String) {
        for (packet in blePackets(message.toByteArray())) {
            device.write(rxChar, packet, WriteType.WithResponse)
        }
    }

    fun sendCommand(json: String) {
        scope.launch {
            writeMutex.withLock {
                try {
                    peripheral?.let { writeMessage(it, json) }
                } catch (e: Exception) {
                    Log.e(TAG, "sendCommand failed: ${e.message}")
                }
            }
        }
    }

    /** Send a TTS command to the Pi. Safely encodes text using JSONObject. */
    fun sendTtsCommand(text: String) {
        val json = JSONObject().apply {
            put("action", "tts")
            put("text", text)
        }
        sendCommand(json.toString())
    }

    /** Send a recalibration command. target is an opaque string (safe to encode). */
    fun sendCalibrationCommand(target: String) {
        val json = JSONObject().apply {
            put("action", "recalibrate")
            put("target", target)
        }
        sendCommand(json.toString())
    }

    fun resetMotionBaseline() =
        sendCommand(JSONObject().put("action", "reset_motion_baseline").toString())

    /**
     * Request Pi to launch inference.py + p2p_bridge.py + speak.sh.
     * bootstrap.sh monitors /tmp/echovision/inference_start.signal and starts the stack.
     */
    fun startEngines() {
        sendCommand(JSONObject().put("action", "start_engines").toString())
        _enginesRunning.value = "starting"
        Log.i(TAG, "start_engines command sent")
    }

    /**
     * Request Pi to stop inference.py + p2p_bridge.py + speak.sh (BLE stays up).
     */
    fun stopEngines() {
        sendCommand(JSONObject().put("action", "stop_engines").toString())
        _enginesRunning.value = "stopping"
        Log.i(TAG, "stop_engines command sent")
    }

    /**
     * Request the Pi to capture a high-res frame from the edge camera for document scanning.
     * The Pi will respond with BLE trigger '4' followed by sending the frame via TCP.
     */
    fun requestEdgeDocumentScan() {
        com.platinumoon.echovision.ml.DocumentScannerManager.markEdgeScanRequested()
        sendCommand(JSONObject().put("action", "capture_doc_scan_frame").toString())
        Log.i(TAG, "capture_doc_scan_frame command sent")
    }

    /**
     * Fast-forward the deployed branch and restart the Pi service if changed.
     * Progress is reported via gitPullStatus StateFlow.
     */
    fun requestGitPullRestart() {
        _gitPullStatus.value = "pulling"
        _gitPullOutput.value = ""
        sendCommand(JSONObject().put("action", "git_pull_restart").toString())
        Log.i(TAG, "git_pull_restart command sent")
    }

    /**
     * Reset P2P / WiFi-Direct state without full shutdown.
     * Fixes stale TCP sockets that require app force-stop.
     */
    fun resetP2p() {
        Log.i(TAG, "Resetting P2P manager")
        p2pManager?.shutdown()
        appContext?.let {
            p2pManager = P2pManager()
        }
    }

    /** Post detections from Android-side inference into the logs flow (same format as Pi). */
    fun postLocalDetections(detectionsJson: String) {
        val msg = """{"type":"environment","source":"android","detections":$detectionsJson}"""
        _logs.value = (_logs.value + msg).takeLast(100)
        com.platinumoon.echovision.ml.LocalLlmProcessor.processDetections(
            detectionsJson,
            faceEngine?.listRegisteredFaces() ?: emptyList()
        )
        announceDetections(detectionsJson)
    }

    fun forgetDevice() {
        sendCommand("FORGET_DEVICE")
        scope.launch {
            val ctx = appContext
            if (ctx != null) {
                PreferencesManager.getInstance(ctx).forgetDevice()
            }
        }
    }

    fun setLanguage(locale: Locale) {
        val tag = if (locale.language == "hi") "hi" else "en"
        sendCommand(JSONObject().apply {
            put("action", "set_language")
            put("language", tag)
        }.toString())
        scope.launch {
            val ctx = appContext
            if (ctx != null) {
                PreferencesManager.getInstance(ctx).set(
                    com.platinumoon.echovision.data.prefs.PreferenceKeys.LANGUAGE, tag
                )
            }
        }
        faceEngine?.setLanguage(locale)
    }

    fun setLiveStreamMode(enabled: Boolean, selectedMode: String? = null) {
        val prefs = PreferencesManager.getInstance(appContext ?: return)
        val mode = selectedMode ?: runBlocking { prefs.inferenceMode.first() }
        val isEdgeInference = (mode == "mixed_inference")
        val isFullAndroidInference = (mode == "full_android_inference")

        if (enabled && _enginesRunning.value != "true" && _enginesRunning.value != "starting") {
            startEngines()
        }
        
        if (enabled) {
            startBackgroundStreamServer(isFullAndroidInference)
        } else {
            stopBackgroundStreamServer()
        }

        val data = JSONObject().apply {
            put("inference_running", isEdgeInference)
            put("live_stream", enabled)
            if (enabled) {
                getLocalIpAddress()?.let { put("stream_host", it) }
                put("stream_port", 8989)
            }
        }
        sendCommand(JSONObject().apply {
            put("action", "update_settings")
            put("data", data)
        }.toString())
        _activeFeature.value = if (enabled) "Hub Inference (Live)" else "Edge Inference"
    }

    @Synchronized
    private fun startBackgroundStreamServer(isFullAndroidInference: Boolean) {
        if (streamServerJob?.isActive == true) return
        streamServerJob = scope.launch {
            try {
                java.net.ServerSocket().use { server ->
                    synchronized(this@PiConnectionManager) {
                        ensureActive()
                        server.reuseAddress = true
                        server.bind(java.net.InetSocketAddress(8989))
                        streamListener = server
                    }
                    while (isActive) {
                        try {
                            server.accept().use { sock ->
                                synchronized(this@PiConnectionManager) {
                                    ensureActive()
                                    streamPeer = sock
                                }
                                sock.soTimeout = 5000
                                val input = java.io.DataInputStream(sock.getInputStream())
                                while (isActive) {
                                    val buf = input.readBlock(5_000_000)
                                    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                                    android.graphics.BitmapFactory.decodeByteArray(buf, 0, buf.size, bounds)
                                    require(bounds.outMimeType == "image/jpeg")
                                    require(bounds.outWidth in 1..4096 && bounds.outHeight in 1..4096)
                                    val bitmap = android.graphics.BitmapFactory.decodeByteArray(buf, 0, buf.size)
                                    if (bitmap != null) {
                                        ensureActive()
                                        _lastLiveBitmap.value = bitmap
                                        // The processor owns its copy. Compose retains the original.
                                        unifiedProcessor?.let { processor ->
                                            if (!processor.isProcessing.value) {
                                                bitmap.copy(Bitmap.Config.ARGB_8888, false)?.let {
                                                    processor.processFrame(it, "live_stream")
                                                }
                                            }
                                        }
                                        if (isFullAndroidInference) {
                                            unifiedProcessor?.onAutoAgentTick()
                                        }
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Background stream disconnected: ${e.message}")
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Background stream server failed: ${e.message}")
            }
        }
    }

    @Synchronized
    private fun stopBackgroundStreamServer() {
        streamServerJob?.cancel()
        streamServerJob = null
        runCatching { streamPeer?.close() }
        runCatching { streamListener?.close() }
        streamPeer = null
        streamListener = null
        _lastLiveBitmap.value = null
    }

    private fun announceDetections(detectionsJson: String) {
        val text = buildDetectionSpeech(detectionsJson) ?: return
        val now = System.currentTimeMillis()
        val changed = text != lastDetectionSpeech
        if (!changed && now - lastDetectionSpeechMs < DETECTION_SPEECH_INTERVAL_MS) return
        if (changed && now - lastDetectionSpeechMs < 1_500L) return

        lastDetectionSpeech = text
        lastDetectionSpeechMs = now

        if (_connectionStatus.value == "Connected") {
            sendTtsCommand(text)
        } else {
            faceEngine?.speakLocal(text)
        }
    }

    private fun buildDetectionSpeech(detectionsJson: String): String? {
        return try {
            val arr = org.json.JSONArray(detectionsJson)
            if (arr.length() == 0) return null

            val detections = (0 until arr.length()).map { arr.getJSONObject(it) }
            val chosen = detections.firstOrNull { it.optString("label") == "traffic light" }
                ?: detections.firstOrNull { it.optString("label") == "stop sign" }
                ?: detections.firstOrNull { it.optString("label") == "person" }
                ?: detections.maxByOrNull { it.optDouble("confidence", 0.0) }
                ?: return null

            val label = chosen.optString("label", "object")
            val direction = chosen.optString("direction", "ahead")
            val proximity = chosen.optString("proximity", "nearby")
            when (label) {
                "traffic light" -> {
                    val color = chosen.optString("traffic_light_color", "")
                    if (color.isBlank()) "Traffic light ahead" else "Traffic light ahead, $color"
                }
                "stop sign" -> "Stop sign to the $direction"
                "person" -> "Person detected $proximity to the $direction"
                else -> "${label.replaceFirstChar { it.uppercaseChar() }} detected $proximity to the $direction"
            }
        } catch (e: Exception) {
            Log.d(TAG, "Could not build detection speech: ${e.message}")
            null
        }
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
        var wlanIp: String? = null
        try {
            val interfaces = java.net.NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (!addr.isLoopbackAddress && addr is java.net.Inet4Address) {
                        val ip = addr.hostAddress
                        val name = iface.name.lowercase(Locale.US)

                        // Absolute priority: Wi-Fi Direct interface
                        if (name.contains("p2p")) {
                            return ip
                        }
                        // Secondary priority: Hotspot interface
                        if (name.contains("swlan") || name.contains("ap")) {
                            return ip
                        }
                        // Fallback: regular Wi-Fi client interface
                        if (name.contains("wlan")) {
                            wlanIp = ip
                        }
                    }
                }
            }
        } catch (ex: Exception) {
            Log.e(TAG, "Failed to get local IP: ${ex.message}")
        }
        return wlanIp
    }

    private const val CHANNEL_ID         = "echovision_channel"
    private const val NOTIF_ID_STANDALONE = 1001

    fun shutdown() {
        stopBackgroundStreamServer()
        appContext = null
        scope.cancel()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        connectionJob = null
        p2pManager?.shutdown()
        p2pManager = null
        unifiedProcessor?.shutdown()
        unifiedProcessor = null
        faceEngine?.shutdown()
        faceEngine = null
        reinforcementEngine = null
        faceRepository = null
        peripheral = null
        _connectionStatus.value = "Disconnected"
    }
}