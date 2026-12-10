package com.phoneuse.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

object GiovannaSpeaker {
    private const val GEMINI_KEYS_RAW = "SEGREDO_GEMINI"
    private const val VOICE_NAME = "Aoede"

    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    private var audioTrack: AudioTrack? = null
    private var androidTts: TextToSpeech? = null
    private var ttsReady = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastSpokenText = ""
    private var keyIndex = 0

    fun speak(context: Context, rawText: String) {
        val text = rawText
            .replace(Regex("[*#`_~]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (text.isBlank() || text == lastSpokenText) return
        lastSpokenText = text

        stop()
        acquireWakeLock(context)

        val keys = GEMINI_KEYS_RAW
            .split(",")
            .map { it.trim() }
            .filter { it.isNotBlank() && !it.startsWith("SEGREDO_") }

        if (keys.isEmpty()) {
            speakAndroid(context, text)
            return
        }

        CoroutineScope(Dispatchers.IO).launch {
            val totalKeys = keys.size
            for (attempt in 0 until totalKeys) {
                val currentIdx = (keyIndex + attempt) % totalKeys
                val apiKey = keys[currentIdx]
                val success = tryGeminiTts(context, apiKey, text)
                if (success) {
                    keyIndex = (currentIdx + 1) % totalKeys
                    return@launch
                }
            }
            speakAndroid(context, text)
        }
    }

    private fun tryGeminiTts(context: Context, apiKey: String, text: String): Boolean {
        return try {
            val payload = JSONObject().apply {
                put("contents", JSONArray().apply {
                    put(JSONObject().apply {
                        put("parts", JSONArray().apply {
                            put(JSONObject().apply {
                                put("text", text)
                            })
                        })
                    })
                })
                put("generationConfig", JSONObject().apply {
                    put("responseModalities", JSONArray().apply { put("AUDIO") })
                    put("speechConfig", JSONObject().apply {
                        put("voiceConfig", JSONObject().apply {
                            put("prebuiltVoiceConfig", JSONObject().apply {
                                put("voiceName", VOICE_NAME)
                            })
                        })
                    })
                })
            }

            val host = listOf("generativelanguage", "googleapis", "com").joinToString(".")
            val url = "https://$host/v1beta/models/gemini-2.5-flash-preview-tts:generateContent?key=$apiKey"
            val request = Request.Builder()
                .url(url)
                .addHeader("Content-Type", "application/json")
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()

            client.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val errMsg = try {
                        JSONObject(bodyStr).optJSONObject("error")?.optString("message")
                    } catch (_: Exception) { null } ?: "HTTP ${response.code}"
                    CoroutineScope(Dispatchers.Main).launch {
                        Toast.makeText(context, "Voz Gemini: $errMsg", Toast.LENGTH_LONG).show()
                    }
                    return false
                }

                val json = JSONObject(bodyStr)
                val b64 = json.optJSONArray("candidates")
                    ?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts")
                    ?.optJSONObject(0)
                    ?.optJSONObject("inlineData")
                    ?.optString("data")

                if (b64.isNullOrEmpty()) return false
                val pcm = Base64.decode(b64, Base64.DEFAULT)
                playPcmAudio(pcm)
                true
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun playPcmAudio(pcm: ByteArray) {
        try {
            val sampleRate = 24000
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            audioTrack?.release()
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
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf, pcm.size))
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build().apply {
                    write(pcm, 0, pcm.size)
                    play()
                }
        } catch (_: Exception) {
            releaseWakeLock()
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
            audioTrack?.stop()
            audioTrack?.release()
            audioTrack = null
            androidTts?.stop()
        } catch (_: Exception) {}
        releaseWakeLock()
    }
}
