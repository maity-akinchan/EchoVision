package com.platinumoon.echovision.ml

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.speech.tts.TextToSpeech
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.support.common.FileUtil
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.Locale
import kotlin.math.sqrt
import com.google.android.gms.tasks.Tasks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.security.MessageDigest

private const val TAG = "FaceRecognitionEngine"

class FaceRecognitionEngine(
    private val context: Context,
    initialLocale: Locale = Locale.US,
    private val onNativeSpeak: ((String) -> Unit)? = null
) : TextToSpeech.OnInitListener {

    private val prefs  = context.getSharedPreferences("registered_faces", Context.MODE_PRIVATE)
    private var tts: TextToSpeech? = null
    private var ttsLocale: Locale  = initialLocale
    private var ttsReady           = false

    private val faceDetector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
            .setMinFaceSize(0.15f)
            .build()
    )

    private var tflite: Interpreter? = null
    private val registeredFaces = java.util.concurrent.ConcurrentHashMap<String, List<FloatArray>>()

    var lastUnrecognizedEmbedding: FloatArray? = null
    var lastUnrecognizedDirection: String = "center"

    private val isProcessing = java.util.concurrent.atomic.AtomicBoolean(false)
    private var processingJob: kotlinx.coroutines.Job? = null
    private var lastSpokenIdentity = ""
    private var lastSpokenTime = 0L
    private val SIMILARITY_THRESHOLD = 0.82f
    private val MIN_FACE_SIZE = 80

    init {
        tts = TextToSpeech(context, this)
        Thread {
            validateAssetsAndLoadModel()
            loadRegisteredFaces()
        }.start()
    }

    override fun onInit(status: Int) {
        ttsReady = status == TextToSpeech.SUCCESS
        if (ttsReady) {
            applyTtsLocale(ttsLocale)
        }
    }

    private fun applyTtsLocale(locale: Locale) {
        try {
            val result = tts?.setLanguage(locale)
            if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                Log.w(TAG, "TTS locale $locale not supported — falling back to US English")
                tts?.setLanguage(Locale.US)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to apply TTS locale", e)
            ttsReady = false
        }
    }

    fun setLanguage(locale: Locale) {
        ttsLocale = locale
        if (ttsReady) applyTtsLocale(locale)
    }

    fun setSpeechRate(rate: Float) {
        try { tts?.setSpeechRate(rate.coerceIn(0.5f, 2.0f)) } catch (e: Exception) { Log.e(TAG, "Failed to set speech rate", e) }
    }
    fun setPitch(pitch: Float) {
        try { tts?.setPitch(pitch.coerceIn(0.5f, 2.0f)) } catch (e: Exception) { Log.e(TAG, "Failed to set pitch", e) }
    }

    // ── Model loading & Validation ────────────────────────────────────────────
    private fun validateAssetsAndLoadModel() {
        val assetName = "facenet.tflite"
        // 1. Asset existence and length check
        var assetExists = false
        try {
            context.assets.open(assetName).use { it.close(); assetExists = true }
        } catch (e: Exception) {
            throw IllegalStateException("Required ML asset $assetName is missing", e)
        }
        require(assetExists) { "Required ML asset $assetName is missing" }

        // 2. Load model
        try {
            val buf = FileUtil.loadMappedFile(context, assetName)
            tflite = Interpreter(buf)
            Log.d(TAG, "$assetName loaded successfully")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load $assetName: ${e.message}")
            throw IllegalStateException("Fatal initialization failure: Could not load $assetName", e)
        }
    }

    private fun loadRegisteredFaces() {
        prefs.all.forEach { (name, value) ->
            if (value is String) {
                try {
                    val samples = value.split(";").mapNotNull { sample ->
                        try {
                            sample.split(",").map { it.toFloat() }.toFloatArray()
                        } catch (_: Exception) { null }
                    }
                    if (samples.isNotEmpty()) {
                        registeredFaces[name] = samples
                    }
                } catch (_: Exception) {}
            }
        }
    }

    fun registerLastFace(name: String): Boolean {
        val emb = lastUnrecognizedEmbedding ?: return false
        val existing = registeredFaces[name] ?: emptyList()
        val updated = (existing + emb).takeLast(3)
        registeredFaces[name] = updated
        prefs.edit().putString(name, updated.joinToString(";") { it.joinToString(",") }).apply()
        return true
    }

    fun deleteRegisteredFace(name: String) {
        registeredFaces.remove(name)
        prefs.edit().remove(name).apply()
    }

    fun listRegisteredFaces(): List<String> = registeredFaces.keys.toList()

    /** Returns how many samples are stored for a given face. */
    fun getSampleCount(name: String): Int = registeredFaces[name]?.size ?: 0

    // ── Image processing ──────────────────────────────────────────────────────
    fun processImage(bitmap: Bitmap, direction: String = "center") {
        if (isProcessing.getAndSet(true)) {
            bitmap.recycle()
            return
        }

        var processedBitmap = bitmap
        if (processedBitmap.width < 32 || processedBitmap.height < 32) {
            val newWidth = processedBitmap.width.coerceAtLeast(32)
            val newHeight = processedBitmap.height.coerceAtLeast(32)
            processedBitmap = Bitmap.createScaledBitmap(processedBitmap, newWidth, newHeight, true)
            if (processedBitmap !== bitmap) {
                bitmap.recycle()
            }
        }

        processingJob?.cancel()
        processingJob = CoroutineScope(Dispatchers.Default).launch {
            var upperPart: Bitmap? = null
            try {
                // 1. Try to find face in the UPPER part (top 50%)
                val upperH = (processedBitmap.height * 0.5).toInt()
                var faces: List<com.google.mlkit.vision.face.Face> = emptyList()
                var usedBitmap = processedBitmap
                
                if (upperH >= 32) {
                    upperPart = Bitmap.createBitmap(processedBitmap, 0, 0, processedBitmap.width, upperH)
                    val imageUpper = InputImage.fromBitmap(upperPart, 0)
                    faces = Tasks.await(faceDetector.process(imageUpper))
                    Log.i(TAG, "Upper part face detection: found ${faces.size} faces")
                    usedBitmap = upperPart
                }
                
                // 2. Fallback to complete image if not found or upper part too small
                if (faces.isEmpty()) {
                    Log.i(TAG, "No faces in upper part (or too small), trying complete image...")
                    val imageFull = InputImage.fromBitmap(processedBitmap, 0)
                    faces = Tasks.await(faceDetector.process(imageFull))
                    Log.i(TAG, "Complete image face detection: found ${faces.size} faces")
                    usedBitmap = processedBitmap
                }
                
                if (faces.isEmpty()) {
                    lastSpokenIdentity = ""
                    return@launch
                }

                // 3. Pick largest face and check quality
                val face = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }!!
                val box = face.boundingBox
                if (box.width() < MIN_FACE_SIZE || box.height() < MIN_FACE_SIZE) {
                    Log.d(TAG, "Face too small (${box.width()}x${box.height()}) — skipping")
                    return@launch
                }

                val faceCrop = cropBitmap(usedBitmap, box) ?: usedBitmap
                if (!isFaceQualityOk(faceCrop)) {
                    Log.d(TAG, "Face quality check failed — skipping")
                    if (faceCrop !== usedBitmap && faceCrop !== processedBitmap) faceCrop.recycle()
                    return@launch
                }

                val emb = getEmbedding(faceCrop)
                if (emb == null) {
                    Log.e(TAG, "Face recognition model is missing. Cannot process face.")
                    speak("Face recognition model is missing.")
                    return@launch
                }

                val identity = recognizeFace(emb)
                val now = System.currentTimeMillis()
                
                if (identity != lastSpokenIdentity || now - lastSpokenTime > 8000L) {
                    if (identity == "Unrecognized") {
                        lastUnrecognizedEmbedding = emb
                        lastUnrecognizedDirection = direction
                        speak("Unrecognized person $direction")
                        Log.i(TAG, "Label: Unrecognized person $direction")
                    } else {
                        speak("Person $identity $direction")
                        Log.i(TAG, "Label: Person $identity $direction")
                    }
                    lastSpokenIdentity = identity
                    lastSpokenTime = now
                }

                if (faceCrop !== usedBitmap && faceCrop !== processedBitmap) faceCrop.recycle()
            } catch (e: Exception) {
                Log.e(TAG, "Error in processImage coroutine", e)
            } finally {
                upperPart?.recycle()
                processedBitmap.recycle()
                isProcessing.set(false)
            }
        }
    }

    /** Reject blurry or very dark face crops to avoid bad embeddings. */
    private fun isFaceQualityOk(bitmap: Bitmap): Boolean {
        val scaled = Bitmap.createScaledBitmap(bitmap, 64, 64, false)
        val pixels = IntArray(64 * 64)
        scaled.getPixels(pixels, 0, 64, 0, 0, 64, 64)
        scaled.recycle()
        var sum = 0.0
        var sumSq = 0.0
        for (px in pixels) {
            val gray = (((px shr 16 and 0xFF) * 0.299) + ((px shr 8 and 0xFF) * 0.587) + ((px and 0xFF) * 0.114))
            sum += gray
            sumSq += gray * gray
        }
        val mean = sum / pixels.size
        val variance = sumSq / pixels.size - mean * mean
        // Reject if too dark (mean < 30) or too blurry (variance < 200)
        return mean >= 30.0 && variance >= 200.0
    }

    private fun speak(text: String) {
        if (onNativeSpeak != null) {
            onNativeSpeak.invoke(text)
        }
        if (ttsReady) {
            try {
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "FaceRec")
            } catch (e: Exception) {
                Log.e(TAG, "TTS speak failed", e)
                ttsReady = false
            }
        }
    }

    /** Speak OCR-read text aloud. Called from PiConnectionManager when OCR result arrives. */
    fun speakOcr(text: String) {
        if (onNativeSpeak != null) {
            onNativeSpeak.invoke(text)
        }
        if (ttsReady) {
            try {
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "OCR")
            } catch (e: Exception) {
                Log.e(TAG, "TTS speakOcr failed", e)
            }
        }
    }

    /** Speak only on Android (e.g. for events triggered by the Pi). */
    fun speakLocal(text: String) {
        if (ttsReady) {
            try {
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "Local")
            } catch (e: Exception) {
                Log.e(TAG, "TTS speakLocal failed", e)
            }
        }
    }

    private fun cropBitmap(src: Bitmap, rect: Rect): Bitmap? = try {
        val x = rect.left.coerceAtLeast(0)
        val y = rect.top.coerceAtLeast(0)
        val w = rect.width().coerceAtMost(src.width - x)
        val h = rect.height().coerceAtMost(src.height - y)
        if (w > 0 && h > 0) Bitmap.createBitmap(src, x, y, w, h) else null
    } catch (e: Exception) { null }

    private fun getEmbedding(bitmap: Bitmap): FloatArray? {
        val tfl = tflite ?: return null
        
        val scaled = Bitmap.createScaledBitmap(bitmap, 160, 160, false)
        val pixels = IntArray(160 * 160)
        scaled.getPixels(pixels, 0, 160, 0, 0, 160, 160)
        scaled.recycle()

        val buf = ByteBuffer.allocateDirect(1 * 160 * 160 * 3 * 4).apply {
            order(ByteOrder.nativeOrder())
            var p = 0
            for (i in 0 until 160) for (j in 0 until 160) {
                val v = pixels[p++]
                putFloat(((v shr 16 and 0xFF) - 127.5f) / 128f)
                putFloat(((v shr 8  and 0xFF) - 127.5f) / 128f)
                putFloat(((v        and 0xFF) - 127.5f) / 128f)
            }
        }
        val out = Array(1) { FloatArray(512) }
        tfl.run(buf, out)
        return normalize(out[0])
    }

    private fun normalize(v: FloatArray): FloatArray {
        val norm = sqrt(v.fold(0f) { s, x -> s + x * x })
        if (norm > 0f) for (i in v.indices) v[i] /= norm
        return v
    }

    private fun recognizeFace(emb: FloatArray): String {
        var best = "Unrecognized"
        var maxSim = -1f
        registeredFaces.forEach { (name, samples) ->
            // Average similarity across all registered samples for this person
            val avgSim = samples
                .filter { it.size == emb.size }
                .map { cosineSimilarity(emb, it) }
                .average().toFloat()
            if (avgSim > maxSim && avgSim > SIMILARITY_THRESHOLD) {
                maxSim = avgSim
                best = name
            }
        }
        return best
    }

    fun resetSceneState() {
        lastSpokenIdentity = ""
        lastSpokenTime = 0L
        processingJob?.cancel()
        Log.i(TAG, "Scene reset: cancelled pending face recognition")
    }

    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size) return 0f
        var dot = 0f; var na = 0f; var nb = 0f
        for (i in a.indices) { dot += a[i]*b[i]; na += a[i]*a[i]; nb += b[i]*b[i] }
        return if (na == 0f || nb == 0f) 0f else dot / (sqrt(na) * sqrt(nb))
    }

    fun shutdown() {
        try { tts?.stop() } catch (e: Exception) {}
        try { tts?.shutdown() } catch (e: Exception) {}
        tflite?.close()
        faceDetector.close()
    }
}
