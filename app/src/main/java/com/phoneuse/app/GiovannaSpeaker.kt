package com.phoneuse.app

import android.content.Context
import android.os.Bundle
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.Locale

object GiovannaSpeaker {
    private var androidTts: TextToSpeech? = null
    private var ttsReady = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastSpokenText = ""

    fun speak(context: Context, rawText: String) {
        val text = rawText
            .replace(Regex("[*#`_~]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (text.isBlank() || text == lastSpokenText) return
        lastSpokenText = text

        stop()
        acquireWakeLock(context)

        CoroutineScope(Dispatchers.Main).launch {
            if (androidTts == null) {
                androidTts = TextToSpeech(context.applicationContext) { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        androidTts?.language = Locale("pt", "BR")
                        androidTts?.setPitch(1.06f)
                        androidTts?.setSpeechRate(1.12f)
                        androidTts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) {}
                            override fun onDone(utteranceId: String?) { releaseWakeLock() }
                            override fun onError(utteranceId: String?) { releaseWakeLock() }
                        })
                        ttsReady = true
                        val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f) }
                        androidTts?.speak(text, TextToSpeech.QUEUE_FLUSH, params, "instant_reply")
                    } else {
                        releaseWakeLock()
                    }
                }
            } else if (ttsReady) {
                val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f) }
                androidTts?.speak(text, TextToSpeech.QUEUE_FLUSH, params, "instant_reply")
            } else {
                releaseWakeLock()
            }
        }
    }

    private fun acquireWakeLock(context: Context) {
        try {
            releaseWakeLock()
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OpenPhoneUse::VoiceWakeLock").apply {
                acquire(60_000L)
            }
        } catch (_: Exception) {}
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
            wakeLock = null
        } catch (_: Exception) {}
    }

    fun stop() {
        try {
            androidTts?.stop()
        } catch (_: Exception) {}
        releaseWakeLock()
    }
}
