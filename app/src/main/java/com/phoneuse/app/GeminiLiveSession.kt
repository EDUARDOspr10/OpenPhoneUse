package com.phoneuse.app

import android.content.Context
import android.content.Intent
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
        appContext = context.applicationContext
        commandCallback = onPhoneCommand
        _isConnected.value = true

        Toast.makeText(context, "Chamada ao vivo ativa! Pode falar...", Toast.LENGTH_SHORT).show()
        GiovannaSpeaker.speak(context, "Oi Eduardo! Estou aqui com você, pode falar o que precisar.")

        scheduleListen(2800L)
    }

    private fun scheduleListen(delayMs: Long) {
        loopJob?.cancel()
        loopJob = CoroutineScope(Dispatchers.Main).launch {
            delay(delayMs)
            if (_isConnected.value) {
                listenOnce()
            }
        }
    }

    private fun listenOnce() {
        val ctx = appContext ?: return
        if (!_isConnected.value) return

        try {
            recognizer?.destroy()
            recognizer = SpeechRecognizer.createSpeechRecognizer(ctx).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}

                    override fun onError(error: Int) {
                        if (_isConnected.value) {
                            scheduleListen(800L)
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val spoken = matches?.firstOrNull()?.trim().orEmpty()
                        if (spoken.isNotBlank()) {
                            commandCallback?.invoke(spoken)
                            scheduleListen(4500L)
                        } else if (_isConnected.value) {
                            scheduleListen(600L)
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
            }
            recognizer?.startListening(intent)
        } catch (_: Exception) {
            if (_isConnected.value) scheduleListen(1500L)
        }
    }

    fun stop() {
        _isConnected.value = false
        try { loopJob?.cancel() } catch (_: Exception) {}
        try { recognizer?.stopListening(); recognizer?.destroy() } catch (_: Exception) {}
        recognizer = null
        GiovannaSpeaker.stop()
    }
}
