package com.platinumoon.echovision.ml

import android.graphics.Bitmap
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * OcrProcessor — Runs ML Kit Text Recognition on a bitmap.
 *
 * Feature 4: OCR and Environmental Text Reading.
 * Uses com.google.mlkit:text-recognition (on-device, no cloud).
 * Called when Android receives an OCR frame from Pi via P2P bridge.
 */
object OcrProcessor {

    private const val TAG = "OcrProcessor"

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    /**
     * Process a bitmap for text recognition.
     * @param bitmap The image to scan for text
     * @param onResult Callback with extracted text, or empty string if none found
     */
    fun processImage(bitmap: Bitmap, onResult: (String) -> Unit) {
        val image = InputImage.fromBitmap(bitmap, 0)
        recognizer.process(image)
            .addOnSuccessListener { visionText ->
                val fullText = visionText.text.trim()
                if (fullText.isNotEmpty()) {
                    Log.i(TAG, "OCR result: ${fullText.take(100)}…")
                } else {
                    Log.d(TAG, "No text detected in image")
                }
                onResult(fullText)
            }
            .addOnFailureListener { e ->
                Log.e(TAG, "Text recognition failed", e)
                onResult("")
            }
    }

    /**
     * Suspend version for coroutine usage.
     */
    suspend fun processImageSuspend(bitmap: Bitmap): String =
        suspendCancellableCoroutine { cont ->
            processImage(bitmap) { text ->
                if (cont.isActive) cont.resume(text)
            }
        }
}
