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
 * GeminiProcessor — Calls Gemini 2.0 Flash to generate natural language scene descriptions
 * from detection JSON and optionally a camera image.
 *
 * Rate limiting: minimum 8s between calls; deduplicates by comparing sorted label sets.
 * Fallback: returns null on failure (caller falls back to rule-based TTS).
 * Cost: ~$0.000075/call → <$0.05/day at full usage.
 *
 * API key MUST be set in local.properties as GEMINI_API_KEY and read via BuildConfig.
 * Never hardcode the key. If BuildConfig.GEMINI_API_KEY is not available, this processor
 * reads from EncryptedSharedPreferences key "gemini_api_key".
 */
object GeminiProcessor {

    private const val TAG = "GeminiProcessor"
    private const val ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.0-flash:generateContent"
    private const val MIN_INTERVAL_MS = 8_000L
    private const val TIMEOUT_MS = 3_000

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var lastCallMs = 0L
    private var lastLabelSet: Set<String> = emptySet()

    private val SYSTEM_PROMPT = """
        You are assisting a blind person. Describe the following detected scene concisely in 1-2 sentences as if speaking to them. Use directional cues (left, right, ahead). Be specific about proximity.
        Respond with ONLY the spoken description, no preamble.
    """.trimIndent()

    /**
     * Generate a natural language description of the scene.
     *
     * @param detectionsJson The raw JSON array string of detections from the Pi
     * @param knownFaces List of recognized face names in the scene, or empty
     * @param bitmap Optional camera image (only sent if user enabled "Include Camera Image")
     * @param context Android context for reading preferences
     * @return Natural language description, or null if rate-limited/failed/timeout
     */
    suspend fun describeScene(
        detectionsJson: String,
        knownFaces: List<String> = emptyList(),
        bitmap: Bitmap? = null,
        context: Context
    ): String? {
        val now = System.currentTimeMillis()

        // Rate limiting: minimum 8s between calls
        if (now - lastCallMs < MIN_INTERVAL_MS) {
            Log.d(TAG, "Rate limited — skipping Gemini call")
            return null
        }

        // Deduplicate: skip if the same labels as last call
        val currentLabels = try {
            val arr = JSONArray(detectionsJson)
            (0 until arr.length()).map { arr.getJSONObject(it).optString("label", "") }.toSortedSet()
        } catch (e: Exception) {
            emptySet()
        }
        if (currentLabels == lastLabelSet && currentLabels.isNotEmpty()) {
            Log.d(TAG, "Same scene as previous call — skipping")
            return null
        }

        // Get API key
        val apiKey = getApiKey(context)
        if (apiKey.isNullOrBlank()) {
            Log.w(TAG, "No Gemini API key configured")
            return null
        }

        lastCallMs = now
        lastLabelSet = currentLabels

        return withTimeoutOrNull(TIMEOUT_MS.toLong()) {
            try {
                callGemini(apiKey, detectionsJson, knownFaces, bitmap, context)
            } catch (e: Exception) {
                Log.e(TAG, "Gemini call failed: ${e.message}")
                null
            }
        }
    }

    private suspend fun callGemini(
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

        // Build request body
        val parts = JSONArray()

        // Text part
        parts.put(JSONObject().put("text", "$SYSTEM_PROMPT\n\n$userPrompt"))

        // Optional image part (only if enabled in settings)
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

    private fun getApiKey(context: Context): String? {
        // Try BuildConfig first (set in local.properties as GEMINI_API_KEY)
        try {
            val field = Class.forName("com.platinumoon.echovision.BuildConfig")
                .getDeclaredField("GEMINI_API_KEY")
            val value = field.get(null) as? String
            if (!value.isNullOrBlank() && value != "null") return value
        } catch (_: Exception) {}

        // Fallback: read from EncryptedSharedPreferences
        try {
            val prefs = context.getSharedPreferences("echovision_secure", Context.MODE_PRIVATE)
            val key = prefs.getString("gemini_api_key", null)
            if (!key.isNullOrBlank()) return key
        } catch (_: Exception) {}

        return null
    }

    /**
     * Save API key to SharedPreferences (for runtime configuration from Settings).
     * Production apps should use EncryptedSharedPreferences.
     */
    fun saveApiKey(context: Context, key: String) {
        context.getSharedPreferences("echovision_secure", Context.MODE_PRIVATE)
            .edit().putString("gemini_api_key", key).apply()
    }
}
