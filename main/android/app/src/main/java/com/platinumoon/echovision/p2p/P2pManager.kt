package com.platinumoon.echovision.p2p

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException

private const val TAG = "P2pManager"
private const val PORT = 8988

/** A BLE trigger opens a short receive window. One JPEG arrives per TCP connection. */
class P2pManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverJob: Job? = null
    private var server: ServerSocket? = null
    private var client: Socket? = null

    @Synchronized
    fun startUnifiedReceiver(onFrameReceived: (Bitmap, String) -> Unit) {
        if (serverJob?.isActive == true) return
        serverJob = scope.launch {
            val job = coroutineContext.job
            try {
                ServerSocket().use { listener ->
                    synchronized(this@P2pManager) {
                        job.ensureActive()
                        listener.reuseAddress = true
                        listener.bind(InetSocketAddress(PORT))
                        listener.soTimeout = 10_000
                        server = listener
                    }
                    while (isActive) {
                        val peer = try {
                            listener.accept()
                        } catch (_: SocketTimeoutException) {
                            break
                        }
                        peer.use {
                            synchronized(this@P2pManager) {
                                job.ensureActive()
                                client = peer
                            }
                            try {
                                peer.soTimeout = 5_000
                                val (bitmap, kind) = receive(DataInputStream(peer.getInputStream()))
                                withContext(Dispatchers.Main) { onFrameReceived(bitmap, kind) }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Log.w(TAG, "Dropped incoming frame", e)
                            }
                        }
                    }
                }
            } catch (e: IOException) {
                if (isActive) Log.e(TAG, "Receiver failed", e)
            } finally {
                synchronized(this@P2pManager) {
                    if (serverJob === job) {
                        serverJob = null
                        server = null
                        client = null
                    }
                }
            }
        }
    }

    private fun receive(input: DataInputStream): Pair<Bitmap, String> {
        val header = JSONObject(input.readBlock(4096).toString(Charsets.UTF_8))
        val now = System.currentTimeMillis() / 1000
        require(header.getLong("ts") in (now - 5)..(now + 5))
        val kind = header.getString("frame_type")
        require(kind in setOf("full_frame", "person_crop", "ocr_frame", "auto_ocr_frame", "doc_scan_frame"))
        val bytes = input.readBlock(5_000_000)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outMimeType == "image/jpeg")
        require(bounds.outWidth in 1..4096 && bounds.outHeight in 1..4096)
        return requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size)) to kind
    }

    @Synchronized
    fun cancel() {
        serverJob?.cancel()
        runCatching { client?.close() }
        runCatching { server?.close() }
        serverJob = null
        client = null
        server = null
    }

    fun shutdown() {
        scope.cancel()
        cancel()
    }
}
