package com.phoneuse.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Bundle
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

object GiovannaSpeaker {
    const val ENGINE_ANDROID = "android"
    const val ENGINE_ELEVEN = "elevenlabs"
    const val ENGINE_GROQ = "groq"

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking

    private var androidTts: TextToSpeech? = null
    private var ttsReady = false
    private var mediaPlayer: MediaPlayer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var keyRotationIndex = 0

    private val client = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    fun getSelectedEngine(context: Context): String {
        return context.getSharedPreferences("voice_prefs", Context.MODE_PRIVATE)
            .getString("engine", ENGINE_ANDROID) ?: ENGINE_ANDROID
    }

    fun getSavedApiKeysRaw(context: Context, engine: String): String {
        return context.getSharedPreferences("voice_prefs", Context.MODE_PRIVATE)
            .getString("key_$engine", "") ?: ""
    }

    private fun getKeyPool(context: Context, engine: String): List<String> {
        return getSavedApiKeysRaw(context, engine)
            .split("\n", ",", ";", " ")
            .map { it.trim() }
            .filter { it.isNotBlank() }
    }

    fun saveConfig(context: Context, engine: String, apiKeysRaw: String) {
        context.getSharedPreferences("voice_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("engine", engine)
            .putString("key_$engine", apiKeysRaw.trim())
            .apply()
    }

    fun getEngineLabel(engine: String): String {
        return when (engine) {
            ENGINE_ELEVEN -> "ElevenLabs"
            ENGINE_GROQ -> "Groq TTS"
            else -> "Celular"
        }
    }

    private fun routeAudioToHeadsetMedia(context: Context) {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                am.isBluetoothScoOn = false
                @Suppress("DEPRECATION")
                am.stopBluetoothSco()
            }
            am.mode = AudioManager.MODE_NORMAL
            am.isSpeakerphoneOn = false
        } catch (_: Exception) {}
    }

    fun speak(context: Context, rawText: String) {
        val text = rawText
            .replace(Regex("[*#`_~]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (text.isBlank()) return

        stop()
        _isSpeaking.value = true
        acquireWakeLock(context)
        routeAudioToHeadsetMedia(context)

        val engine = getSelectedEngine(context)
        val keys = getKeyPool(context, engine)

        if (engine == ENGINE_ANDROID || keys.isEmpty()) {
            CoroutineScope(Dispatchers.Main).launch {
                delay(280L)
                speakAndroidFallback(context, text)
            }
            return
        }

        CoroutineScope(Dispatchers.IO).launch {
            var audioFile: File? = null
            val total = keys.size
            val startIdx = keyRotationIndex % total

            for (offset in 0 until total) {
                val idx = (startIdx + offset) % total
                val currentKey = keys[idx]
                audioFile = when (engine) {
                    ENGINE_ELEVEN -> fetchElevenLabsAudio(context, text, currentKey)
                    ENGINE_GROQ -> fetchGroqAudio(context, text, currentKey)
                    else -> null
                }
                if (audioFile != null && audioFile.exists() && audioFile.length() > 100) {
                    keyRotationIndex = (idx + 1) % total
                    break
                }
            }

            if (audioFile != null && audioFile.exists() && audioFile.length() > 100) {
                CoroutineScope(Dispatchers.Main).launch {
                    routeAudioToHeadsetMedia(context)
                    delay(250L)
                    playAudioFile(context, audioFile, text)
                }
            } else {
                CoroutineScope(Dispatchers.Main).launch {
                    routeAudioToHeadsetMedia(context)
                    delay(250L)
                    speakAndroidFallback(context, text)
                }
            }
        }
    }

        private fun fetchElevenLabsAudio(context: Context, text: String, apiKey: String): File? {
        return try {
            val host = listOf("api", "elevenlabs", "io").joinToString(".")
            val path = listOf("v1", "text-to-speech", "21m00Tcm4TlvDq8ikWAM").joinToString("/")
            val url = "https://$host/$path"
            val json = JSONObject().apply {
                put("text", text)
                put("model_id", "eleven_multilingual_v2")
            }
            val req = Request.Builder()
                .url(url)
                .addHeader("xi-api-key", apiKey)
                .addHeader("Content-Type", "application/json")
                .post(json.toString().toRequestBody("application/json".toMediaType()))
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val bytes = resp.body?.bytes() ?: return null
                val file = File(context.cacheDir, "tts_eleven.mp3")
                file.writeBytes(bytes)
                file
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchGroqAudio(context: Context, text: String, apiKey: String): File? {
        return try {
            val host = listOf("api", "groq", "com").joinToString(".")
            val path = listOf("openai", "v1", "audio", "speech").joinToString("/")
            val url = "https://$host/$path"
            val json = JSONObject().apply {
                put("model", "playai-tts")
                put("voice", "Celeste-PlayAI")
                put("input", text)
                put("response_format", "wav")
            }
            val req = Request.Builder()
                .url(url)
                .addHeader("Authorization", "Bearer $apiKey")
                .addHeader("Content-Type", "application/json")
                .post(json.toString().toRequestBody("application/json".toMediaType()))
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val bytes = resp.body?.bytes() ?: return null
                val file = File(context.cacheDir, "tts_groq.wav")
                file.writeBytes(bytes)
                file
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun playAudioFile(context: Context, file: File, fallbackText: String) {
        try {
            mediaPlayer = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(file.absolutePath)
                setOnCompletionListener {
                    _isSpeaking.value = false
                    releaseWakeLock()
                    it.release()
                }
                setOnErrorListener { mp, _, _ ->
                    mp.release()
                    speakAndroidFallback(context, fallbackText)
                    true
                }
                prepare()
                start()
            }
        } catch (_: Exception) {
            speakAndroidFallback(context, fallbackText)
        }
    }

    private fun speakAndroidFallback(context: Context, text: String) {
        CoroutineScope(Dispatchers.Main).launch {
            if (androidTts == null) {
                androidTts = TextToSpeech(context.applicationContext) { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        androidTts?.language = Locale("pt", "BR")
                        androidTts?.setPitch(1.06f)
                        androidTts?.setSpeechRate(1.12f)
                        androidTts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) { _isSpeaking.value = true }
                            override fun onDone(utteranceId: String?) {
                                _isSpeaking.value = false
                                releaseWakeLock()
                            }
                            override fun onError(utteranceId: String?) {
                                _isSpeaking.value = false
                                releaseWakeLock()
                            }
                        })
                        ttsReady = true
                        val params = Bundle().apply {
                            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
                            putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
                        }
                        androidTts?.speak(text, TextToSpeech.QUEUE_FLUSH, params, "instant_reply")
                    } else {
                        _isSpeaking.value = false
                        releaseWakeLock()
                    }
                }
            } else if (ttsReady) {
                val params = Bundle().apply {
                    putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
                    putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
                }
                androidTts?.speak(text, TextToSpeech.QUEUE_FLUSH, params, "instant_reply")
            } else {
                _isSpeaking.value = false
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
        _isSpeaking.value = false
        try { androidTts?.stop() } catch (_: Exception) {}
        try {
            mediaPlayer?.stop()
            mediaPlayer?.release()
            mediaPlayer = null
        } catch (_: Exception) {}
        releaseWakeLock()
    }
}
