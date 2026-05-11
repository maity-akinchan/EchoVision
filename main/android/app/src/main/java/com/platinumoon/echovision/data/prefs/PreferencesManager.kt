package com.platinumoon.echovision.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "echovision_prefs")

object PreferenceKeys {
    val DEVICE_SECRET    = stringPreferencesKey("device_secret")
    val DEVICE_ID        = stringPreferencesKey("device_id")
    val LANGUAGE         = stringPreferencesKey("language")       // "en" | "hi"
    val TTS_SPEECH_RATE  = floatPreferencesKey("tts_speech_rate")  // 0.5–2.0
    val TTS_PITCH        = floatPreferencesKey("tts_pitch")
    val SYNC_ON_CHARGING = booleanPreferencesKey("sync_on_charging")
    val PAIRED_DEVICE_ID = stringPreferencesKey("paired_device_id")
    // BUG 3 FIX: New keys for settings that were previously not persisted
    val VOLUME           = intPreferencesKey("volume")               // 0–100
    val INFERENCE_DELAY  = floatPreferencesKey("inference_delay")    // 0.01–2.0
    // Feature 1: Model selection
    val INFERENCE_MODEL  = stringPreferencesKey("inference_model")   // "yolox" | "mobilenet_v3_large" | "rf_detr"
    val EDGE_INFERENCE_ENABLED = booleanPreferencesKey("edge_inference_enabled")
    // Feature 3: Gemini connected intelligence
    val GEMINI_NLD_ENABLED    = booleanPreferencesKey("gemini_nld_enabled")
    val GEMINI_IMAGE_ENABLED  = booleanPreferencesKey("gemini_image_enabled")
}

class PreferencesManager(private val context: Context) {

    private val ds = context.dataStore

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
    val deviceSecret: Flow<String> = observe(PreferenceKeys.DEVICE_SECRET, "")
    val language: Flow<String>     = observe(PreferenceKeys.LANGUAGE, "en")
    val ttsRate: Flow<Float>       = observe(PreferenceKeys.TTS_SPEECH_RATE, 1.0f)
    val ttsPitch: Flow<Float>      = observe(PreferenceKeys.TTS_PITCH, 1.0f)
    val syncOnCharging: Flow<Boolean> = observe(PreferenceKeys.SYNC_ON_CHARGING, true)
    val pairedDeviceId: Flow<String>  = observe(PreferenceKeys.PAIRED_DEVICE_ID, "")
    // BUG 3 FIX: Persistent flows for volume and inference delay
    val volume: Flow<Int>           = observe(PreferenceKeys.VOLUME, 50)
    val inferenceDelay: Flow<Float> = observe(PreferenceKeys.INFERENCE_DELAY, 0.05f)
    // Feature 1
    val inferenceModel: Flow<String>      = observe(PreferenceKeys.INFERENCE_MODEL, "yolox")
    val edgeInferenceEnabled: Flow<Boolean> = observe(PreferenceKeys.EDGE_INFERENCE_ENABLED, true)
    // Feature 3
    val geminiNldEnabled: Flow<Boolean>   = observe(PreferenceKeys.GEMINI_NLD_ENABLED, false)
    val geminiImageEnabled: Flow<Boolean> = observe(PreferenceKeys.GEMINI_IMAGE_ENABLED, false)

    suspend fun saveSecret(secret: String, deviceId: String) {
        ds.edit {
            it[PreferenceKeys.DEVICE_SECRET]    = secret
            it[PreferenceKeys.DEVICE_ID]        = deviceId
            it[PreferenceKeys.PAIRED_DEVICE_ID] = deviceId
        }
    }

    suspend fun forgetDevice() {
        ds.edit {
            it.remove(PreferenceKeys.DEVICE_SECRET)
            it.remove(PreferenceKeys.DEVICE_ID)
            it.remove(PreferenceKeys.PAIRED_DEVICE_ID)
        }
    }

    /**
     * BUG 3 FIX: Bulk update from Pi connect_ack settings payload.
     * Syncs local preferences with what the Pi actually has configured.
     */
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
