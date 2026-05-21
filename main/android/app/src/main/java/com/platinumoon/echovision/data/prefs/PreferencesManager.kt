package com.platinumoon.echovision.data.prefs

import android.content.Context
import android.content.SharedPreferences
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "echovision_prefs")

object PreferenceKeys {
    // Note: DEVICE_SECRET and DEVICE_ID are now handled by EncryptedSharedPreferences
    val LANGUAGE         = stringPreferencesKey("language")       // "en" | "hi"
    val TTS_SPEECH_RATE  = floatPreferencesKey("tts_speech_rate")  // 0.5–2.0
    val TTS_PITCH        = floatPreferencesKey("tts_pitch")
    val SYNC_ON_CHARGING = booleanPreferencesKey("sync_on_charging")
    val PAIRED_DEVICE_ID = stringPreferencesKey("paired_device_id")
    val VOLUME           = intPreferencesKey("volume")               // 0–100
    val INFERENCE_DELAY  = floatPreferencesKey("inference_delay")    // 0.01–2.0
    val INFERENCE_MODEL  = stringPreferencesKey("inference_model")   // "yolox" | "mobilenet_v3_large" | "rf_detr"
    val EDGE_INFERENCE_ENABLED = booleanPreferencesKey("edge_inference_enabled")
    val GEMINI_NLD_ENABLED    = booleanPreferencesKey("gemini_nld_enabled")
    val GEMINI_IMAGE_ENABLED  = booleanPreferencesKey("gemini_image_enabled")
    val LOCAL_LLM_ENABLED     = booleanPreferencesKey("local_llm_enabled")
    val VERBOSE_LOGGING       = booleanPreferencesKey("verbose_logging")
    /** When true the ReinforcementEngine auto-tunes face recognition parameters. */
    val REINFORCEMENT_ENGINE_ENABLED = booleanPreferencesKey("reinforcement_engine_enabled")
    // ── OCR / Document Scanner ────────────────────────────────────────────
    /** Enable automatic OCR from Pi camera frames (edge triggers when text is detected). */
    val AUTO_OCR_ENABLED = booleanPreferencesKey("auto_ocr_enabled")
    /** How often to check for text on Pi frames (every N-th frame, default 5). */
    val OCR_SCAN_INTERVAL = intPreferencesKey("ocr_scan_interval")
    /** OCR script selection: "latin", "devanagari", "auto". */
    val OCR_SCRIPT = stringPreferencesKey("ocr_script")
    /** TTS announcement verbosity: "minimal", "normal", "verbose". */
    val ANNOUNCEMENT_VERBOSITY = stringPreferencesKey("announcement_verbosity")
    /** Auto-OCR scanned document pages. */
    val DOC_SCANNER_AUTO_OCR = booleanPreferencesKey("doc_scanner_auto_ocr")
    /** Inference mode: "edge" | "mixed_smart" | "mixed_fixed" | "android" */
    val INFERENCE_MODE = stringPreferencesKey("inference_mode")
}

class PreferencesManager(private val context: Context) {

    private val ds = context.dataStore
    
    // Encrypted SharedPreferences for sensitive data
    private val masterKey = MasterKey.Builder(context)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()

    private val securePrefs: SharedPreferences = EncryptedSharedPreferences.create(
        context,
        "secret_shared_prefs",
        masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    // ── Generic read/write ────────────────────────────────────────────────────
    fun <T> observe(key: Preferences.Key<T>, default: T): Flow<T> =
        ds.data.catch { e ->
            if (e is IOException) emit(emptyPreferences()) else throw e
        }.map { it[key] ?: default }

    suspend fun <T> set(key: Preferences.Key<T>, value: T) {
        ds.edit { it[key] = value }
    }

    suspend fun <T> get(key: Preferences.Key<T>, default: T): T {
        var result = default
        ds.data.catch { emit(emptyPreferences()) }.collect { result = it[key] ?: default }
        return result
    }

    // ── Convenience accessors ────────────────────────────────────────────────
    val language: Flow<String>     = observe(PreferenceKeys.LANGUAGE, "en")
    val ttsRate: Flow<Float>       = observe(PreferenceKeys.TTS_SPEECH_RATE, 1.0f)
    val ttsPitch: Flow<Float>      = observe(PreferenceKeys.TTS_PITCH, 1.0f)
    val syncOnCharging: Flow<Boolean> = observe(PreferenceKeys.SYNC_ON_CHARGING, true)
    val pairedDeviceId: Flow<String>  = observe(PreferenceKeys.PAIRED_DEVICE_ID, "")
    val volume: Flow<Int>           = observe(PreferenceKeys.VOLUME, 50)
    val inferenceDelay: Flow<Float> = observe(PreferenceKeys.INFERENCE_DELAY, 0.05f)
    val inferenceModel: Flow<String>      = observe(PreferenceKeys.INFERENCE_MODEL, "yolo11n_float16")
    val edgeInferenceEnabled: Flow<Boolean> = observe(PreferenceKeys.EDGE_INFERENCE_ENABLED, true)
    val geminiNldEnabled: Flow<Boolean>   = observe(PreferenceKeys.GEMINI_NLD_ENABLED, false)
    val geminiImageEnabled: Flow<Boolean> = observe(PreferenceKeys.GEMINI_IMAGE_ENABLED, false)
    val localLlmEnabled: Flow<Boolean>    = observe(PreferenceKeys.LOCAL_LLM_ENABLED, true)
    val verboseLogging: Flow<Boolean>     = observe(PreferenceKeys.VERBOSE_LOGGING, false)
    val reinforcementEngineEnabled: Flow<Boolean> = observe(PreferenceKeys.REINFORCEMENT_ENGINE_ENABLED, false)

    // ── OCR / Document Scanner ────────────────────────────────────────────
    val autoOcrEnabled: Flow<Boolean> = observe(PreferenceKeys.AUTO_OCR_ENABLED, true)
    val ocrScanInterval: Flow<Int> = observe(PreferenceKeys.OCR_SCAN_INTERVAL, 5)
    val ocrScript: Flow<String> = observe(PreferenceKeys.OCR_SCRIPT, "latin")
    val announcementVerbosity: Flow<String> = observe(PreferenceKeys.ANNOUNCEMENT_VERBOSITY, "normal")
    val docScannerAutoOcr: Flow<Boolean> = observe(PreferenceKeys.DOC_SCANNER_AUTO_OCR, true)
    /** Inference mode: "edge" | "mixed_smart" | "mixed_fixed" | "android" */
    val inferenceMode: Flow<String> = observe(PreferenceKeys.INFERENCE_MODE, "mixed_smart")

    // Secure Preferences Observers
    val deviceSecret: Flow<String> = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
            if (key == "device_secret") trySend(prefs.getString("device_secret", "") ?: "")
        }
        securePrefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(securePrefs.getString("device_secret", "") ?: "")
        awaitClose { securePrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    suspend fun saveSecret(secret: String, deviceId: String) {
        securePrefs.edit()
            .putString("device_secret", secret)
            .putString("device_id", deviceId)
            .apply()
        ds.edit {
            it[PreferenceKeys.PAIRED_DEVICE_ID] = deviceId
        }
    }

    // ── Gemini API key (encrypted) ───────────────────────────────────────────
    /** Store the Gemini API key in EncryptedSharedPreferences. */
    fun saveGeminiApiKey(key: String) {
        securePrefs.edit().putString("gemini_api_key", key).apply()
    }

    /** Retrieve the Gemini API key from EncryptedSharedPreferences. */
    fun getGeminiApiKey(): String? {
        val v = securePrefs.getString("gemini_api_key", null)
        return if (v.isNullOrBlank()) null else v
    }

    suspend fun forgetDevice() {
        securePrefs.edit()
            .remove("device_secret")
            .remove("device_id")
            .apply()
        ds.edit {
            it.remove(PreferenceKeys.PAIRED_DEVICE_ID)
        }
    }

    suspend fun updateFromPiSettings(data: Map<String, Any?>) {
        ds.edit { prefs ->
            (data["volume"] as? Number)?.let { prefs[PreferenceKeys.VOLUME] = it.toInt() }
            (data["inference_delay"] as? Number)?.let { prefs[PreferenceKeys.INFERENCE_DELAY] = it.toFloat() }
            (data["inference_model"] as? String)?.let { prefs[PreferenceKeys.INFERENCE_MODEL] = it }
            (data["language"] as? String)?.let { prefs[PreferenceKeys.LANGUAGE] = it }
            (data["inference_running"] as? Boolean)?.let { prefs[PreferenceKeys.EDGE_INFERENCE_ENABLED] = it }
        }
    }

    companion object {
        @Volatile private var INSTANCE: PreferencesManager? = null
        fun getInstance(ctx: Context): PreferencesManager =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: PreferencesManager(ctx.applicationContext).also { INSTANCE = it }
            }
    }
}
