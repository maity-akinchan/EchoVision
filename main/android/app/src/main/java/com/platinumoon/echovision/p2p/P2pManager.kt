package com.platinumoon.echovision.p2p

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.platinumoon.echovision.data.prefs.PreferencesManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.net.ServerSocket
import java.net.SocketTimeoutException
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private const val TAG       = "P2pManager"
// Default port, can be overridden by configuration
private var PORT      = 8988
private const val TOKEN_SIZE = 32  // HMAC-SHA256 = 32 bytes

/**
 * P2pManager — receives images from the Pi over plain TCP.
 *
 * Works on any network: hotspot, shared Wi-Fi, or Wi-Fi Direct.
 * The Pi connects TO this device's TCP server on port 8988.
 *
 * Protocol:
 *   1. Pi sends 32-byte HMAC token.
 *   2. Android validates → sends ACK 0x01 (or NACK 0x00).
 *   3. Pi sends 4-byte big-endian image length.
 *   4. Pi sends JPEG bytes.
 */
class P2pManager(private val context: Context) {

    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverJob: Job? = null
    private var currentServerSocket: ServerSocket? = null
    
    private val MAX_IMAGE_BYTES = 5_000_000 // 5 MB max

    // ── HMAC token validation ─────────────────────────────────────────────────
    private suspend fun verifyToken(received: ByteArray): Boolean {
        val secretHex = PreferencesManager.getInstance(context).deviceSecret.first()
        if (secretHex.isBlank()) {
            Log.e(TAG, "No device secret stored — cannot verify token")
            return false
        }
        val secretBytes = secretHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        fun hmacFor(window: Long): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secretBytes, "HmacSHA256"))
            return mac.doFinal(window.toString().toByteArray())
        }

        val currentWindow = System.currentTimeMillis() / 10_000
        // Accept current or previous 10-second window to handle boundary timing
        return received.contentEquals(hmacFor(currentWindow)) ||
               received.contentEquals(hmacFor(currentWindow - 1))
    }

    // ── Start TCP server for face recognition ────────────────────────────────
    fun startGroupAndReceiveImage(onImageReceived: (Bitmap) -> Unit) {
        val srv = currentServerSocket
        if (srv != null && !srv.isClosed) {
            Log.d(TAG, "TCP server already running, ignoring duplicate trigger")
            return
        }
        cancel()
        serverJob = scope.launch {
            receiveImageTcp { bitmap ->
                onImageReceived(bitmap)
            }
        }
    }

    // ── Start TCP server for OCR frame ───────────────────────────────────────
    fun startOcrReceiver(onImageReceived: (Bitmap) -> Unit) {
        val srv = currentServerSocket
        if (srv != null && !srv.isClosed) {
            Log.d(TAG, "TCP server already running, ignoring duplicate trigger")
            return
        }
        cancel()
        serverJob = scope.launch {
            receiveImageTcp { bitmap ->
                onImageReceived(bitmap)
            }
        }
    }

    // ── Shared TCP receive logic ──────────────────────────────────────────────
    private suspend fun receiveImageTcp(onImageReceived: (Bitmap) -> Unit) {
        try {
            // SO_REUSEADDR prevents EADDRINUSE when restarting quickly
            val serverSocket = ServerSocket(PORT).apply {
                reuseAddress = true
                soTimeout = 30_000  // wait up to 30s for the Pi to connect
            }
            currentServerSocket = serverSocket
            serverSocket.use { srv ->
                Log.d(TAG, "TCP server listening on :$PORT")
                try {
                    val client = srv.accept()
                    client.soTimeout = 10_000 // 10 seconds to receive image payload
                    Log.d(TAG, "Pi connected from ${client.inetAddress.hostAddress}")
                    client.use { sock ->
                        val inp = sock.getInputStream()
                        val out = sock.getOutputStream()

                        // ── Read 32-byte HMAC token ──────────────────────────
                        val tokenBuf = ByteArray(TOKEN_SIZE)
                        var read = 0
                        while (read < TOKEN_SIZE) {
                            val n = inp.read(tokenBuf, read, TOKEN_SIZE - read)
                            if (n == -1) break
                            read += n
                        }

                        if (!verifyToken(tokenBuf)) {
                            Log.e(TAG, "HMAC token invalid — rejecting")
                            out.write(0x00)  // NACK
                            return
                        }
                        out.write(0x01)  // ACK
                        out.flush()
                        Log.i(TAG, "HMAC token verified ✓")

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
                        var headPos = 0 // FIX: Renamed from pos
                        while (headPos < headLen) {
                            val n = inp.read(headBuf, headPos, headLen - headPos)
                            if (n == -1) return
                            headPos += n
                        }
                        val headerStr = String(headBuf, Charsets.UTF_8)
                        val headerObj = org.json.JSONObject(headerStr)
                        val ts = headerObj.optLong("ts", 0L)

                        // Check TTL!
                        val now = System.currentTimeMillis() / 1000
                        if (now - ts > 5) { // 5 seconds TTL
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

                        Log.d(TAG, "Receiving image ($imageLen bytes)…")

                        // ── Read exact image bytes ───────────────────────────
                        val imgBuf = ByteArray(imageLen)
                        var imgPos = 0 // FIX: Renamed from pos
                        while (imgPos < imageLen) {
                            val n = inp.read(imgBuf, imgPos, imageLen - imgPos)
                            if (n == -1) break
                            imgPos += n
                        }

                        // ── Decode + callback (with bounds check) ─────────────
                        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(imgBuf, 0, imgPos, options)
                        if (options.outWidth <= 0 || options.outHeight <= 0 || options.outWidth > 4096 || options.outHeight > 4096) {
                            Log.e(TAG, "Invalid image dimensions: ${options.outWidth}x${options.outHeight}. Rejecting.")
                            return
                        }
                        
                        val bitmap = BitmapFactory.decodeByteArray(imgBuf, 0, imgPos)
                        if (bitmap != null) {
                            withContext(Dispatchers.Main) { onImageReceived(bitmap) }
                        } else {
                            Log.e(TAG, "Failed to decode bitmap from Pi")
                        }
                    }
                } catch (e: SocketTimeoutException) {
                    Log.w(TAG, "TCP server timed out waiting for Pi")
                }
            }
        } catch (e: CancellationException) {
            throw e  // propagate cancellation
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
        } catch (e: Exception) {
            // Ignore
        }
        currentServerSocket = null
    }

    fun shutdown() {
        cancel()
        scope.cancel()
    }
}
