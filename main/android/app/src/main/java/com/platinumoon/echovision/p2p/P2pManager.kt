package com.platinumoon.echovision.p2p

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import kotlinx.coroutines.*
import java.net.ServerSocket
import java.net.SocketTimeoutException

private const val TAG       = "P2pManager"
private var PORT      = 8988

/**
 * P2pManager — receives images from the Pi over plain TCP.
 *
 * V2: Unified frame receiver. All frame types (full_frame, person_crop, ocr_frame)
 * are received through a single TCP path. The frame type is parsed from the header JSON.
 *
 * Protocol:
 *   1. Pi sends 4-byte big-endian header length.
 *   2. Pi sends header JSON bytes (includes ts, frame_type).
 *   3. Pi sends 4-byte big-endian image length.
 *   4. Pi sends JPEG bytes.
 */
class P2pManager(private val context: Context) {

    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverJob: Job? = null
    private var currentServerSocket: ServerSocket? = null
    
    private val MAX_IMAGE_BYTES = 5_000_000 // 5 MB max

    // ── V2: Unified frame receiver ───────────────────────────────────────────

    /**
     * Start TCP server for the unified pipeline.
     * Receives any frame type and passes both the bitmap and frame type to the callback.
     *
     * @param onFrameReceived Callback with (bitmap, frameType) where frameType is
     *        "full_frame", "person_crop", "ocr_frame", or "unknown"
     */
    fun startUnifiedReceiver(onFrameReceived: (Bitmap, String) -> Unit) {
        val srv = currentServerSocket
        if (srv != null && !srv.isClosed) {
            Log.d(TAG, "TCP server already running, ignoring duplicate trigger")
            return
        }
        cancel()
        serverJob = scope.launch {
            receiveImageTcp { bitmap, frameType ->
                onFrameReceived(bitmap, frameType)
            }
        }
    }

    // ── Legacy: Start TCP server for face recognition ────────────────────────
    fun startGroupAndReceiveImage(onImageReceived: (Bitmap) -> Unit) {
        val srv = currentServerSocket
        if (srv != null && !srv.isClosed) {
            Log.d(TAG, "TCP server already running, ignoring duplicate trigger")
            return
        }
        cancel()
        serverJob = scope.launch {
            receiveImageTcp { bitmap, _ ->
                onImageReceived(bitmap)
            }
        }
    }

    // ── Legacy: Start TCP server for OCR frame ───────────────────────────────
    fun startOcrReceiver(onImageReceived: (Bitmap) -> Unit) {
        val srv = currentServerSocket
        if (srv != null && !srv.isClosed) {
            Log.d(TAG, "TCP server already running, ignoring duplicate trigger")
            return
        }
        cancel()
        serverJob = scope.launch {
            receiveImageTcp { bitmap, _ ->
                onImageReceived(bitmap)
            }
        }
    }

    // ── Shared TCP receive logic ──────────────────────────────────────────────
    private suspend fun receiveImageTcp(onImageReceived: (Bitmap, String) -> Unit) {
        try {
            val serverSocket = ServerSocket(PORT).apply {
                reuseAddress = true
                soTimeout = 30_000
            }
            currentServerSocket = serverSocket
            serverSocket.use { srv ->
                Log.d(TAG, "TCP server listening on :$PORT")
                try {
                    val client = srv.accept()
                    client.soTimeout = 10_000
                    Log.d(TAG, "Pi connected from ${client.inetAddress.hostAddress}")
                    client.use { sock ->
                        val inp = sock.getInputStream()

                        // ── Read 4-byte big-endian header length ─────────────
                        val headLenBuf = ByteArray(4)
                        var hRead = 0
                        while (hRead < 4) {
                            val n = inp.read(headLenBuf, hRead, 4 - hRead)
                            if (n == -1) return
                            hRead += n
                        }
                        val headLen = ((headLenBuf[0].toInt() and 0xFF) shl 24) or
                                      ((headLenBuf[1].toInt() and 0xFF) shl 16) or
                                      ((headLenBuf[2].toInt() and 0xFF) shl 8)  or
                                       (headLenBuf[3].toInt() and 0xFF)

                        // ── Read header bytes ────────────────────────────────
                        val headBuf = ByteArray(headLen)
                        var headPos = 0
                        while (headPos < headLen) {
                            val n = inp.read(headBuf, headPos, headLen - headPos)
                            if (n == -1) return
                            headPos += n
                        }
                        val headerStr = String(headBuf, Charsets.UTF_8)
                        val headerObj = org.json.JSONObject(headerStr)
                        val ts = headerObj.optLong("ts", 0L)
                        val frameType = headerObj.optString("frame_type", "unknown")

                        // Check TTL
                        val now = System.currentTimeMillis() / 1000
                        if (now - ts > 5) {
                            Log.w(TAG, "Image TTL expired ($ts vs $now), dropping")
                            return
                        }

                        // ── Read 4-byte big-endian image length ─────────────
                        val lenBuf = ByteArray(4)
                        var lRead = 0
                        while (lRead < 4) {
                            val n = inp.read(lenBuf, lRead, 4 - lRead)
                            if (n == -1) return
                            lRead += n
                        }
                        val imageLen = ((lenBuf[0].toInt() and 0xFF) shl 24) or
                                       ((lenBuf[1].toInt() and 0xFF) shl 16) or
                                       ((lenBuf[2].toInt() and 0xFF) shl 8)  or
                                        (lenBuf[3].toInt() and 0xFF)

                        if (imageLen <= 0 || imageLen > MAX_IMAGE_BYTES) {
                            Log.e(TAG, "Invalid image length: $imageLen (max: $MAX_IMAGE_BYTES). Rejecting.")
                            return
                        }

                        Log.d(TAG, "Receiving $frameType image ($imageLen bytes)…")

                        // ── Read exact image bytes ───────────────────────────
                        val imgBuf = ByteArray(imageLen)
                        var imgPos = 0
                        while (imgPos < imageLen) {
                            val n = inp.read(imgBuf, imgPos, imageLen - imgPos)
                            if (n == -1) break
                            imgPos += n
                        }

                        // ── Decode + callback ─────────────────────────────────
                        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(imgBuf, 0, imgPos, options)
                        if (options.outWidth <= 0 || options.outHeight <= 0 || options.outWidth > 4096 || options.outHeight > 4096) {
                            Log.e(TAG, "Invalid image dimensions: ${options.outWidth}x${options.outHeight}. Rejecting.")
                            return
                        }
                        
                        val bitmap = BitmapFactory.decodeByteArray(imgBuf, 0, imgPos)
                        if (bitmap != null) {
                            withContext(Dispatchers.Main) { onImageReceived(bitmap, frameType) }
                        } else {
                            Log.e(TAG, "Failed to decode bitmap from Pi")
                        }
                    }
                } catch (e: SocketTimeoutException) {
                    Log.w(TAG, "TCP server timed out waiting for Pi")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: java.net.SocketException) {
            if (e.message?.contains("closed", ignoreCase = true) == true) {
                Log.d(TAG, "TCP server cancelled / socket closed")
            } else {
                Log.e(TAG, "TCP server socket error: ${e.message}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "TCP server error: ${e.message}")
        }
    }

    fun cancel() {
        serverJob?.cancel()
        serverJob = null
        try {
            currentServerSocket?.close()
        } catch (e: Exception) {}
        currentServerSocket = null
    }

    fun shutdown() {
        cancel()
        scope.cancel()
    }
}
