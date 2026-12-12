package com.phoneuse.app

import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

object GeminiLiveSession {
    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected

    private var recognizer: SpeechRecognizer? = null
    private var loopJob: Job? = null
    private var appContext: Context? = null
    private var commandCallback: ((String) -> Unit)? = null
    private var btScoActive = false

    fun toggle(context: Context, onPhoneCommand: (String) -> Unit) {
        if (_isConnected.value) {
            stop()
            Toast.makeText(context, "Chamada ao vivo encerrada", Toast.LENGTH_SHORT).show()
        } else {
            start(context, onPhoneCommand)
        }
    }

    fun start(context: Context, onPhoneCommand: (String) -> Unit) {
        stop()
        val ctx = context.applicationContext
        appContext = ctx
        commandCallback = onPhoneCommand
        _isConnected.value = true

        Toast.makeText(context, "Chamada ao vivo ativa! Pode falar...", Toast.LENGTH_SHORT).show()
        GiovannaSpeaker.speak(context, "Oi Eduardo! Estou aqui com você, pode falar o que precisar.")

        scheduleListenAfterSpeech(1200L)
    }

    private fun enableBluetoothMic(context: Context) {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            am.mode = AudioManager.MODE_IN_COMMUNICATION

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val devices = am.availableCommunicationDevices
                val btDevice = devices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                } ?: devices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET
                }
                if (btDevice != null) {
                    am.setCommunicationDevice(btDevice)
                    btScoActive = true
                }
            } else {
                @Suppress("DEPRECATION")
                if (am.isBluetoothScoAvailableOffCall) {
                    @Suppress("DEPRECATION")
                    am.startBluetoothSco()
                    @Suppress("DEPRECATION")
                    am.isBluetoothScoOn = true
                    btScoActive = true
                }
            }
        } catch (_: Exception) {}
    }

    private fun disableBluetoothMic() {
        val ctx = appContext ?: return
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
            } else if (btScoActive) {
                @Suppress("DEPRECATION")
                am.isBluetoothScoOn = false
                @Suppress("DEPRECATION")
                am.stopBluetoothSco()
            }
            am.mode = AudioManager.MODE_NORMAL
        } catch (_: Exception) {}
        btScoActive = false
    }

    private fun scheduleListenAfterSpeech(initialWaitMs: Long) {
        loopJob?.cancel()
        loopJob = CoroutineScope(Dispatchers.Main).launch {
            delay(initialWaitMs)
            var safetyTicks = 0
            while (_isConnected.value && GiovannaSpeaker.isSpeaking.value && safetyTicks < 160) {
                delay(250L)
                safetyTicks++
            }
            delay(400L)
            if (_isConnected.value && !GiovannaSpeaker.isSpeaking.value) {
                appContext?.let { enableBluetoothMic(it) }
                delay(800L)
                if (_isConnected.value && !GiovannaSpeaker.isSpeaking.value) {
                    listenOnce()
                }
            }
        }
    }

    private fun listenOnce() {
        val ctx = appContext ?: return
        if (!_isConnected.value || GiovannaSpeaker.isSpeaking.value) return

        try {
            try {
                recognizer?.cancel()
                recognizer?.destroy()
            } catch (_: Exception) {}
            recognizer = null

            recognizer = SpeechRecognizer.createSpeechRecognizer(ctx).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}

                    override fun onBeginningOfSpeech() {
                        GiovannaSpeaker.stop()
                    }

                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}

                    override fun onError(error: Int) {
                        if (_isConnected.value && !GiovannaSpeaker.isSpeaking.value) {
                            val retryDelay = if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 1200L else 500L
                            scheduleListenAfterSpeech(retryDelay)
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val spoken = matches?.firstOrNull()?.trim().orEmpty()
                        if (spoken.isNotBlank()) {
                            disableBluetoothMic()
                            commandCallback?.invoke(spoken)
                            scheduleListenAfterSpeech(2600L)
                        } else if (_isConnected.value) {
                            scheduleListenAfterSpeech(500L)
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pt-BR")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            }
            recognizer?.startListening(intent)
        } catch (_: Exception) {
            if (_isConnected.value) scheduleListenAfterSpeech(1200L)
        }
    }

    fun stop() {
        _isConnected.value = false
        try { loopJob?.cancel() } catch (_: Exception) {}
        try {
            recognizer?.cancel()
            recognizer?.stopListening()
            recognizer?.destroy()
        } catch (_: Exception) {}
        recognizer = null
        disableBluetoothMic()
        GiovannaSpeaker.stop()
    }
}
