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
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.Locale
import kotlin.math.sqrt

private const val TAG = "FaceRecognitionEngine"

class FaceRecognitionEngine(
    private val context: Context,
    initialLocale: Locale = Locale.US
) : TextToSpeech.OnInitListener {

    private val prefs  = context.getSharedPreferences("registered_faces", Context.MODE_PRIVATE)
    private var tts: TextToSpeech? = null
    private var ttsLocale: Locale  = initialLocale
    private var ttsReady           = false

    private val faceDetector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setMinFaceSize(0.1f)
            .build()
    )

    private var tflite: Interpreter? = null
    private val registeredFaces = java.util.concurrent.ConcurrentHashMap<String, FloatArray>()

    var lastUnrecognizedEmbedding: FloatArray? = null
    var lastUnrecognizedDirection: String = "center"

    init {
        tts = TextToSpeech(context, this)
        Thread {
            loadModel()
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

    // ── Model loading ─────────────────────────────────────────────────────────
    private fun loadModel() {
        // 1) Try assets (bundled at build time)
        try {
            val afd = context.assets.openFd("mobilefacenet.tflite")
            val buf = FileInputStream(afd.fileDescriptor).channel
                .map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.declaredLength)
            tflite = Interpreter(buf)
            Log.d(TAG, "MobileFaceNet loaded from assets")
            return
        } catch (_: Exception) {}

        // 2) Try previously downloaded file in internal storage
        val modelFile = java.io.File(context.filesDir, "mobilefacenet.tflite")
        if (modelFile.exists() && modelFile.length() > 1_000_000L) {
            try {
                tflite = Interpreter(modelFile)
                Log.d(TAG, "MobileFaceNet loaded from internal storage")
                return
            } catch (e: Exception) {
                Log.w(TAG, "Cached model corrupt, will re-download: ${e.message}")
                modelFile.delete()
            }
        }

        // 3) Download from Google Coral model zoo (no login required)
        val modelUrl = "https://github.com/sirius-ai/MobileFaceNet_TF/raw/master/out/MobileFaceNet.tflite"
        Log.i(TAG, "Downloading MobileFaceNet from $modelUrl …")
        try {
            val connection = java.net.URL(modelUrl).openConnection() as java.net.HttpURLConnection
            connection.connectTimeout = 15_000
            connection.readTimeout    = 60_000
            connection.connect()
            if (connection.responseCode == 200) {
                modelFile.outputStream().use { out ->
                    connection.inputStream.copyTo(out)
                }
                if (modelFile.length() > 1_000_000L) {
                    tflite = Interpreter(modelFile)
                    Log.i(TAG, "MobileFaceNet downloaded and loaded (${modelFile.length() / 1024}KB)")
                } else {
                    Log.e(TAG, "Downloaded file too small (${modelFile.length()} bytes) — likely corrupt")
                    modelFile.delete()
                    tflite = null
                }
            } else {
                Log.e(TAG, "Download failed: HTTP ${connection.responseCode}")
                tflite = null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Model download failed: ${e.message} — using fallback hash embeddings")
            tflite = null
        }
    }

    private fun loadRegisteredFaces() {
        prefs.all.forEach { (name, value) ->
            if (value is String) {
                try {
                    registeredFaces[name] = value.split(",").map { it.toFloat() }.toFloatArray()
                } catch (_: Exception) {}
            }
        }
    }

    fun registerLastFace(name: String): Boolean {
        val emb = lastUnrecognizedEmbedding ?: return false
        registeredFaces[name] = emb
        prefs.edit().putString(name, emb.joinToString(",")).apply()
        return true
    }

    fun deleteRegisteredFace(name: String) {
        registeredFaces.remove(name)
        prefs.edit().remove(name).apply()
    }

    fun listRegisteredFaces(): List<String> = registeredFaces.keys.toList()

    // ── Image processing ──────────────────────────────────────────────────────
    fun processImage(bitmap: Bitmap, direction: String = "center") {
        val image = InputImage.fromBitmap(bitmap, 0)
        faceDetector.process(image)
            .addOnSuccessListener { faces ->
                if (faces.isEmpty()) {
                    Log.d(TAG, "No face in crop")
                    return@addOnSuccessListener
                }
                val face = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }
                    ?: return@addOnSuccessListener
                val faceCrop = cropBitmap(bitmap, face.boundingBox)
                if (faceCrop != null) {
                    val emb = getEmbedding(faceCrop)
                    if (emb == null) {
                        Log.e(TAG, "Face recognition model is missing. Cannot process face.")
                        speak("Face recognition model is missing.")
                        faceCrop.recycle()
                        return@addOnSuccessListener
                    }
                    val identity = recognizeFace(emb)
                    faceCrop.recycle()  // release face crop after embedding

                    if (identity == "Unrecognized") {
                        lastUnrecognizedEmbedding = emb
                        lastUnrecognizedDirection = direction
                        speak("Unrecognized person detected to the $direction.")
                    } else {
                        speak("$identity recognized.")
                    }
                }
            }
            .addOnFailureListener { Log.e(TAG, "Face detection failed", it) }
    }

    private fun speak(text: String) {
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
        if (ttsReady) {
            try {
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "OCR")
            } catch (e: Exception) {
                Log.e(TAG, "TTS speakOcr failed", e)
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
        
        val scaled = Bitmap.createScaledBitmap(bitmap, 112, 112, false)
        val pixels = IntArray(112 * 112)
        scaled.getPixels(pixels, 0, 112, 0, 0, 112, 112)
        scaled.recycle()

        val buf = ByteBuffer.allocateDirect(1 * 112 * 112 * 3 * 4).apply {
            order(ByteOrder.nativeOrder())
            var p = 0
            for (i in 0 until 112) for (j in 0 until 112) {
                val v = pixels[p++]
                putFloat(((v shr 16 and 0xFF) - 127.5f) / 128f)
                putFloat(((v shr 8  and 0xFF) - 127.5f) / 128f)
                putFloat(((v        and 0xFF) - 127.5f) / 128f)
            }
        }
        val out = Array(1) { FloatArray(192) }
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
        registeredFaces.forEach { (name, reg) ->
            // Guard against size mismatch between fallback and model embeddings
            if (reg.size != emb.size) return@forEach
            val sim = cosineSimilarity(emb, reg)
            if (sim > maxSim && sim > 0.78f) { maxSim = sim; best = name }
        }
        return best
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
