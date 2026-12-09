package com.phoneuse.app

import android.content.Context
import android.media.MediaPlayer
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File

object GiovannaSpeaker {
    private const val ELEVENLABS_API_KEY = "SEGREDO_ELEVENLABS"
    private const val VOICE_ID = "EXAVITQu4vr4xnSDxMaL"

    private val client = OkHttpClient()
    private var mediaPlayer: MediaPlayer? = null
    private var lastSpokenText = ""

    fun speak(context: Context, rawText: String) {
        val text = rawText
            .replace(Regex("[*#`_~]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (text.isBlank() || text == lastSpokenText) return
        lastSpokenText = text

        if (ELEVENLABS_API_KEY.startsWith("SEGREDO_") || ELEVENLABS_API_KEY.isBlank()) {
            CoroutineScope(Dispatchers.Main).launch {
                Toast.makeText(context, "Erro: Segredo ELEVENLABS_KEY vazio", Toast.LENGTH_LONG).show()
            }
            return
        }

        stop()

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
                        val err = response.code
                        CoroutineScope(Dispatchers.Main).launch {
                            Toast.makeText(context, "Erro ElevenLabs: HTTP $err", Toast.LENGTH_LONG).show()
                        }
                        return@use
                    }
                    val bytes = response.body?.bytes() ?: return@use

                    val tempFile = File(context.cacheDir, "elevenlabs_reply.mp3")
                    tempFile.writeBytes(bytes)

                    CoroutineScope(Dispatchers.Main).launch {
                        playAudio(tempFile)
                    }
                }
            } catch (e: Exception) {
                CoroutineScope(Dispatchers.Main).launch {
                    Toast.makeText(context, "Erro rede voz: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun playAudio(file: File) {
        try {
            mediaPlayer?.release()
            mediaPlayer = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                prepare()
                start()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun stop() {
        try {
            mediaPlayer?.stop()
            mediaPlayer?.release()
            mediaPlayer = null
        } catch (_: Exception) {}
    }
}
