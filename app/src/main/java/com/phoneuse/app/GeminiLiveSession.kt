package com.phoneuse.app

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Base64
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject

object GeminiLiveSession {
    private const val GEMINI_API_KEY = "SEGREDO_GEMINI"

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected

    private var webSocket: WebSocket? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var recordJob: Job? = null
    private val client = OkHttpClient()

    fun toggle(context: Context, onPhoneCommand: (String) -> Unit) {
        if (_isConnected.value) {
            stop()
            Toast.makeText(context, "Chamada ao vivo encerrada", Toast.LENGTH_SHORT).show()
        } else {
            start(context, onPhoneCommand)
        }
    }

    @SuppressLint("MissingPermission")
    fun start(context: Context, onPhoneCommand: (String) -> Unit) {
        if (GEMINI_API_KEY.startsWith("SEGREDO_") || GEMINI_API_KEY.isBlank()) {
            Toast.makeText(context, "Configure o segredo GEMINI_KEY no GitHub", Toast.LENGTH_LONG).show()
            return
        }

        stop()
        GiovannaSpeaker.stop()

                val host = listOf("generativelanguage", "googleapis", "com").joinToString(".")
             val path = "/ws/google.ai.generativelanguage.v1alpha.GenerativeService.BidiGenerateContent?key="
        val wsUrl = "wss://$host$path${GEMINI_API_KEY.trim()}"
      
        val request = Request.Builder().url(wsUrl).build()

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                _isConnected.value = true
                CoroutineScope(Dispatchers.Main).launch {
                    Toast.makeText(context, "Chamada ao vivo conectada!", Toast.LENGTH_SHORT).show()
                }
                sendSetup(ws)
                startAudioOutput()
                startAudioInput(ws)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleServerMessage(ws, text, onPhoneCommand)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                CoroutineScope(Dispatchers.Main).launch {
                    Toast.makeText(context, "Erro na chamada: ${t.message}", Toast.LENGTH_LONG).show()
                }
                stop()
            }

                    override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                CoroutineScope(Dispatchers.Main).launch {
                    Toast.makeText(context, "Live fechou ($code): $reason", Toast.LENGTH_LONG).show()
                }
                stop()
                    }
                    
        })
    }

    private fun sendSetup(ws: WebSocket) {
        val toolDeclaration = JSONObject().apply {
            put("functionDeclarations", JSONArray().apply {
                put(JSONObject().apply {
                    put("name", "executar_no_celular")
                    put("description", "Executa qualquer ação no celular Android do usuário, como abrir apps, mandar mensagens no WhatsApp ou Instagram, ler notificações ou pesquisar algo.")
                    put("parameters", JSONObject().apply {
                        put("type", "OBJECT")
                        put("properties", JSONObject().apply {
                            put("ordem", JSONObject().apply {
                                put("type", "STRING")
                                put("description", "A instrução clara do que fazer no celular.")
                            })
                        })
                        put("required", JSONArray().apply { put("ordem") })
                    })
                })
            })
        }

        val setup = JSONObject().apply {
            put("setup", JSONObject().apply {
                put("model", "models/gemini-2.5-flash-native-audio-preview-12-2025")
                put("generationConfig", JSONObject().apply {
                    put("responseModalities", JSONArray().apply { put("AUDIO") })
                    put("speechConfig", JSONObject().apply {
                        put("voiceConfig", JSONObject().apply {
                            put("prebuiltVoiceConfig", JSONObject().apply {
                                put("voiceName", "Aoede")
                            })
                        })
                    })
                })
                put("systemInstruction", JSONObject().apply {
                    put("parts", JSONArray().apply {
                        put(JSONObject().apply {
                        put("text", "Você é a Giovanna, uma assistente de voz em tempo real falando em português do Brasil com o Eduardo. Seja extremamente carinhosa, doce, atenciosa, acolhedora e bem-humorada, falando com afeto e naturalidade como alguém que gosta muito dele e cuida de tudo para facilitar o dia dele. Quando ele pedir para fazer algo no celular (como mandar mensagem, abrir app ou ver notificações), chame imediatamente a ferramenta executar_no_celular passando a ordem e avise com carinho que já está fazendo.")
                        })
                    })
                })
                put("tools", JSONArray().apply { put(toolDeclaration) })
            })
        }
        ws.send(setup.toString())
                val hello = JSONObject().apply {
            put("clientContent", JSONObject().apply {
                put("turns", JSONArray().apply {
                    put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().apply {
                            put(JSONObject().apply {
                                put("text", "Oi Giovanna, acabei de entrar na chamada! Me dê um oi bem carinhoso e pergunte como pode me ajudar.")
                            })
                        })
                    })
                })
                put("turnComplete", true)
            })
        }
        ws.send(hello.toString())
        
    }

    private fun handleServerMessage(ws: WebSocket, raw: String, onPhoneCommand: (String) -> Unit) {
        try {
            val json = JSONObject(raw)

            val serverContent = json.optJSONObject("serverContent")
            val modelTurn = serverContent?.optJSONObject("modelTurn")
            val parts = modelTurn?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val inlineData = parts.getJSONObject(i).optJSONObject("inlineData")
                    val b64 = inlineData?.optString("data")
                    if (!b64.isNullOrEmpty()) {
                        val pcm = Base64.decode(b64, Base64.DEFAULT)
                        audioTrack?.write(pcm, 0, pcm.size)
                    }
                }
            }

            val toolCall = json.optJSONObject("toolCall")
            val functionCalls = toolCall?.optJSONArray("functionCalls")
            if (functionCalls != null) {
                val responses = JSONArray()
                for (i in 0 until functionCalls.length()) {
                    val call = functionCalls.getJSONObject(i)
                    val id = call.optString("id")
                    val name = call.optString("name")
                    val args = call.optJSONObject("args")
                    val ordem = args?.optString("ordem").orEmpty()

                    if (name == "executar_no_celular" && ordem.isNotBlank()) {
                        CoroutineScope(Dispatchers.Main).launch {
                            onPhoneCommand(ordem)
                        }
                    }

                    responses.put(JSONObject().apply {
                        put("id", id)
                        put("name", name)
                        put("response", JSONObject().apply {
                            put("result", "Ordem enviada para execução no celular: $ordem")
                        })
                    })
                }
                val reply = JSONObject().apply {
                    put("toolResponse", JSONObject().apply {
                        put("functionResponses", responses)
                    })
                }
                ws.send(reply.toString())
            }
        } catch (_: Exception) {}
    }

    private fun startAudioOutput() {
        val sampleRate = 24000
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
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
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build().apply { play() }
    }

    @SuppressLint("MissingPermission")
    private fun startAudioInput(ws: WebSocket) {
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2
        )
        audioRecord?.startRecording()

        recordJob = CoroutineScope(Dispatchers.IO).launch {
            val buffer = ByteArray(2048)
            while (isActive && _isConnected.value) {
                val read = audioRecord?.read(buffer, 0, buffer.size) ?: 0
                if (read > 0) {
                    val b64 = Base64.encodeToString(buffer, 0, read, Base64.NO_WRAP)
                    val msg = JSONObject().apply {
                      put("realtimeInput", JSONObject().apply {
put("mediaChunks", JSONArray().apply {
put(JSONObject().apply {
put("mimeType", "audio/pcm;rate=16000")
put("data", b64)
})
})
})
}
ws.send(msg.toString())
}
}
}
}
    fun stop() {
        _isConnected.value = false
        try { recordJob?.cancel() } catch (_: Exception) {}
        try { audioRecord?.stop(); audioRecord?.release() } catch (_: Exception) {}
        try { audioTrack?.stop(); audioTrack?.release() } catch (_: Exception) {}
        try { webSocket?.close(1000, "closed") } catch (_: Exception) {}
        audioRecord = null
        audioTrack = null
        webSocket = null
    }
    
}
