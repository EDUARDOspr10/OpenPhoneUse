package com.phoneuse.app

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Bundle
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.util.Locale

object GiovannaSpeaker {
    private const val ELEVENLABS_API_KEY = "SEGREDO_ELEVENLABS"
    private const val VOICE_ID = "EXAVITQu4vr4xnSDxMaL"

    private val client = OkHttpClient()
    private var mediaPlayer: MediaPlayer? = null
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

        if (ELEVENLABS_API_KEY.startsWith("SEGREDO_") || ELEVENLABS_API_KEY.isBlank()) {
            speakAndroid(context, text)
            return
        }

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val json = JSONObject().apply {
                    put("text", text)
                    put("model_id", "eleven_flash_v2_5")
                    put("voice_settings", JSONObject().apply {
                        put("stability", 0.50)
                        put("similarity_boost", 0.75)
                        put("speed", 0.85)
                    })
                }

                val endpoint = "https://" + "api.elevenlabs.io/v1/text-to-speech/" + VOICE_ID
                val request = Request.Builder()
                    .url(endpoint)
                    .addHeader("xi-api-key", ELEVENLABS_API_KEY.trim())
                    .addHeader("Content-Type", "application/json")
                    .addHeader("Accept", "audio/mpeg")
                    .post(json.toString().toRequestBody("application/json".toMediaType()))
                    .build()

                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        speakAndroid(context, text)
                        return@use
                    }
                    val bytes = response.body?.bytes()
                    if (bytes == null || bytes.isEmpty()) {
                        speakAndroid(context, text)
                        return@use
                    }

                    val tempFile = File(context.cacheDir, "elevenlabs_reply.mp3")
                    tempFile.writeBytes(bytes)

                    CoroutineScope(Dispatchers.Main).launch {
                        playAudio(context, tempFile, text)
                    }
                }
            } catch (_: Exception) {
                speakAndroid(context, text)
            }
        }
    }

    private fun playAudio(context: Context, file: File, fallbackText: String) {
        try {
            mediaPlayer?.release()
            mediaPlayer = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(file.absolutePath)
                setOnCompletionListener { releaseWakeLock() }
                setOnErrorListener { _, _, _ ->
                    speakAndroid(context, fallbackText)
                    true
                }
                prepare()
                start()
            }
        } catch (_: Exception) {
            speakAndroid(context, fallbackText)
        }
    }

    private fun speakAndroid(context: Context, text: String) {
        CoroutineScope(Dispatchers.Main).launch {
            if (androidTts == null) {
                androidTts = TextToSpeech(context.applicationContext) { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        androidTts?.language = Locale("pt", "BR")
                        androidTts?.setPitch(1.06f)
                        androidTts?.setSpeechRate(1.04f)
                        androidTts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) {}
                            override fun onDone(utteranceId: String?) { releaseWakeLock() }
                            override fun onError(utteranceId: String?) { releaseWakeLock() }
                        })
                        ttsReady = true
                        val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f) }
                        androidTts?.speak(text, TextToSpeech.QUEUE_FLUSH, params, "fallback_reply")
                    } else {
                        releaseWakeLock()
                    }
                }
            } else if (ttsReady) {
                val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f) }
                androidTts?.speak(text, TextToSpeech.QUEUE_FLUSH, params, "fallback_reply")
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
            mediaPlayer?.stop()
            mediaPlayer?.release()
            mediaPlayer = null
            androidTts?.stop()
        } catch (_: Exception) {}
        releaseWakeLock()
    }
}
