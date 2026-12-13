package com.platinumoon.echovision.ml

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.platinumoon.echovision.data.EnvironmentContextRepository
import com.platinumoon.echovision.data.FaceRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "UnifiedFrameProcessor"

/**
 * UnifiedFrameProcessor — Central orchestrator for the V2 vision pipeline.
 *
 * Receives every frame from the Pi (via P2P TCP) and dispatches to all
 * ML engines simultaneously:
 *   1. FaceRecognitionEngine → face identity
 *   2. OcrProcessor → visible text
 *   3. (Future) AndroidInferenceEngine → local object detection
 *
 * Collects results into a [UnifiedFrameResult], feeds them into
 * [EnvironmentContextRepository] for rolling context, and invokes
 * [GeminiProcessor] for natural TTS generation.
 *
 * Throttling strategy:
 *   - Face recognition: every 2nd frame
 *   - OCR: every 3rd frame
 *   - Context + Gemini TTS: on every result that has new information
 *
 * Back-pressure: if the previous frame is still processing, the new
 * frame is dropped (AtomicBoolean gate).
 */
class UnifiedFrameProcessor(
    private val context: Context,
    private val faceEngine: FaceRecognitionEngine?,
    private val faceRepository: FaceRepository?,
    private val onTtsOutput: (String) -> Unit
) {

    private val voiceAgent = VoiceAgentManager(context) { command ->
        handleVoiceCommand(command)
    }

    init {
        voiceAgent.startListening()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val processing = AtomicBoolean(false)
    private val frameCounter = AtomicInteger(0)

    private val _lastResult = MutableStateFlow<UnifiedFrameResult?>(null)
    val lastResult: StateFlow<UnifiedFrameResult?> = _lastResult.asStateFlow()

    private val _isProcessing = MutableStateFlow(false)
    val isProcessing: StateFlow<Boolean> = _isProcessing.asStateFlow()

    /** Last generated TTS text for deduplication. */
    private var lastTtsText: String = ""
    private var lastTtsTime: Long = 0L

    /** Rolling context for Gemini prompts. */
    private var lastContextWindow: GeminiProcessor.ContextWindow = GeminiProcessor.ContextWindow()
    private var sceneChangeCount = 0

    /** Last downscaled frame for Voice Agent */
    private var lastAgentFrame: Bitmap? = null
    
    /** Timestamp of last Voice Agent auto-trigger */
    private var lastAutoAgentTime: Long = 0L

    // ── Configuration ─────────────────────────────────────────────────────────

    /** How often to run face recognition (every Nth frame). */
    var faceRecogFrequency: Int = 2

    /** How often to run OCR (every Nth frame). */
    var ocrFrequency: Int = 3

    /** Enable/disable Gemini Vision fallback. */
    var geminiVisionEnabled: Boolean = true

    /** Minimum seconds between Gemini Vision calls. */
    var geminiVisionIntervalSec: Int = 15

    private var lastGeminiVisionTime: Long = 0L

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Process a frame through the unified pipeline.
     *
     * @param bitmap The camera frame (JPEG decoded). Caller must NOT recycle it.
     * @param frameType "full_frame", "person_crop", or "ocr_frame"
     * @param piDetections Optional detection JSON from the Pi's inference.py
     */
    fun processFrame(
        bitmap: Bitmap,
        frameType: String = "full_frame",
        piDetections: String? = null
    ) {
        if (processing.getAndSet(true)) {
            Log.d(TAG, "Dropping frame — previous still processing")
            bitmap.recycle()
            return
        }
        _isProcessing.value = true

        val frame = frameCounter.incrementAndGet()

        scope.launch {
            try {
                // Keep a small copy of the frame for the Voice Agent
                lastAgentFrame?.recycle()
                val preview = Bitmap.createScaledBitmap(bitmap, 640, (640f * bitmap.height / bitmap.width).toInt().coerceIn(1, 1280), true)
                lastAgentFrame = if (preview === bitmap) bitmap.copy(Bitmap.Config.ARGB_8888, false) else preview

                val result = processInternal(bitmap, frame, frameType, piDetections)
                _lastResult.value = result

                // Feed into context repository
                feedContext(result, piDetections)

                // Generate TTS
                generateTts(result, piDetections, bitmap)

            } catch (e: Exception) {
                Log.e(TAG, "Unified pipeline error: ${e.message}", e)
            } finally {
                try { bitmap.recycle() } catch (_: Exception) {}
                processing.set(false)
                _isProcessing.value = false
            }
        }
    }

    /**
     * Notify the processor that the scene has changed (from Pi's scene_moved event).
     */
    fun onSceneChanged() {
        sceneChangeCount++
        lastTtsText = ""
        lastTtsTime = 0L
        faceEngine?.resetSceneState()
        Log.i(TAG, "Scene changed (count=$sceneChangeCount)")
    }

    // ── Internal Processing ───────────────────────────────────────────────────

    private suspend fun processInternal(
        bitmap: Bitmap,
        frameNum: Int,
        frameType: String,
        piDetections: String?
    ): UnifiedFrameResult {
        val faceDeferred: Deferred<FaceResult?>? = if (shouldRunFace(frameNum, frameType, piDetections)) {
            scope.async { runFaceRecognition(bitmap, frameType) }
        } else null

        val ocrDeferred: Deferred<OcrResult?>? = if (shouldRunOcr(frameNum, frameType)) {
            scope.async { runOcr(bitmap) }
        } else null

        val faceResult = faceDeferred?.await()
        val ocrResult = ocrDeferred?.await()

        // Auto-enroll unknown faces
        if (faceResult != null && !faceResult.isRecognized && faceResult.embedding != null) {
            autoEnrollFace(faceResult)
        }

        return UnifiedFrameResult(
            timestamp = System.currentTimeMillis(),
            faceResult = faceResult,
            ocrResult = ocrResult,
            piDetectionsJson = piDetections,
            frameType = frameType,
            frameNumber = frameNum
        )
    }

    private fun shouldRunFace(frameNum: Int, frameType: String, piDetections: String?): Boolean {
        if (faceEngine == null) return false
        if (frameType == "person_crop") return true  // Always run face on person crops
        // Run face recognition if Pi confirmed a person is present — don't wait for frame counter
        if (piDetections != null) {
            try {
                val arr = org.json.JSONArray(piDetections)
                for (i in 0 until arr.length()) {
                    if (arr.getJSONObject(i).optString("label", "") == "person") return true
                }
            } catch (_: Exception) {}
        }
        return frameNum % faceRecogFrequency == 0
    }

    private fun shouldRunOcr(frameNum: Int, frameType: String): Boolean {
        if (frameType == "ocr_frame") return true  // Always run OCR on OCR frames
        return frameNum % ocrFrequency == 0
    }

    // ── Face Recognition ──────────────────────────────────────────────────────

    private suspend fun runFaceRecognition(bitmap: Bitmap, frameType: String): FaceResult? {
        return try {
            faceEngine?.processForUnifiedPipeline(bitmap, frameType)
        } catch (e: Exception) {
            Log.e(TAG, "Face recognition error: ${e.message}")
            null
        }
    }

    private suspend fun autoEnrollFace(result: FaceResult) {
        val repo = faceRepository ?: return
        val embedding = result.embedding ?: return

        try {
            val entry = repo.autoEnroll(embedding, result.faceBitmap)
            Log.i(TAG, "Auto-enrolled face: ${entry.displayName} (id=${entry.id})")
        } catch (e: Exception) {
            Log.e(TAG, "Auto-enroll failed: ${e.message}")
        }
    }

    // ── OCR ───────────────────────────────────────────────────────────────────

    private suspend fun runOcr(bitmap: Bitmap): OcrResult? {
        return try {
            OcrProcessor.recognizeText(bitmap, "unified_pipeline")
        } catch (e: Exception) {
            Log.e(TAG, "OCR error: ${e.message}")
            null
        }
    }

    // ── Context Feeding ───────────────────────────────────────────────────────

    private fun feedContext(result: UnifiedFrameResult, piDetections: String?) {
        // Parse Pi detections into maps
        if (piDetections != null) {
            try {
                val arr = JSONArray(piDetections)
                val list = mutableListOf<Map<String, Any>>()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val map = mutableMapOf<String, Any>()
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        map[key] = obj.get(key)
                    }
                    list.add(map)
                }
                EnvironmentContextRepository.addDetectionEvent(list)
            } catch (_: Exception) {}
        }

        // Feed face result
        if (result.faceResult != null) {
            val faceDesc = if (result.faceResult.isRecognized) {
                result.faceResult.identity
            } else {
                "unrecognized person"
            }
            EnvironmentContextRepository.addGeminiEvent("Face: $faceDesc ${result.faceResult.direction}")
        }

        // OCR is already fed by OcrProcessor internally
    }

    // ── TTS Generation ────────────────────────────────────────────────────────

    private suspend fun generateTts(result: UnifiedFrameResult, piDetections: String?, bitmap: Bitmap) {
        val faces = mutableListOf<String>()
        result.faceResult?.let {
            faces.add(if (it.isRecognized) it.identity else "unrecognized person")
        }

        val ocrTexts = mutableListOf<String>()
        result.ocrResult?.let {
            if (it.fullText.isNotBlank()) {
                ocrTexts.add(it.fullText.take(150))
            }
        }

        val contextWindow = GeminiProcessor.ContextWindow(
            recentDetections = EnvironmentContextRepository.getRecentEvents(30)
                .flatMap { it.detections },
            activeFaces = faces,
            recentOcrTexts = ocrTexts,
            sceneChangeCount = sceneChangeCount,
            lastSceneDescription = GeminiProcessor.lastDescription,
            isNewScene = sceneChangeCount > 0 && System.currentTimeMillis() - lastTtsTime > 3000
        )

        val mode = determineMode(result, piDetections)

        try {
            val ttsText = GeminiProcessor.generateContextualTTS(
                detectionsJson = piDetections ?: "[]",
                faces = faces,
                ocrTexts = ocrTexts,
                contextWindow = contextWindow,
                bitmap = if (mode == GeminiProcessor.TTSMode.VISION_FALLBACK) bitmap else null,
                mode = mode,
                context = context
            )

            if (ttsText != null && ttsText != lastTtsText) {
                lastTtsText = ttsText
                lastTtsTime = System.currentTimeMillis()
                onTtsOutput(ttsText)
                EnvironmentContextRepository.addGeminiEvent(ttsText)
            } else if (ttsText == null) {
                // Gemini unavailable or rate-limited — use rule-based fallback
                val now = System.currentTimeMillis()
                val isHighPriority = mode == GeminiProcessor.TTSMode.HIGH_PRIORITY
                val minInterval = if (isHighPriority) 1500L else 5000L
                if (now - lastTtsTime > minInterval) {
                    val fallback = GeminiProcessor.generateRuleBasedTTS(
                        piDetections ?: "[]",
                        faces,
                        ocrTexts
                    )
                    if (fallback != null && fallback != lastTtsText) {
                        lastTtsText = fallback
                        lastTtsTime = now
                        onTtsOutput(fallback)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "TTS generation error: ${e.message}")
        }
    }

    private fun determineMode(
        result: UnifiedFrameResult,
        piDetections: String?
    ): GeminiProcessor.TTSMode {
        // Check for high-priority detections
        if (piDetections != null) {
            try {
                val arr = JSONArray(piDetections)
                for (i in 0 until arr.length()) {
                    val label = arr.getJSONObject(i).optString("label", "")
                    if (label in setOf("traffic light", "stop sign")) {
                        return GeminiProcessor.TTSMode.HIGH_PRIORITY
                    }
                }
            } catch (_: Exception) {}
        }

        // Scene change
        if (sceneChangeCount > 0 && System.currentTimeMillis() - lastTtsTime > 3000) {
            sceneChangeCount = 0  // Reset after acknowledging
            return GeminiProcessor.TTSMode.SCENE_CHANGE
        }

        // Vision fallback: if local detections are empty but we have a frame
        if (piDetections == null || piDetections == "[]") {
            val now = System.currentTimeMillis()
            if (geminiVisionEnabled && now - lastGeminiVisionTime > geminiVisionIntervalSec * 1000L) {
                lastGeminiVisionTime = now
                return GeminiProcessor.TTSMode.VISION_FALLBACK
            }
        }

        return GeminiProcessor.TTSMode.STANDARD
    }

    // ── Voice Agent / Voice Commands ──────────────────────────────────────────

    fun triggerVoiceAgent() {
        voiceAgent.startListening()
    }

    private fun handleVoiceCommand(command: String) {
        voiceAgent.pauseListening()
        val bitmapCopy = lastAgentFrame?.copy(Bitmap.Config.ARGB_8888, false)
        val contextWindow = GeminiProcessor.ContextWindow(
            recentDetections = EnvironmentContextRepository.getRecentEvents(30).flatMap { it.detections },
            activeFaces = listOfNotNull(_lastResult.value?.faceResult?.identity),
            recentOcrTexts = listOfNotNull(_lastResult.value?.ocrResult?.fullText),
            sceneChangeCount = sceneChangeCount,
            lastSceneDescription = GeminiProcessor.lastDescription,
            isNewScene = false
        )

        scope.launch {
            try {
                val prefs = com.platinumoon.echovision.data.prefs.PreferencesManager.getInstance(context)
                val apiKey = prefs.getGeminiApiKey() ?: return@launch

                val response = GeminiProcessor.callGeminiVoiceAgent(
                    apiKey = apiKey,
                    userPrompt = command,
                    bitmap = bitmapCopy,
                    contextWindow = contextWindow,
                    context = context
                )

                if (response != null) {
                    // Play audio if provided
                    if (!response.audioBase64.isNullOrEmpty()) {
                        voiceAgent.playGeminiAudio(response.audioBase64)
                    } else if (!response.text.isNullOrEmpty()) {
                        // Fallback to text TTS
                        onTtsOutput(response.text)
                    }

                    // Execute tool calls if any
                    if (response.functionName == "set_inference_speed" && response.functionArgs != null) {
                        val delay = response.functionArgs.optDouble("delay", 0.05).toFloat()
                        prefs.set(com.platinumoon.echovision.data.prefs.PreferenceKeys.INFERENCE_DELAY, delay)
                        com.platinumoon.echovision.connection.pi.PiConnectionManager.sendCommand("""{"action":"update_settings","data":{"inference_delay":$delay}}""")
                        // Synthesize confirmation
                        if (response.audioBase64.isNullOrEmpty()) onTtsOutput("Inference speed adjusted.")
                    } else if (response.functionName == "toggle_edge_inference" && response.functionArgs != null) {
                        val enabled = response.functionArgs.optBoolean("enabled", true)
                        prefs.set(com.platinumoon.echovision.data.prefs.PreferenceKeys.EDGE_INFERENCE_ENABLED, enabled)
                        com.platinumoon.echovision.connection.pi.PiConnectionManager.sendCommand("""{"action":"update_settings","data":{"inference_running":$enabled}}""")
                        if (response.audioBase64.isNullOrEmpty()) onTtsOutput("Edge inference " + if (enabled) "enabled" else "disabled")
                    }
                }
            } finally {
                bitmapCopy?.recycle()
                voiceAgent.resumeListening()
            }
        }
    }

    /** Called periodically (e.g. every 10s) from PiConnectionManager when Edge Inference is OFF. */
    fun onAutoAgentTick() {
        val now = System.currentTimeMillis()
        if (now - lastAutoAgentTime < 10000L) return
        lastAutoAgentTime = now

        // Act like the user asked "What am I looking at?" to get a natural scene description
        // This is only triggered if edge inference is off and we polled a frame.
        handleVoiceCommand("Describe what I am looking at right now.")
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    fun shutdown() {
        voiceAgent.shutdown()
        lastAgentFrame?.recycle()
        lastAgentFrame = null
        scope.cancel()
    }
}

// ═════════════════════════════════════════════════════════════════════════════
// Data Classes
// ═════════════════════════════════════════════════════════════════════════════

/**
 * Result from a single unified frame processing pass.
 * Contains outputs from all ML engines that ran on this frame.
 */
data class UnifiedFrameResult(
    val timestamp: Long,
    val faceResult: FaceResult? = null,
    val ocrResult: OcrResult? = null,
    val piDetectionsJson: String? = null,
    val frameType: String = "full_frame",
    val frameNumber: Int = 0
)
