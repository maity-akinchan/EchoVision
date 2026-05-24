package com.platinumoon.echovision.ml

import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import com.platinumoon.echovision.data.prefs.PreferenceKeys
import com.platinumoon.echovision.data.prefs.PreferencesManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

/**
 * GeminiProcessor — Context-aware Gemini 2.0 Flash integration for natural TTS.
 *
 * V2 enhancements:
 * - Context-aware prompting with rolling history, face names, OCR text
 * - Adaptive rate limiting based on TTSMode
 * - Vision fallback: raw camera image sent to Gemini when local ML is insufficient
 * - Rule-based fallback for offline use
 * - Stores last description for contextual continuity
 */
object GeminiProcessor {

    private const val TAG = "GeminiProcessor"
    private const val ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.0-flash:generateContent"
    private const val TIMEOUT_MS = 5_000

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var lastCallMs = 0L
    private var lastLabelSet: Set<String> = emptySet()

    /** Last generated description — used for contextual continuity. */
    var lastDescription: String? = null
        private set

    // ── TTS Mode ──────────────────────────────────────────────────────────────

    enum class TTSMode {
        STANDARD,        // Normal periodic update (8s min interval)
        SCENE_CHANGE,    // Scene just changed — richer description (3s min)
        HIGH_PRIORITY,   // Traffic light, stop sign — immediate (no rate limit)
        VISION_FALLBACK  // Send full image to Gemini (10s min)
    }

    // ── Context Window ────────────────────────────────────────────────────────

    data class ContextWindow(
        val recentDetections: List<Map<String, Any>> = emptyList(),
        val activeFaces: List<String> = emptyList(),
        val recentOcrTexts: List<String> = emptyList(),
        val sceneChangeCount: Int = 0,
        val lastSceneDescription: String? = null,
        val isNewScene: Boolean = false
    )

    // ── System Prompts ────────────────────────────────────────────────────────

    private val SYSTEM_PROMPT = """
        You are assisting a blind person. Describe the following detected scene concisely in 1-2 sentences as if speaking to them. Use directional cues (left, right, ahead). Be specific about proximity.
        Respond with ONLY the spoken description, no preamble.
    """.trimIndent()

    private val CONTEXTUAL_SYSTEM_PROMPT = """
        You are an AI assistant for a blind person wearing smart glasses.
        Describe what they are experiencing in 1-2 natural sentences.
        Rules:
        - Use directional cues: left, right, ahead
        - Mention people by name if recognized
        - Read any visible text naturally (signs, labels, screens)
        - Be concise but informative
        - If scene hasn't changed much, just mention what's new
        - For high-priority items (traffic lights, stop signs), lead with those
        - Sound natural and conversational, not robotic
        - Respond with ONLY the spoken description, no preamble or quotes
    """.trimIndent()

    // ── Rate Limiting ─────────────────────────────────────────────────────────

    private fun getMinIntervalMs(mode: TTSMode): Long = when (mode) {
        TTSMode.HIGH_PRIORITY -> 0L
        TTSMode.SCENE_CHANGE -> 3_000L
        TTSMode.STANDARD -> 8_000L
        TTSMode.VISION_FALLBACK -> 10_000L
    }

    // ── V2: Context-Aware TTS Generation ──────────────────────────────────────

    /**
     * Generate context-aware natural language TTS from the unified pipeline.
     *
     * @param detectionsJson Raw JSON array of detections from Pi
     * @param faces Currently visible face names
     * @param ocrTexts Currently visible text strings
     * @param contextWindow Rolling context window for Gemini prompt
     * @param bitmap Optional camera image for VISION_FALLBACK mode
     * @param mode TTS priority mode (affects rate limiting and prompt)
     * @param context Android context
     * @return Natural language TTS text, or null if rate-limited/failed
     */
    suspend fun generateContextualTTS(
        detectionsJson: String,
        faces: List<String> = emptyList(),
        ocrTexts: List<String> = emptyList(),
        contextWindow: ContextWindow = ContextWindow(),
        bitmap: Bitmap? = null,
        mode: TTSMode = TTSMode.STANDARD,
        context: Context
    ): String? {
        val now = System.currentTimeMillis()

        // Rate limiting based on mode
        val minInterval = getMinIntervalMs(mode)
        if (now - lastCallMs < minInterval) {
            Log.d(TAG, "Rate limited ($mode, ${now - lastCallMs}ms < ${minInterval}ms)")
            return null
        }

        // Get API key
        val apiKey = getApiKey(context)
        if (apiKey.isNullOrBlank()) {
            Log.d(TAG, "No Gemini API key — falling back to rule-based")
            return generateRuleBasedTTS(detectionsJson, faces, ocrTexts)
        }

        lastCallMs = now

        return withTimeoutOrNull(TIMEOUT_MS.toLong()) {
            try {
                val prompt = buildContextPrompt(detectionsJson, faces, ocrTexts, contextWindow, mode)
                val result = callGeminiV2(apiKey, prompt, bitmap, mode, context)
                if (result != null) {
                    lastDescription = result
                }
                result
            } catch (e: Exception) {
                Log.e(TAG, "Gemini contextual call failed: ${e.message}")
                null
            }
        }
    }

    /**
     * Build a rich context-aware prompt for Gemini.
     */
    private fun buildContextPrompt(
        detectionsJson: String,
        faces: List<String>,
        ocrTexts: List<String>,
        contextWindow: ContextWindow,
        mode: TTSMode
    ): String {
        val sb = StringBuilder()

        // Current detections
        sb.append("Current detections: $detectionsJson\n")

        // People
        if (faces.isNotEmpty()) {
            sb.append("People visible: ${faces.joinToString(", ")}\n")
        }

        // Text in scene
        if (ocrTexts.isNotEmpty()) {
            sb.append("Text visible: ${ocrTexts.joinToString(" | ")}\n")
        }

        // Context from recent history
        if (contextWindow.lastSceneDescription != null) {
            sb.append("Previous description: ${contextWindow.lastSceneDescription}\n")
        }

        if (contextWindow.isNewScene) {
            sb.append("NOTE: The scene just changed. Give a fresh full description.\n")
        }

        // Mode-specific instructions
        when (mode) {
            TTSMode.HIGH_PRIORITY -> sb.append("PRIORITY: Focus on traffic lights, stop signs, or immediate hazards.\n")
            TTSMode.VISION_FALLBACK -> sb.append("Describe the image in detail since local detection was limited.\n")
            TTSMode.SCENE_CHANGE -> sb.append("New scene detected. Describe what's different.\n")
            else -> {} // Standard mode, no extra instruction
        }

        return sb.toString()
    }

    /**
     * V2 Gemini API call with contextual system prompt and optional image.
     */
    private suspend fun callGeminiV2(
        apiKey: String,
        userPrompt: String,
        bitmap: Bitmap?,
        mode: TTSMode,
        context: Context
    ): String? = withContext(Dispatchers.IO) {
        val url = URL("$ENDPOINT?key=$apiKey")
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.setRequestProperty("Content-Type", "application/json")
        conn.connectTimeout = TIMEOUT_MS
        conn.readTimeout = TIMEOUT_MS
        conn.doOutput = true

        val parts = JSONArray()
        parts.put(JSONObject().put("text", "$CONTEXTUAL_SYSTEM_PROMPT\n\n$userPrompt"))

        // Include image for VISION_FALLBACK mode
        if (mode == TTSMode.VISION_FALLBACK && bitmap != null) {
            val baos = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 60, baos)
            val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            parts.put(JSONObject().apply {
                put("inline_data", JSONObject().apply {
                    put("mime_type", "image/jpeg")
                    put("data", b64)
                })
            })
        }

        val requestBody = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().put("parts", parts)))
        }

        try {
            val writer = OutputStreamWriter(conn.outputStream)
            writer.write(requestBody.toString())
            writer.flush()
            writer.close()

            val responseCode = conn.responseCode
            if (responseCode != 200) {
                val errorBody = conn.errorStream?.bufferedReader()?.readText() ?: "No error body"
                Log.e(TAG, "Gemini HTTP $responseCode: $errorBody")
                return@withContext null
            }

            val response = conn.inputStream.bufferedReader().readText()
            val responseJson = JSONObject(response)
            val candidates = responseJson.optJSONArray("candidates")
            val text = candidates?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?.optJSONObject(0)
                ?.optString("text")

            text?.trim()
        } finally {
            conn.disconnect()
        }
    }

    // ── Rule-Based Fallback (Offline) ─────────────────────────────────────────

    /**
     * Generate simple rule-based TTS when Gemini is unavailable (no internet, no API key).
     */
    fun generateRuleBasedTTS(
        detectionsJson: String,
        faces: List<String> = emptyList(),
        ocrTexts: List<String> = emptyList()
    ): String? {
        val sb = StringBuilder()

        // Parse detections
        try {
            val arr = JSONArray(detectionsJson)
            if (arr.length() == 0 && faces.isEmpty() && ocrTexts.isEmpty()) return null

            // High-priority items first
            for (i in 0 until arr.length()) {
                val det = arr.getJSONObject(i)
                val label = det.optString("label", "")
                val dir = det.optString("direction", "ahead")
                val prox = det.optString("proximity", "nearby")

                when (label) {
                    "traffic light" -> {
                        val color = det.optString("traffic_light_color", "")
                        sb.append("Traffic light ahead${if (color.isNotBlank()) ", $color" else ""}. ")
                    }
                    "stop sign" -> sb.append("Stop sign to the $dir. ")
                    "person" -> {
                        // Check if we have a face name
                        if (faces.isNotEmpty()) {
                            sb.append("${faces.first()} $prox to the $dir. ")
                        } else {
                            sb.append("Person $prox to the $dir. ")
                        }
                    }
                }
            }

            // Other detections
            if (sb.isEmpty()) {
                val topDets = (0 until arr.length().coerceAtMost(2)).map { arr.getJSONObject(it) }
                for (det in topDets) {
                    val label = det.optString("label", "object")
                    val dir = det.optString("direction", "ahead")
                    val prox = det.optString("proximity", "nearby")
                    sb.append("${label.replaceFirstChar { it.uppercaseChar() }} $prox to the $dir. ")
                }
            }
        } catch (_: Exception) {}

        // Add face names not already mentioned
        if (faces.isNotEmpty() && !sb.contains(faces.first())) {
            sb.append("${faces.first()} is nearby. ")
        }

        // Add OCR text
        if (ocrTexts.isNotEmpty()) {
            val text = ocrTexts.first().take(100)
            sb.append("Text reads: $text. ")
        }

        val result = sb.toString().trim()
        return if (result.isNotBlank()) result else null
    }

    // ── Legacy API (backward compatible) ──────────────────────────────────────

    /**
     * Legacy scene description method. Kept for backward compatibility.
     * New code should use [generateContextualTTS].
     */
    suspend fun describeScene(
        detectionsJson: String,
        knownFaces: List<String> = emptyList(),
        bitmap: Bitmap? = null,
        context: Context
    ): String? {
        val now = System.currentTimeMillis()
        if (now - lastCallMs < 8_000L) return null

        val currentLabels = try {
            val arr = JSONArray(detectionsJson)
            (0 until arr.length()).map { arr.getJSONObject(it).optString("label", "") }.toSortedSet()
        } catch (e: Exception) { emptySet() }

        if (currentLabels == lastLabelSet && currentLabels.isNotEmpty()) return null

        val apiKey = getApiKey(context) ?: return null
        lastCallMs = now
        lastLabelSet = currentLabels

        return withTimeoutOrNull(TIMEOUT_MS.toLong()) {
            try {
                callGeminiLegacy(apiKey, detectionsJson, knownFaces, bitmap, context)
            } catch (e: Exception) {
                Log.e(TAG, "Gemini call failed: ${e.message}")
                null
            }
        }
    }

    private suspend fun callGeminiLegacy(
        apiKey: String,
        detectionsJson: String,
        knownFaces: List<String>,
        bitmap: Bitmap?,
        context: Context
    ): String? = withContext(Dispatchers.IO) {
        val url = URL("$ENDPOINT?key=$apiKey")
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.setRequestProperty("Content-Type", "application/json")
        conn.connectTimeout = TIMEOUT_MS
        conn.readTimeout = TIMEOUT_MS
        conn.doOutput = true

        val facesStr = if (knownFaces.isEmpty()) "none" else knownFaces.joinToString(", ")
        val userPrompt = "Detections: $detectionsJson\nKnown faces in scene: $facesStr"

        val parts = JSONArray()
        parts.put(JSONObject().put("text", "$SYSTEM_PROMPT\n\n$userPrompt"))

        val prefs = PreferencesManager.getInstance(context)
        val imageEnabled = prefs.geminiImageEnabled.first()
        if (imageEnabled && bitmap != null) {
            val baos = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 60, baos)
            val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            parts.put(JSONObject().apply {
                put("inline_data", JSONObject().apply {
                    put("mime_type", "image/jpeg")
                    put("data", b64)
                })
            })
        }

        val requestBody = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().put("parts", parts)))
        }

        try {
            val writer = OutputStreamWriter(conn.outputStream)
            writer.write(requestBody.toString())
            writer.flush()
            writer.close()

            val responseCode = conn.responseCode
            if (responseCode != 200) {
                val errorBody = conn.errorStream?.bufferedReader()?.readText() ?: "No error body"
                Log.e(TAG, "Gemini HTTP $responseCode: $errorBody")
                return@withContext null
            }

            val response = conn.inputStream.bufferedReader().readText()
            val responseJson = JSONObject(response)
            val candidates = responseJson.optJSONArray("candidates")
            candidates?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?.optJSONObject(0)
                ?.optString("text")?.trim()
        } finally {
            conn.disconnect()
        }
    }

    // ── Voice Agent Mode (Audio + Tools) ──────────────────────────────────────

    data class AgentResponse(
        val text: String?,
        val audioBase64: String?,
        val functionName: String?,
        val functionArgs: JSONObject?
    )

    suspend fun callGeminiVoiceAgent(
        apiKey: String,
        userPrompt: String,
        bitmap: Bitmap?,
        contextWindow: ContextWindow,
        context: Context
    ): AgentResponse? = withContext(Dispatchers.IO) {
        val url = URL("$ENDPOINT?key=$apiKey")
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.setRequestProperty("Content-Type", "application/json")
        conn.connectTimeout = 8000
        conn.readTimeout = 15000
        conn.doOutput = true

        val parts = JSONArray()
        // Include scene context
        val contextStr = buildContextPrompt("[]", contextWindow.activeFaces, contextWindow.recentOcrTexts, contextWindow, TTSMode.STANDARD)
        parts.put(JSONObject().put("text", "Context:\n${contextStr}\n\nUser command: $userPrompt"))

        if (bitmap != null) {
            val baos = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 60, baos)
            val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            parts.put(JSONObject().apply {
                put("inline_data", JSONObject().apply {
                    put("mime_type", "image/jpeg")
                    put("data", b64)
                })
            })
        }

        // Tools for controlling app settings
        val tools = JSONArray().put(JSONObject().apply {
            put("function_declarations", JSONArray().apply {
                put(JSONObject().apply {
                    put("name", "set_inference_speed")
                    put("description", "Changes the AI inference speed/delay. A lower delay means faster inference but more battery use.")
                    put("parameters", JSONObject().apply {
                        put("type", "OBJECT")
                        put("properties", JSONObject().apply {
                            put("delay", JSONObject().apply {
                                put("type", "NUMBER")
                                put("description", "Delay in seconds. Fast = 0.05, Normal = 0.5, Slow = 1.0 or 2.0")
                            })
                        })
                        put("required", JSONArray().put("delay"))
                    })
                })
                put(JSONObject().apply {
                    put("name", "toggle_edge_inference")
                    put("description", "Turns the local edge device object detection on or off.")
                    put("parameters", JSONObject().apply {
                        put("type", "OBJECT")
                        put("properties", JSONObject().apply {
                            put("enabled", JSONObject().apply {
                                put("type", "BOOLEAN")
                                put("description", "true to enable, false to disable")
                            })
                        })
                        put("required", JSONArray().put("enabled"))
                    })
                })
            })
        })

        val requestBody = JSONObject().apply {
            put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", 
                "You are EchoVision, a helpful AI assistant for a blind person wearing smart glasses. You can see through their glasses camera. Answer their commands naturally and concisely. You can also change their app settings using tools if requested."))))
            put("contents", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", parts)
            }))
            put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("AUDIO")))
            put("tools", tools)
        }

        try {
            val writer = OutputStreamWriter(conn.outputStream)
            writer.write(requestBody.toString())
            writer.flush()
            writer.close()

            if (conn.responseCode != 200) {
                val errorBody = conn.errorStream?.bufferedReader()?.readText() ?: "No error body"
                Log.e(TAG, "Gemini Agent HTTP ${conn.responseCode}: $errorBody")
                return@withContext null
            }

            val responseJson = JSONObject(conn.inputStream.bufferedReader().readText())
            val candidates = responseJson.optJSONArray("candidates")
            val partsArr = candidates?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")

            var text: String? = null
            var audioBase64: String? = null
            var funcName: String? = null
            var funcArgs: JSONObject? = null

            if (partsArr != null) {
                for (i in 0 until partsArr.length()) {
                    val part = partsArr.getJSONObject(i)
                    if (part.has("text")) text = part.getString("text")
                    if (part.has("inlineData")) {
                        val inlineData = part.getJSONObject("inlineData")
                        if (inlineData.optString("mimeType").startsWith("audio")) {
                            audioBase64 = inlineData.getString("data")
                        }
                    }
                    if (part.has("functionCall")) {
                        val call = part.getJSONObject("functionCall")
                        funcName = call.getString("name")
                        funcArgs = call.getJSONObject("args")
                    }
                }
            }
            AgentResponse(text, audioBase64, funcName, funcArgs)
        } finally {
            conn.disconnect()
        }
    }

    // ── API Key Management ────────────────────────────────────────────────────

    private fun getApiKey(context: Context): String? {
        try {
            val field = Class.forName("com.platinumoon.echovision.BuildConfig")
                .getDeclaredField("GEMINI_API_KEY")
            val value = field.get(null) as? String
            if (!value.isNullOrBlank() && value != "null") return value
        } catch (_: Exception) {}

        return try {
            PreferencesManager.getInstance(context).getGeminiApiKey()
        } catch (_: Exception) { null }
    }

    fun saveApiKey(context: Context, key: String) {
        PreferencesManager.getInstance(context).saveGeminiApiKey(key)
    }
}
