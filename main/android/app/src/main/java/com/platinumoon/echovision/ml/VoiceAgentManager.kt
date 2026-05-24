package com.platinumoon.echovision.ml

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.*

class VoiceAgentManager(
    private val context: Context,
    private val onCommandDetected: (String) -> Unit
) : RecognitionListener {

    private val TAG = "VoiceAgentManager"
    private var speechRecognizer: SpeechRecognizer? = null
    private var isListening = false
    private var scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var audioTrack: AudioTrack? = null

    init {
        initAudioTrack()
    }

    private fun initAudioTrack() {
        val minBufferSize = AudioTrack.getMinBufferSize(
            24000, // Gemini 2.0 returns 24kHz PCM
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(24000)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBufferSize * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    fun startListening() {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            Log.e(TAG, "Speech Recognition not available")
            return
        }
        
        scope.launch(Dispatchers.Main) {
            if (speechRecognizer == null) {
                speechRecognizer = SpeechRecognizer.createSpeechRecognizer(context)
                speechRecognizer?.setRecognitionListener(this@VoiceAgentManager)
            }
            
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            
            try {
                speechRecognizer?.startListening(intent)
                isListening = true
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start listening: ${e.message}")
                restartListeningDelayed()
            }
        }
    }

    fun stopListening() {
        scope.launch(Dispatchers.Main) {
            isListening = false
            speechRecognizer?.stopListening()
            speechRecognizer?.destroy()
            speechRecognizer = null
        }
    }

    private fun restartListeningDelayed() {
        if (!isListening) return
        scope.launch(Dispatchers.Main) {
            delay(500)
            startListening()
        }
    }

    override fun onReadyForSpeech(params: Bundle?) {}
    override fun onBeginningOfSpeech() {}
    override fun onRmsChanged(rmsdB: Float) {}
    override fun onBufferReceived(buffer: ByteArray?) {}
    override fun onEndOfSpeech() {}

    override fun onError(error: Int) {
        val errorMsg = when(error) {
            SpeechRecognizer.ERROR_AUDIO -> "Audio recording error"
            SpeechRecognizer.ERROR_CLIENT -> "Client side error"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Insufficient permissions"
            SpeechRecognizer.ERROR_NETWORK -> "Network error"
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network timeout"
            SpeechRecognizer.ERROR_NO_MATCH -> "No match"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "RecognitionService busy"
            SpeechRecognizer.ERROR_SERVER -> "Error from server"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech input"
            else -> "Unknown error"
        }
        // Log.d(TAG, "Speech error: $errorMsg")
        restartListeningDelayed()
    }

    override fun onResults(results: Bundle?) {
        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
        if (!matches.isNullOrEmpty()) {
            processSpeech(matches[0])
        }
        restartListeningDelayed()
    }

    override fun onPartialResults(partialResults: Bundle?) {
        // Optional: Can check for wake word in partial results for faster response
        val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
        if (!matches.isNullOrEmpty()) {
            val text = matches[0].lowercase()
            if (text.contains("hey echovision") || text.contains("hey echo vision")) {
                // Wake word detected! We might want to play a beep here
                // But wait for final result to get the full command
            }
        }
    }

    override fun onEvent(eventType: Int, params: Bundle?) {}

    private fun processSpeech(text: String) {
        val lowerText = text.lowercase()
        val wakeWord1 = "hey echovision"
        val wakeWord2 = "hey echo vision"
        
        var command = ""
        if (lowerText.contains(wakeWord1)) {
            command = lowerText.substringAfter(wakeWord1).trim()
        } else if (lowerText.contains(wakeWord2)) {
            command = lowerText.substringAfter(wakeWord2).trim()
        }

        if (command.isNotEmpty()) {
            Log.i(TAG, "Command detected: $command")
            onCommandDetected(command)
        } else if (lowerText.contains(wakeWord1) || lowerText.contains(wakeWord2)) {
            Log.i(TAG, "Wake word detected, but no command")
            // Empty command, maybe just "what am I looking at"
            onCommandDetected("What is in front of me?")
        }
    }

    /**
     * Plays Base64 PCM audio data from Gemini directly through the AudioTrack.
     */
    fun playGeminiAudio(base64Pcm: String) {
        scope.launch(Dispatchers.IO) {
            try {
                val pcmData = Base64.decode(base64Pcm, Base64.DEFAULT)
                audioTrack?.play()
                audioTrack?.write(pcmData, 0, pcmData.size)
                audioTrack?.stop()
                // Restart listening after speech ends
            } catch (e: Exception) {
                Log.e(TAG, "Audio playback error: ${e.message}")
            }
        }
    }

    fun shutdown() {
        stopListening()
        audioTrack?.release()
        audioTrack = null
        scope.cancel()
    }
}
