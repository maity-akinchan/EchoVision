package com.platinumoon.echovision.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.content.FileProvider
import com.platinumoon.echovision.connection.pi.PiConnectionManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object LogExporter {

    private const val TAG = "LogExporter"

    suspend fun exportLogs(context: Context): Uri? = withContext(Dispatchers.IO) {
        try {
            val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val logFile = File(context.cacheDir, "echovision_logs_$timeStamp.txt")
            val writer = FileWriter(logFile)

            writer.appendLine("=== EchoVision System Logs ===")
            writer.appendLine("Generated: $timeStamp")
            writer.appendLine("Edge Connection: ${PiConnectionManager.connectionStatus.value}")
            writer.appendLine("Standalone Mode: ${PiConnectionManager.standaloneMode.value}")
            writer.appendLine("Edge Version: ${PiConnectionManager.edgeVersion.value}")
            writer.appendLine("\n--- Pi Activity Logs ---")
            
            val currentLogs = PiConnectionManager.logs.value
            if (currentLogs.isEmpty()) {
                writer.appendLine("(No Pi logs recorded in this session)")
            } else {
                currentLogs.forEach { writer.appendLine(it) }
            }

            writer.appendLine("\n--- Android System Logcat ---")
            try {
                // Dump the last 2000 lines of logcat
                val process = Runtime.getRuntime().exec("logcat -d -t 2000")
                val logcat = process.inputStream.bufferedReader().use { it.readText() }
                writer.append(logcat)
            } catch (e: Exception) {
                writer.appendLine("Failed to dump logcat: ${e.message}")
            }

            writer.flush()
            writer.close()
            
            // Share via FileProvider (Requires provider in AndroidManifest if exporting via ACTION_SEND)
            return@withContext FileProvider.getUriForFile(
                context,
                "${context.packageName}.provider",
                logFile
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to export logs", e)
            return@withContext null
        }
    }
}
