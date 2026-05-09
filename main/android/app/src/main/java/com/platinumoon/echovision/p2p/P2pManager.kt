package com.platinumoon.echovision.p2p

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.wifi.p2p.WifiP2pManager
import android.util.Log
import com.platinumoon.echovision.data.prefs.PreferencesManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private const val TAG  = "P2pManager"
private const val PORT = 8988
private const val TOKEN_SIZE = 32  // HMAC-SHA256 = 32 bytes

class P2pManager(private val context: Context) {

    private val manager: WifiP2pManager? by lazy {
        context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    }
    private val channel: WifiP2pManager.Channel? by lazy {
        manager?.initialize(context, context.mainLooper, null)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // ── Compute expected HMAC token from stored secret ────────────────────────
    private suspend fun expectedToken(): ByteArray? {
        val secretHex = PreferencesManager.getInstance(context).deviceSecret.first()
        if (secretHex.isBlank()) {
            Log.e(TAG, "No device secret stored — cannot verify token")
            return null
        }
        val secretBytes = secretHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val window = (System.currentTimeMillis() / 10_000).toString()
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secretBytes, "HmacSHA256"))
        return mac.doFinal(window.toByteArray())
    }

    private suspend fun verifyToken(received: ByteArray): Boolean {
        val expected = expectedToken() ?: return false
        // Also try the previous 10-second window to handle boundary timing
        val secretHex = PreferencesManager.getInstance(context).deviceSecret.first()
        val secretBytes = secretHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val prevWindow = ((System.currentTimeMillis() / 10_000) - 1).toString()
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secretBytes, "HmacSHA256"))
        val prevExpected = mac.doFinal(prevWindow.toByteArray())

        return received.contentEquals(expected) || received.contentEquals(prevExpected)
    }

    // ── Create P2P group with retry + backoff ─────────────────────────────────
    @SuppressLint("MissingPermission")
    fun startGroupAndReceiveImage(onImageReceived: (Bitmap) -> Unit) {
        scope.launch {
            var attempt = 0
            var delayMs = 1_000L
            while (attempt < 3) {
                attempt++
                val success = suspendCancellableCoroutine { cont ->
                    manager?.createGroup(channel, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() { cont.resume(true) {} }
                        override fun onFailure(reason: Int) {
                            Log.w(TAG, "createGroup failed (reason=$reason), attempt $attempt")
                            cont.resume(false) {}
                        }
                    }) ?: cont.resume(false) {}
                }

                if (success) {
                    Log.d(TAG, "P2P group created — listening for Pi…")
                    startSocketServer(onImageReceived)
                    return@launch
                }
                if (attempt < 3) {
                    Log.i(TAG, "Retrying in ${delayMs}ms…")
                    delay(delayMs)
                    delayMs *= 2
                }
            }
            Log.e(TAG, "createGroup failed after 3 attempts — aborting")
        }
    }

    // ── Socket server: verify HMAC → read length-prefixed image ──────────────
    private fun startSocketServer(onImageReceived: (Bitmap) -> Unit) {
        scope.launch {
            try {
                ServerSocket(PORT).use { serverSocket ->
                    serverSocket.soTimeout = 20_000
                    Log.d(TAG, "ServerSocket listening on $PORT")
                    val client = serverSocket.accept()
                    Log.d(TAG, "Pi connected — verifying token…")

                    client.use {
                        val inp = it.getInputStream()

                        // ── Receive 32-byte HMAC token ─────────────────────
                        val tokenBuf = ByteArray(TOKEN_SIZE)
                        var read = 0
                        while (read < TOKEN_SIZE) {
                            val n = inp.read(tokenBuf, read, TOKEN_SIZE - read)
                            if (n == -1) break
                            read += n
                        }

                        if (!verifyToken(tokenBuf)) {
                            Log.e(TAG, "HMAC token invalid — rejecting connection")
                            it.getOutputStream().write(0x00)  // NACK
                            return@launch
                        }
                        it.getOutputStream().write(0x01)  // ACK
                        it.getOutputStream().flush()
                        Log.i(TAG, "HMAC token verified ✓")

                        // ── Read 4-byte big-endian length prefix ───────────
                        val lenBuf = ByteArray(4)
                        inp.read(lenBuf)
                        val imageLen = ((lenBuf[0].toInt() and 0xFF) shl 24) or
                                       ((lenBuf[1].toInt() and 0xFF) shl 16) or
                                       ((lenBuf[2].toInt() and 0xFF) shl 8)  or
                                        (lenBuf[3].toInt() and 0xFF)

                        Log.d(TAG, "Receiving image ($imageLen bytes)…")

                        // ── Read exact image bytes ─────────────────────────
                        val imgBuf = ByteArray(imageLen)
                        var pos = 0
                        while (pos < imageLen) {
                            val n = inp.read(imgBuf, pos, imageLen - pos)
                            if (n == -1) break
                            pos += n
                        }

                        // ── Decode + callback ─────────────────────────────
                        val bitmap = BitmapFactory.decodeByteArray(imgBuf, 0, pos)
                        if (bitmap != null) {
                            withContext(Dispatchers.Main) { onImageReceived(bitmap) }
                            // bitmap.recycle() is called by caller after use
                        } else {
                            Log.e(TAG, "Failed to decode bitmap")
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Socket error: ${e.message}")
            } finally {
                teardownGroup()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun teardownGroup() {
        manager?.removeGroup(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() { Log.d(TAG, "P2P group removed") }
            override fun onFailure(r: Int) { Log.w(TAG, "removeGroup failed: $r") }
        })
    }
}
