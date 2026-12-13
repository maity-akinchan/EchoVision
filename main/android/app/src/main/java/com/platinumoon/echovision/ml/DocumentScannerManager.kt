package com.platinumoon.echovision.ml

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import com.google.mlkit.vision.documentscanner.GmsDocumentScanner
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.RESULT_FORMAT_JPEG
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.RESULT_FORMAT_PDF
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.SCANNER_MODE_FULL
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val TAG = "DocumentScannerManager"

/**
 * DocumentScannerManager — ML Kit Document Scanner integration.
 *
 * Uses Google Play Services ML Kit Document Scanner which provides:
 * - Built-in camera viewfinder with auto-capture
 * - Edge detection and perspective correction
 * - Multi-page scanning
 * - JPEG + PDF output
 *
 * Scanned documents are:
 * 1. Saved to app-specific storage (no WRITE_EXTERNAL_STORAGE needed)
 * 2. Optionally OCR'd using [OcrProcessor]
 * 3. Stored in the scanned documents history
 *
 * ## Usage from a Composable / Activity:
 * ```kotlin
 * val launcher = rememberLauncherForActivityResult(StartIntentSenderForResult()) { result ->
 *     DocumentScannerManager.handleScanResult(context, result.resultCode, result.data)
 * }
 * DocumentScannerManager.launchScanner(activity, launcher)
 * ```
 */
object DocumentScannerManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // ── State ────────────────────────────────────────────────────────────────

    private val _scannedDocuments = MutableStateFlow<List<ScannedDocument>>(emptyList())
    val scannedDocuments: StateFlow<List<ScannedDocument>> = _scannedDocuments.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _isEdgeScanning = MutableStateFlow(false)
    val isEdgeScanning: StateFlow<Boolean> = _isEdgeScanning.asStateFlow()

    private val _lastScanResult = MutableStateFlow<ScanResult?>(null)
    val lastScanResult: StateFlow<ScanResult?> = _lastScanResult.asStateFlow()

    /** Callback for TTS announcement of scan completion. */
    var onScanComplete: ((String) -> Unit)? = null

    private var scanner: GmsDocumentScanner? = null

    // ── Configuration ────────────────────────────────────────────────────────

    /** Maximum pages per scan session. */
    var maxPages: Int = 10

    /** Whether to allow importing from photo gallery. */
    var allowGalleryImport: Boolean = true

    /** Whether to automatically OCR scanned pages. */
    var autoOcrEnabled: Boolean = true

    // ── Scanner Setup ────────────────────────────────────────────────────────

    /**
     * Create scanner options and get the scanner client.
     * Call before launching.
     */
    private fun getOrCreateScanner(): GmsDocumentScanner {
        val options = GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(allowGalleryImport)
            .setPageLimit(maxPages)
            .setResultFormats(RESULT_FORMAT_JPEG, RESULT_FORMAT_PDF)
            .setScannerMode(SCANNER_MODE_FULL)
            .build()

        return GmsDocumentScanning.getClient(options).also { scanner = it }
    }

    // ── Launch ───────────────────────────────────────────────────────────────

    /**
     * Launch the document scanner activity.
     *
     * @param activity The host activity (needed for intent sender)
     * @param launcher The ActivityResultLauncher registered in the composable/activity
     */
    fun launchScanner(
        activity: Activity,
        launcher: ActivityResultLauncher<IntentSenderRequest>
    ) {
        _isScanning.value = true
        val scannerClient = getOrCreateScanner()

        scannerClient.getStartScanIntent(activity)
            .addOnSuccessListener { intentSender ->
                launcher.launch(IntentSenderRequest.Builder(intentSender).build())
            }
            .addOnFailureListener { e: Exception ->
                Log.e(TAG, "Failed to start phone scanner: ${e.message}", e)
                _isScanning.value = false
                onScanComplete?.invoke("Document scanner failed to start: ${e.message}")
            }
    }

    // ── Handle Result ────────────────────────────────────────────────────────

    /**
     * Process the scan result from the Activity Result callback.
     *
     * @param context Application context for file operations
     * @param resultCode Activity result code (RESULT_OK or RESULT_CANCELED)
     * @param data The result intent data
     */
    fun handleScanResult(context: Context, resultCode: Int, data: android.content.Intent?) {
        _isScanning.value = false

        if (resultCode != Activity.RESULT_OK || data == null) {
            Log.d(TAG, "Scan cancelled or failed")
            onScanComplete?.invoke("Document scan cancelled")
            return
        }

        val scanResult = GmsDocumentScanningResult.fromActivityResultIntent(data)
        if (scanResult == null) {
            Log.e(TAG, "Could not parse scan result")
            onScanComplete?.invoke("Could not process scanned document")
            return
        }

        scope.launch {
            try {
                processScanResult(context, scanResult)
            } catch (e: Exception) {
                Log.e(TAG, "Document import failed", e)
                onScanComplete?.invoke("Document could not be saved")
            }
        }
    }

    private suspend fun processScanResult(
        context: Context,
        scanResult: GmsDocumentScanningResult
    ) {
        val timestamp = System.currentTimeMillis()
        val dateStr = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(timestamp)) + "_" + java.util.UUID.randomUUID()
        val docDir = File(context.filesDir, "scanned_documents/$dateStr").apply { mkdirs() }

        val pageFiles = mutableListOf<File>()
        val ocrTexts = mutableListOf<String>()

        // Save page images
        val pages = scanResult.pages ?: emptyList()
        for (idx in pages.indices) {
            val page = pages[idx]
            val imageUri = page.imageUri
            try {
                val destFile = File(docDir, "page_${idx + 1}.jpg")
                context.contentResolver.openInputStream(imageUri)?.use { input ->
                    destFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                check(destFile.length() > 0)
                pageFiles.add(destFile)
                Log.d(TAG, "Saved page ${idx + 1} to ${destFile.absolutePath}")

                // Auto-OCR each page
                if (autoOcrEnabled) {
                    try {
                        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(destFile.absolutePath, options)
                        while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize.coerceAtLeast(1) > 3072) {
                            options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
                        }
                        options.inJustDecodeBounds = false
                        val bitmap = requireNotNull(BitmapFactory.decodeFile(destFile.absolutePath, options))
                        try {
                            ocrTexts.add(OcrProcessor.recognizeText(bitmap, "document_scanner")?.fullText.orEmpty())
                        } finally {
                            bitmap.recycle()
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "OCR failed for page ${idx + 1}: ${e.message}")
                        ocrTexts.add("")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to save page ${idx + 1}: ${e.message}")
            }
        }

        if (pageFiles.isEmpty() || pageFiles.size != pages.size) {
            docDir.deleteRecursively()
            error("Incomplete document import")
        }

        // Save PDF
        var pdfFile: File? = null
        scanResult.pdf?.let { pdfResult ->
            try {
                val destPdf = File(docDir, "document.pdf")
                context.contentResolver.openInputStream(pdfResult.uri)?.use { input ->
                    destPdf.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                check(destPdf.length() > 0)
                pdfFile = destPdf
                Log.d(TAG, "Saved PDF (${pdfResult.pageCount} pages) to ${destPdf.absolutePath}")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to save PDF: ${e.message}")
            }
        }

        // Build document record
        val fullOcrText = ocrTexts.filter { it.isNotBlank() }.joinToString("\n\n--- Page Break ---\n\n")
        val doc = ScannedDocument(
            id = dateStr,
            title = "Document $dateStr",
            timestamp = timestamp,
            pageCount = pageFiles.size,
            pageFiles = pageFiles.map { it.absolutePath },
            pdfFile = pdfFile?.absolutePath,
            ocrText = fullOcrText.ifBlank { null },
            thumbnailPath = pageFiles.firstOrNull()?.absolutePath
        )

        // Update state
        _scannedDocuments.update { listOf(doc) + it }
        _lastScanResult.value = ScanResult(
            document = doc,
            success = true,
            message = "Scanned ${pageFiles.size} page(s)"
        )

        // Save document index to disk
        saveDocumentIndex(context)

        // TTS
        val ttsMessage = buildString {
            append("Document scanned. ${pageFiles.size} page")
            if (pageFiles.size > 1) append("s")
            append(" saved.")
            if (fullOcrText.isNotBlank()) {
                val preview = fullOcrText.take(200)
                append(" Text reads: $preview")
            }
        }
        onScanComplete?.invoke(ttsMessage)

        Log.i(TAG, "Scan complete: ${pageFiles.size} pages, PDF=${pdfFile != null}, OCR=${fullOcrText.isNotBlank()}")
    }

    // ── Document Management ──────────────────────────────────────────────────

    /**
     * Load saved documents from disk on app startup.
     */
    fun loadDocuments(context: Context) {
        scope.launch {
            val docsDir = File(context.filesDir, "scanned_documents")
            if (!docsDir.exists()) return@launch

            val docs = docsDir.listFiles()?.filter { it.isDirectory }?.mapNotNull { dir ->
                try {
                    val pages = dir.listFiles()?.filter { it.name.startsWith("page_") && it.name.endsWith(".jpg") }
                        ?.sortedBy { it.nameWithoutExtension.removePrefix("page_").toIntOrNull() }?.map { it.absolutePath } ?: emptyList()
                    val pdf = dir.listFiles()?.find { it.name == "document.pdf" }
                    val ocrFile = dir.listFiles()?.find { it.name == "ocr_text.txt" }

                    if (pages.isEmpty()) return@mapNotNull null

                    ScannedDocument(
                        id = dir.name,
                        title = "Document ${dir.name}",
                        timestamp = dir.lastModified(),
                        pageCount = pages.size,
                        pageFiles = pages,
                        pdfFile = pdf?.absolutePath,
                        ocrText = ocrFile?.readText(),
                        thumbnailPath = pages.firstOrNull()
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to load document from ${dir.name}: ${e.message}")
                    null
                }
            }?.sortedByDescending { it.timestamp } ?: emptyList()

            _scannedDocuments.value = docs
            Log.i(TAG, "Loaded ${docs.size} saved documents")
        }
    }

    /**
     * Delete a scanned document and its files.
     */
    fun deleteDocument(context: Context, documentId: String) {
        scope.launch {
            val docDir = File(context.filesDir, "scanned_documents/$documentId")
            if (docDir.exists()) {
                docDir.deleteRecursively()
            }
            _scannedDocuments.value = _scannedDocuments.value.filter { it.id != documentId }
            Log.i(TAG, "Deleted document: $documentId")
        }
    }

    /**
     * Get the URI for sharing a document's PDF.
     */
    fun getPdfUri(context: Context, documentId: String): Uri? {
        val doc = _scannedDocuments.value.find { it.id == documentId }
        val pdfPath = doc?.pdfFile ?: return null
        val pdfFile = File(pdfPath)
        if (!pdfFile.exists()) return null

        return androidx.core.content.FileProvider.getUriForFile(
            context,
            "${context.packageName}.provider",
            pdfFile
        )
    }

    private fun saveDocumentIndex(context: Context) {
        // OCR text is saved alongside pages for recovery
        _scannedDocuments.value.forEach { doc ->
            if (doc.ocrText != null) {
                val ocrFile = File(context.filesDir, "scanned_documents/${doc.id}/ocr_text.txt")
                try {
                    ocrFile.writeText(doc.ocrText)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to save OCR text for ${doc.id}: ${e.message}")
                }
            }
        }
    }

    // ── Edge Camera Scanning ──────────────────────────────────────────────────

    /**
     * Mark that an edge camera scan has been requested.
     * Called when the user taps the "Scan via Edge Camera" button.
     * The actual frame will arrive via [processEdgeCameraFrame] when the Pi
     * sends the captured image over TCP.
     */
    private var edgeTimeout: kotlinx.coroutines.Job? = null

    fun markEdgeScanRequested() {
        edgeTimeout?.cancel()
        _isEdgeScanning.value = true
        edgeTimeout = scope.launch {
            delay(20_000)
            if (_isEdgeScanning.compareAndSet(true, false)) {
                onScanComplete?.invoke("No image received. Check the camera and Wi-Fi, then retry.")
            }
        }
        Log.i(TAG, "Edge camera scan requested — waiting for frame from Pi")
    }

    /**
     * Process a Bitmap received from the Pi (edge camera) as a scanned document.
     *
     * Saves the image, runs auto-OCR, and adds it to the document history,
     * exactly like the GmsDocumentScanner flow but sourced from the edge camera.
     *
     * @param context  Application context for file I/O
     * @param bitmap   The image captured by the Pi edge camera
     */
    fun processEdgeCameraFrame(context: Context, bitmap: Bitmap) {
        if (!_isEdgeScanning.compareAndSet(true, false)) {
            bitmap.recycle()
            return
        }
        edgeTimeout?.cancel()
        scope.launch {
            try {
                val timestamp = System.currentTimeMillis()
                val dateStr = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(timestamp)) + "_" + java.util.UUID.randomUUID()
                val docDir = File(context.filesDir, "scanned_documents/$dateStr").apply { mkdirs() }

                // Save the edge camera frame as page 1 (high quality for readability)
                val destFile = File(docDir, "page_1.jpg")
                destFile.outputStream().use { out ->
                    check(bitmap.compress(Bitmap.CompressFormat.JPEG, 98, out))
                }
                val pageFiles = listOf(destFile)
                Log.d(TAG, "Saved edge camera frame to ${destFile.absolutePath}")

                // Auto-OCR the captured frame.
                var ocrText = ""
                if (autoOcrEnabled) {
                    try {
                        ocrText = OcrProcessor.recognizeText(bitmap, "document_scanner")?.fullText.orEmpty()
                    } catch (e: Exception) {
                        Log.e(TAG, "OCR failed for edge camera frame: ${e.message}")
                    }
                }

                // Build document record (no PDF for edge camera scans)
                val doc = ScannedDocument(
                    id = dateStr,
                    title = "Edge Scan $dateStr",
                    timestamp = timestamp,
                    pageCount = 1,
                    pageFiles = pageFiles.map { it.absolutePath },
                    pdfFile = null,
                    ocrText = ocrText.ifBlank { null },
                    thumbnailPath = destFile.absolutePath
                )

                // Update state
                _scannedDocuments.update { listOf(doc) + it }
                _lastScanResult.value = ScanResult(
                    document = doc,
                    success = true,
                    message = "Scanned 1 page from edge camera"
                )

                // Save document index to disk
                saveDocumentIndex(context)

                // TTS
                val ttsMessage = buildString {
                    append("Document scanned from edge camera. 1 page saved.")
                    if (ocrText.isNotBlank()) {
                        val preview = ocrText.take(200)
                        append(" Text reads: $preview")
                    }
                }
                onScanComplete?.invoke(ttsMessage)

                Log.i(TAG, "Edge camera scan complete: 1 page, OCR=${ocrText.isNotBlank()}")
            } catch (e: Exception) {
                Log.e(TAG, "Edge camera scan failed: ${e.message}", e)
                _lastScanResult.value = ScanResult(
                    document = ScannedDocument(
                        id = "error",
                        title = "Error",
                        timestamp = System.currentTimeMillis(),
                        pageCount = 0,
                        pageFiles = emptyList(),
                        pdfFile = null,
                        ocrText = null,
                        thumbnailPath = null
                    ),
                    success = false,
                    message = "Edge camera scan failed: ${e.message}"
                )
                onScanComplete?.invoke("Edge camera scan failed")
            } finally {
                bitmap.recycle()
            }
        }
    }

    /**
     * Cancel a pending edge camera scan request.
     */
    fun cancelEdgeScan() {
        _isEdgeScanning.value = false
        Log.d(TAG, "Edge camera scan cancelled")
    }
}

// ═════════════════════════════════════════════════════════════════════════════
// Data Classes
// ═════════════════════════════════════════════════════════════════════════════

/**
 * A scanned document with its associated files and OCR text.
 * Stored as files in app-specific storage (no external storage permission needed).
 */
data class ScannedDocument(
    val id: String,
    val title: String,
    val timestamp: Long,
    val pageCount: Int,
    val pageFiles: List<String>,
    val pdfFile: String?,
    val ocrText: String?,
    val thumbnailPath: String?
)

data class ScanResult(
    val document: ScannedDocument,
    val success: Boolean,
    val message: String
)
