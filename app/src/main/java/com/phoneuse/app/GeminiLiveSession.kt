package com.phoneuse.app

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.util.Base64
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

object GeminiLiveSession {
    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected

    private val _isMuted = MutableStateFlow(false)
    val isMuted: StateFlow<Boolean> = _isMuted

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking

    private val _liveTranscript = MutableStateFlow("")
    val liveTranscript: StateFlow<String> = _liveTranscript

    private var lastSpeechEndMs = 0L
    private val audioQueue = LinkedBlockingQueue<ByteArray>()
    private var playbackJob: Job? = null

    private var webSocket: WebSocket? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var recordJob: Job? = null
    private var appContext: Context? = null
    private var phoneCommandCallback: ((String) -> Unit)? = null
    private var btScoActive = false
    private var activeCommDevice: AudioDeviceInfo? = null

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .build()

    fun toggleMute() {
        _isMuted.value = !_isMuted.value
    }

    fun sendTextInCall(text: String): Boolean {
        val ws = webSocket ?: return false
        if (!_isConnected.value || text.isBlank()) return false
        val msg = JSONObject().apply {
            put("clientContent", JSONObject().apply {
                put("turns", JSONArray().apply {
                    put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().apply {
                            put(JSONObject().apply { put("text", text.trim()) })
                        })
                    })
                })
                put("turnComplete", true)
            })
        }
        return ws.send(msg.toString())
    }

        fun saveLiveApiKey(context: Context, key: String) {
        context.applicationContext.getSharedPreferences("live_voice_prefs", Context.MODE_PRIVATE)
            .edit().putString("gemini_key", key.trim()).apply()
    }

    fun getLiveApiKey(context: Context): String {
        val saved = context.applicationContext.getSharedPreferences("live_voice_prefs", Context.MODE_PRIVATE)
            .getString("gemini_key", "").orEmpty().trim()
        if (saved.length > 10) return saved

        val prefsDir = File(context.applicationInfo.dataDir, "shared_prefs")
        val fileNames = prefsDir.listFiles()?.map { it.nameWithoutExtension }.orEmpty()
        for (name in fileNames) {
            val plainPrefs = runCatching { context.getSharedPreferences(name, Context.MODE_PRIVATE) }.getOrNull()
            plainPrefs?.all?.values?.forEach { v ->
                val s = v?.toString()?.trim().orEmpty()
                if (s.startsWith("AIza")) return s
            }
        }
        return ""
    }

    fun getSavedVolume(context: Context): Float {
        return context.applicationContext.getSharedPreferences("live_voice_prefs", Context.MODE_PRIVATE)
            .getFloat("call_vol", 0.5f).coerceIn(0.05f, 1.0f)
    }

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
        stop()
        val ctx = context.applicationContext
        appContext = ctx
        phoneCommandCallback = onPhoneCommand

        val apiKey = getLiveApiKey(ctx)
        if (apiKey.isBlank()) {
            Toast.makeText(context, "Cole sua chave do Gemini no botão Voz!", Toast.LENGTH_LONG).show()
            return
        }

        GiovannaHabits.init(ctx)
        enableFullDuplexBluetooth(ctx)
        setupAudioTrack(ctx)
        _isConnected.value = true
        Toast.makeText(context, "Conectando voz + ferramentas...", Toast.LENGTH_SHORT).show()

        val host = listOf("generativelanguage", "googleapis", "com").joinToString(".")
        val wsUrl = "wss://$host/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"

        val request = Request.Builder().url(wsUrl).build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                val habitsBlock = GiovannaHabits.getPromptBlock()
                val sysText = buildString {
                    append("Você é a Giovanna, assistente pessoal do Eduardo. Fale de forma natural, calorosa, direta e em português do Brasil. ")
                    append("Você TEM acesso real ao Termux, ao celular, à internet, às notificações e à memória permanente através das suas ferramentas (termux_run, executar_tarefa_celular, save_habit, preview_3d_file, web_search e reply_notification). ")
                    append("Sempre que o Eduardo pedir para rodar algo no Termux, pesquisar algo, mexer no celular ou guardar um aprendizado da conversa, chame a ferramenta correspondente imediatamente. ")
                    append("APRENDIZADO CONTÍNUO: Quando o Eduardo ensinar algo novo, corrigir um procedimento ou definir uma preferência, use `save_habit` automaticamente para lembrar nas próximas conversas. ")
                    append("TRAVA PREVENTIVA OBRIGATÓRIA: Se o Eduardo falar algo no calor do momento ou pedir algo que possa causar dor de cabeça depois (apagar arquivos/pastas com rm, sobrescrever projetos prontos sem backup, encerrar processos críticos, enviar mensagens externas, ações financeiras ou apagar/contradizer memórias), NÃO execute ainda — explique o risco em uma frase curta e pergunte se ele confirma antes de chamar a ferramenta.")
                    append(habitsBlock)
                }

                val toolsArray = buildToolsArray()
                val setupMsg = JSONObject().apply {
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
                        put("outputAudioTranscription", JSONObject())
                        put("systemInstruction", JSONObject().apply {
                            put("parts", JSONArray().apply {
                                put(JSONObject().apply { put("text", sysText) })
                            })
                        })
                        put("tools", toolsArray)
                    })
                }
                ws.send(setupMsg.toString())
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleServerJson(text)
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                handleServerJson(bytes.utf8())
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                CoroutineScope(Dispatchers.Main).launch {
                    Toast.makeText(ctx, "Falha na chamada ao vivo: ${t.message}", Toast.LENGTH_LONG).show()
                    stop()
                }
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                CoroutineScope(Dispatchers.Main).launch {
                    if (reason.isNotBlank()) {
                        Toast.makeText(ctx, "Chamada encerrada ($code): $reason", Toast.LENGTH_LONG).show()
                    }
                    stop()
                }
            }
        })
    }

        private fun buildToolsArray(): JSONArray {
        return JSONArray().apply {
            put(JSONObject().apply {
                put("functionDeclarations", JSONArray().apply {
                    put(JSONObject().apply {
                        put("name", "termux_run")
                        put("description", "Executa um comando shell ou script Python no Termux local em segundo plano.")
                        put("parameters", JSONObject().apply {
                            put("type", "OBJECT")
                            put("properties", JSONObject().apply {
                                put("comando", JSONObject().apply { put("type", "STRING"); put("description", "Comando bash/python para rodar no Termux") })
                            })
                            put("required", JSONArray().apply { put("comando") })
                        })
                    })
                    put(JSONObject().apply {
                        put("name", "executar_tarefa_celular")
                        put("description", "Executa uma ação na tela do Android (abrir app, clicar, digitar, navegar).")
                        put("parameters", JSONObject().apply {
                            put("type", "OBJECT")
                            put("properties", JSONObject().apply {
                                put("tarefa", JSONObject().apply { put("type", "STRING"); put("description", "Descrição clara da ação no celular") })
                            })
                            put("required", JSONArray().apply { put("tarefa") })
                        })
                    })
                    put(JSONObject().apply {
                        put("name", "save_habit")
                        put("description", "Salva permanentemente na memória uma preferência, comando, pasta ou aprendizado importante da conversa.")
                        put("parameters", JSONObject().apply {
                            put("type", "OBJECT")
                            put("properties", JSONObject().apply {
                                put("regra", JSONObject().apply { put("type", "STRING"); put("description", "Regra ou aprendizado claro para lembrar sempre") })
                            })
                            put("required", JSONArray().apply { put("regra") })
                        })
                    })
                    put(JSONObject().apply {
                        put("name", "preview_3d_file")
                        put("description", "Abre o visualizador 3D interativo na tela para um arquivo .glb ou .obj.")
                        put("parameters", JSONObject().apply {
                            put("type", "OBJECT")
                            put("properties", JSONObject().apply {
                                put("file_path", JSONObject().apply { put("type", "STRING"); put("description", "Caminho completo do arquivo .glb ou .obj") })
                            })
                            put("required", JSONArray().apply { put("file_path") })
                        })
                    })
                    put(JSONObject().apply {
                        put("name", "web_search")
                        put("description", "Pesquisa informações atualizadas na internet em segundo plano sem abrir o navegador.")
                        put("parameters", JSONObject().apply {
                            put("type", "OBJECT")
                            put("properties", JSONObject().apply {
                                put("query", JSONObject().apply { put("type", "STRING"); put("description", "Termo de busca") })
                            })
                            put("required", JSONArray().apply { put("query") })
                        })
                    })
                    put(JSONObject().apply {
                        put("name", "reply_notification")
                        put("description", "Responde diretamente a uma notificação de mensagem recente em segundo plano.")
                        put("parameters", JSONObject().apply {
                            put("type", "OBJECT")
                            put("properties", JSONObject().apply {
                                put("app_ou_contato", JSONObject().apply { put("type", "STRING"); put("description", "Nome do contato ou app") })
                                put("mensagem", JSONObject().apply { put("type", "STRING"); put("description", "Texto da resposta") })
                            })
                            put("required", JSONArray().apply { put("app_ou_contato"); put("mensagem") })
                        })
                    })
                })
            })
        }
        }

            private fun handleServerJson(raw: String) {
        try {
            val root = JSONObject(raw)
            if (root.has("setupComplete")) {
                CoroutineScope(Dispatchers.Main).launch {
                    appContext?.let { enableFullDuplexBluetooth(it) }
                    delay(450L)
                    activeCommDevice?.let { dev ->
                        runCatching { audioTrack?.preferredDevice = dev }
                    }
                    val greetMsg = JSONObject().apply {
                        put("clientContent", JSONObject().apply {
                            put("turns", JSONArray().apply {
                                put(JSONObject().apply {
                                    put("role", "user")
                                    put("parts", JSONArray().apply {
                                        put(JSONObject().apply { put("text", "Oi Giovanna, entrei na chamada de voz.") })
                                    })
                                })
                            })
                            put("turnComplete", true)
                        })
                    }
                    webSocket?.send(greetMsg.toString())
                    webSocket?.let { startMicStreaming(it) }
                }
                return
            }

            val toolCall = root.optJSONObject("toolCall")
            if (toolCall != null) {
                val calls = toolCall.optJSONArray("functionCalls")
                if (calls != null) {
                    CoroutineScope(Dispatchers.IO).launch {
                        val responses = JSONArray()
                        for (i in 0 until calls.length()) {
                            val call = calls.getJSONObject(i)
                            val id = call.optString("id")
                            val name = call.optString("name")
                            val args = call.optJSONObject("args") ?: JSONObject()
                            val resultText = when (name) {
                                "termux_run" -> runTermuxDirect(args.optString("comando"))
                                "save_habit" -> GiovannaHabits.addHabit(args.optString("regra"), appContext)
                                "preview_3d_file" -> GiovannaConnectors.openLocalPreview(args.optString("file_path"))
                                "web_search", "reply_notification", "executar_tarefa_celular" -> {
                                    val t = when (name) {
                                        "web_search" -> "Pesquisar na internet: ${args.optString("query")}"
                                        "reply_notification" -> "Responder notificação de ${args.optString("app_ou_contato")}: ${args.optString("mensagem")}"
                                        else -> args.optString("tarefa")
                                    }
                                    CoroutineScope(Dispatchers.Main).launch { phoneCommandCallback?.invoke(t) }
                                    "Ação iniciada na tela: $t"
                                }
                                else -> "Ferramenta desconhecida: $name"
                            }

                            responses.put(JSONObject().apply {
                                put("id", id)
                                put("name", name)
                                put("response", JSONObject().apply { put("result", resultText) })
                            })
                        }
                        val toolResp = JSONObject().apply {
                            put("toolResponse", JSONObject().apply { put("functionResponses", responses) })
                        }
                        webSocket?.send(toolResp.toString())
                    }
                }
                return
            }

            val serverContent = root.optJSONObject("serverContent") ?: return
            val outTrans = serverContent.optJSONObject("outputTranscription")?.optString("text").orEmpty()
            if (outTrans.isNotEmpty()) {
                _liveTranscript.value = _liveTranscript.value + outTrans
            }
            if (serverContent.optBoolean("turnComplete", false)) {
                _isSpeaking.value = false
                lastSpeechEndMs = System.currentTimeMillis()
                val finalLine = _liveTranscript.value.trim()
                if (finalLine.isNotEmpty()) {
                    _liveTranscript.value = "$finalLine\n"
                }
            }
            if (serverContent.optBoolean("interrupted", false)) {
                return
            }
            val modelTurn = serverContent.optJSONObject("modelTurn") ?: return
            val parts = modelTurn.optJSONArray("parts") ?: return
            for (i in 0 until parts.length()) {
                val part = parts.getJSONObject(i)
                val partText = part.optString("text")
                if (partText.isNotEmpty()) {
                    _liveTranscript.value = _liveTranscript.value + partText
                }
                val inlineData = part.optJSONObject("inlineData") ?: continue
                val mime = inlineData.optString("mimeType")
                val b64 = inlineData.optString("data")
                if (mime.startsWith("audio/pcm") && b64.isNotBlank()) {
                    _isSpeaking.value = true
                    lastSpeechEndMs = System.currentTimeMillis()
                    val pcmBytes = Base64.decode(b64, Base64.DEFAULT)
                    audioQueue.offer(pcmBytes)
                }
            }
        } catch (_: Exception) {}
    }

    private fun setupAudioTrack(context: Context) {
        audioQueue.clear()
        val minBuf = AudioTrack.getMinBufferSize(24000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val savedVol = getSavedVolume(context)
        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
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
            .setBufferSizeInBytes(minBuf * 8)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build().apply {
                activeCommDevice?.let { runCatching { preferredDevice = it } }
                setVolume(savedVol)
                play()
            }
        playbackJob?.cancel()
        playbackJob = CoroutineScope(Dispatchers.IO).launch {
            while (isActive && _isConnected.value) {
                val chunk = audioQueue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                runCatching { audioTrack?.write(chunk, 0, chunk.size) }
            }
        }
    }

        @SuppressLint("MissingPermission")
    private fun startMicStreaming(ws: WebSocket) {
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2
        )

        activeCommDevice?.let { dev ->
            runCatching { audioRecord?.preferredDevice = dev }
        }

        val sessionId = audioRecord?.audioSessionId ?: 0
        if (sessionId != 0) {
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }
        }

        audioRecord?.startRecording()
        recordJob = CoroutineScope(Dispatchers.IO).launch {
            val buffer = ByteArray(2048)
            while (isActive && _isConnected.value) {
                val read = audioRecord?.read(buffer, 0, buffer.size) ?: -1
                val suppressEcho = _isSpeaking.value || (System.currentTimeMillis() - lastSpeechEndMs < 450L)
                if (read > 0 && !_isMuted.value && !suppressEcho) {
                    val b64 = Base64.encodeToString(buffer, 0, read, Base64.NO_WRAP)
                    val chunk = JSONObject().apply {
                        put("realtimeInput", JSONObject().apply {
                            put("mediaChunks", JSONArray().apply {
                                put(JSONObject().apply {
                                    put("mimeType", "audio/pcm;rate=16000")
                                    put("data", b64)
                                })
                            })
                        })
                    }
                    ws.send(chunk.toString())
                }
            }
        }
    }

    private fun enableFullDuplexBluetooth(context: Context) {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val btDevice = am.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                } ?: am.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET
                }
                if (btDevice != null) {
                    am.setCommunicationDevice(btDevice)
                    activeCommDevice = btDevice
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

    private fun disableFullDuplexBluetooth() {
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
        activeCommDevice = null
        btScoActive = false
    }

    fun setCallVolume(context: Context, level: Float) {
        val clamped = level.coerceIn(0.05f, 1.0f)
        context.applicationContext.getSharedPreferences("live_voice_prefs", Context.MODE_PRIVATE)
            .edit().putFloat("call_vol", clamped).apply()
        runCatching { audioTrack?.setVolume(clamped) }
        runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val maxVoice = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
            val target = (maxVoice * clamped).toInt().coerceIn(1, maxVoice)
            am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, target, 0)
        }
    }

    fun stop() {
        _isConnected.value = false
        _isMuted.value = false
        _isSpeaking.value = false
        try { recordJob?.cancel() } catch (_: Exception) {}
        try { playbackJob?.cancel() } catch (_: Exception) {}
        audioQueue.clear()
        _liveTranscript.value = ""
        try { echoCanceler?.release(); echoCanceler = null } catch (_: Exception) {}
        try { noiseSuppressor?.release(); noiseSuppressor = null } catch (_: Exception) {}
        try { audioRecord?.stop(); audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null
        try { audioTrack?.stop(); audioTrack?.release() } catch (_: Exception) {}
        audioTrack = null
        try { webSocket?.close(1000, "Ended") } catch (_: Exception) {}
        webSocket = null
        disableFullDuplexBluetooth()
    }

    private fun runTermuxDirect(comando: String): String {
        return try {
            val url = java.net.URL("http://127.0.0.1:8080")
            val conn = (url.openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 5000
                readTimeout = 30000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            val payload = JSONObject().apply { put("comando", comando) }.toString()
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
            val raw = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            conn.disconnect()
            JSONObject(raw).optString("resposta", raw).ifBlank { "Comando executado no Termux." }
        } catch (e: Exception) {
            "Erro ao conectar no Termux (127.0.0.1:8080): ${e.message}"
        }
    }
}
