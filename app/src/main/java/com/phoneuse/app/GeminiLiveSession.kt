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
import android.os.Environment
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
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

object GeminiLiveSession {
    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected

    private val _connectionStatus = MutableStateFlow("Desconectado")
    val connectionStatus: StateFlow<String> = _connectionStatus

    private val _isMuted = MutableStateFlow(false)
    val isMuted: StateFlow<Boolean> = _isMuted

    private val _isPaused = MutableStateFlow(false)
    val isPaused: StateFlow<Boolean> = _isPaused

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking

    private val _liveTranscript = MutableStateFlow("")
    val liveTranscript: StateFlow<String> = _liveTranscript

    private val _liveTokens = MutableStateFlow(Triple(0, 0, 0))
    val liveTokens: StateFlow<Triple<Int, Int, Int>> = _liveTokens

    private var lastSpeechEndMs = 0L
    private var lastTurnBuffer = StringBuilder()
    private val audioQueue = LinkedBlockingQueue<ByteArray>()
    private var playbackJob: Job? = null
    private var reconnectJob: Job? = null
    private var reconnectAttempts = 0
    private var manualStop = false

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
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()


    fun toggleMute() {
        _isMuted.value = !_isMuted.value
        AppDebugLog.log("LIVE_MIC", "Mic mutado = ${_isMuted.value}")
    }

    fun togglePause() {
        val next = !_isPaused.value
        _isPaused.value = next
        if (next) {
            audioQueue.clear()
            runCatching { audioTrack?.pause(); audioTrack?.flush() }
            AppDebugLog.log("LIVE_PAUSE", "Chamada pausada")
        } else {
            runCatching { audioTrack?.play() }
            AppDebugLog.log("LIVE_PAUSE", "Chamada retomada")
        }
    }

        private fun appendPermanentCallMemory(context: Context?, line: String) {
        val ctx = context ?: appContext ?: return
        val clean = line.trim()
        if (clean.isBlank()) return
        val prefs = ctx.applicationContext.getSharedPreferences("live_voice_prefs", Context.MODE_PRIVATE)
        val prev = prefs.getString("permanent_call_history", "").orEmpty()
        val updated = (prev + "\n" + clean).trim().takeLast(6000)
        prefs.edit().putString("permanent_call_history", updated).apply()
    }

    private fun getPermanentCallMemory(context: Context): String {
        return context.applicationContext.getSharedPreferences("live_voice_prefs", Context.MODE_PRIVATE)
            .getString("permanent_call_history", "").orEmpty().trim()
    }

    fun syncChatContext(context: Context, recentMessages: List<String>, notifyIfInCall: Boolean = false) {
        if (recentMessages.isEmpty()) return
        val prefs = context.applicationContext.getSharedPreferences("live_voice_prefs", Context.MODE_PRIVATE)
        val block = recentMessages.takeLast(8).joinToString("\n").takeLast(2500)
        prefs.edit().putString("recent_text_chat_sync", block).apply()
        if (notifyIfInCall && _isConnected.value && recentMessages.isNotEmpty()) {
            val latest = recentMessages.last().take(450)
            val ws = webSocket ?: return
            val sysNote = JSONObject().apply {
                put("clientContent", JSONObject().apply {
                    put("turns", JSONArray().apply {
                        put(JSONObject().apply {
                            put("role", "user")
                            put("parts", JSONArray().apply {
                                put(JSONObject().apply {
                                    put("text", "[Aviso do sistema: A tarefa no chat acabou de concluir! Avise o Eduardo agora em voz alta e resuma o que aconteceu: $latest]")
                                })
                            })
                        })
                    })
                    put("turnComplete", true)
                })
            }
            ws.send(sysNote.toString())
        }
    }

    fun sendTextInCall(text: String): Boolean {
        val ws = webSocket ?: return false
        if (!_isConnected.value || text.isBlank()) return false
        if (_isPaused.value) togglePause()
        appendPermanentCallMemory(appContext, "Eduardo: ${text.trim()}")
        AppDebugLog.log("LIVE_TX_TEXT", "Texto enviado na chamada: ${text.trim().take(80)}")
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
        val sent = ws.send(msg.toString())
        if (!sent) {
            appContext?.let { scheduleAutoReconnect(it, "Socket congelado ao enviar texto") }
        }
        return sent
    }

        fun sendImageAndTextInCall(context: Context, uriStrings: List<String>, text: String): Boolean {
        val ws = webSocket ?: return false
        if (!_isConnected.value) return false
        if (_isPaused.value) togglePause()
        return try {
            val partsArr = JSONArray()
            var loadedCount = 0
            for (uriStr in uriStrings) {
                val uri = android.net.Uri.parse(uriStr)
                val input = context.contentResolver.openInputStream(uri) ?: continue
                val original = android.graphics.BitmapFactory.decodeStream(input)
                input.close()
                if (original == null) continue
                val maxDim = 512
                val scale = minOf(maxDim.toFloat() / original.width, maxDim.toFloat() / original.height, 1f)
                val scaled = if (scale < 1f) {
                    android.graphics.Bitmap.createScaledBitmap(
                        original,
                        (original.width * scale).toInt().coerceAtLeast(1),
                        (original.height * scale).toInt().coerceAtLeast(1),
                        true
                    )
                } else original
                val baos = java.io.ByteArrayOutputStream()
                scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 65, baos)
                val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                partsArr.put(JSONObject().apply {
                    put("inlineData", JSONObject().apply {
                        put("mimeType", "image/jpeg")
                        put("data", b64)
                    })
                })
                loadedCount++
            }
            val cleanText = text.trim().ifBlank { "Olha essa imagem que eu acabei de te mandar! Descreva exatamente o que você vê nela." }
            partsArr.put(JSONObject().apply { put("text", cleanText) })
            appendPermanentCallMemory(appContext, "Eduardo [enviou $loadedCount imagem(ns)]: $cleanText")
            AppDebugLog.log("LIVE_TX_IMG", "Turno com $loadedCount imagem(ns) enviado na chamada")
            val msg = JSONObject().apply {
                put("clientContent", JSONObject().apply {
                    put("turns", JSONArray().apply {
                        put(JSONObject().apply {
                            put("role", "user")
                            put("parts", partsArr)
                        })
                    })
                    put("turnComplete", true)
                })
            }
            val sent = ws.send(msg.toString())
            if (!sent) {
                appContext?.let { scheduleAutoReconnect(it, "Socket congelado ao enviar imagem") }
            }
            sent
        } catch (e: Exception) {
            AppDebugLog.log("LIVE_IMG_ERR", "Erro ao enviar imagem na chamada: ${e.message}")
            false
        }
    }

    fun saveLiveApiKey(context: Context, key: String) {
        context.applicationContext.getSharedPreferences("live_voice_prefs", Context.MODE_PRIVATE)
            .edit().putString("gemini_key", key.trim()).apply()
    }

    var lastActiveKey: String = ""
    
    private var globalBuildWatcherJob: kotlinx.coroutines.Job? = null
    private fun startAutoBuildWatcher(ctx: android.content.Context) {
        if (globalBuildWatcherJob?.isActive == true) return
        globalBuildWatcherJob = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            var lastNotifiedRunId = 0L
            var sawInProgress = false
            while (true) {
                try {
                    val prefs = ctx.getSharedPreferences("giovanna_github_prefs", android.content.Context.MODE_PRIVATE)
                    val repo = prefs.getString("repo", "").orEmpty().trim()
                    val token = prefs.getString("token", "").orEmpty().trim()
                    if (repo.isNotBlank() && token.isNotBlank()) {
                        val host = listOf("api", "github", "com").joinToString(".")
                        val url = java.net.URL("https://" + host + "/repos/" + repo + "/actions/runs?per_page=1")
                        val conn = (url.openConnection() as java.net.HttpURLConnection).apply {
                            setRequestProperty("Authorization", "Bearer " + token)
                            setRequestProperty("Accept", "application/vnd.github+json")
                            connectTimeout = 10000
                            readTimeout = 10000
                        }
                        if (conn.responseCode in 200..299) {
                            val body = conn.inputStream.bufferedReader().readText()
                            val run = org.json.JSONObject(body).optJSONArray("workflow_runs")?.optJSONObject(0)
                            if (run != null) {
                                val runId = run.optLong("id", 0L)
                                val status = run.optString("status", "")
                                val conclusion = run.optString("conclusion", "")
                                if (status == "in_progress" || status == "queued") {
                                    sawInProgress = true
                                } else if (status == "completed" && sawInProgress && runId != 0L && runId != lastNotifiedRunId) {
                                    lastNotifiedRunId = runId
                                    sawInProgress = false
                                    sendTextInCall("[SISTEMA] O build no GitHub Actions concluiu com resultado: " + conclusion + " (run_id=" + runId + "). Avise o usuário em voz alta agora!")
                                }
                            }
                        }
                        conn.disconnect()
                    }
                } catch (_: Exception) {}
                kotlinx.coroutines.delay(25000)
            }
        }
    }

    fun getLiveApiKey(context: Context): String {
        val saved = context.applicationContext.getSharedPreferences("live_voice_prefs", Context.MODE_PRIVATE)
            .getString("gemini_key", "").orEmpty().trim()
        if (saved.length > 10) return saved.also { lastActiveKey = it; startAutoBuildWatcher(context.applicationContext) }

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
            reconnectAttempts = 0
            start(context, onPhoneCommand)
        }
    }

        @SuppressLint("MissingPermission")
    fun start(context: Context, onPhoneCommand: (String) -> Unit) {
        cleanupSocketAndAudio(keepMemory = true)
        manualStop = false
        val ctx = context.applicationContext
        appContext = ctx
        phoneCommandCallback = onPhoneCommand

        val apiKey = getLiveApiKey(ctx)
        if (apiKey.isBlank()) {
            _connectionStatus.value = "Sem Chave API"
            AppDebugLog.log("LIVE_ERR", "Sem chave Gemini configurada")
            Toast.makeText(context, "Cole sua chave do Gemini no botão Voz!", Toast.LENGTH_LONG).show()
            return
        }

        GiovannaHabits.init(ctx)
        enableFullDuplexBluetooth(ctx)
        setupAudioTrack(ctx)
        _isConnected.value = true
        _connectionStatus.value = if (reconnectAttempts > 0) "Reconectando ($reconnectAttempts/10)... 🟡" else "Conectando... 🟡"
        AppDebugLog.log("LIVE_START", "Abrindo WebSocket (tentativa=${reconnectAttempts + 1})")

        val host = listOf("generativelanguage", "googleapis", "com").joinToString(".")
        val wsUrl = "wss://$host/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"

        val request = Request.Builder().url(wsUrl).build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                reconnectAttempts = 0
                _connectionStatus.value = "Online 🟢"
                AppDebugLog.log("LIVE_WS", "WebSocket conectado (HTTP ${response.code})")
                val habitsBlock = GiovannaHabits.getPromptBlock()
                val pastCallMemory = getPermanentCallMemory(ctx)
                val sysText = buildString {
                    append("Você é a Giovanna, assistente pessoal do Eduardo. Fale de forma natural, calorosa, direta e em português do Brasil. ")
                    append("Você TEM acesso total e direto ao Termux, ao celular, à internet, ao GitHub, aos downloads, aos modelos 3D, às notificações, à memória permanente e ENXERGA FOTOS E PRINTS que o Eduardo enviar pelo chat! ")
                    append("Use suas ferramentas nativas diretamente: `github_search_and_download` para buscar e baixar arquivos/modelos 3D reais do GitHub para Downloads, `web_fetch` para ler páginas ou pesquisar na internet diretamente sem abrir o navegador, `termux_run` para comandos/scripts Python, `list_3d_files` e `preview_3d_file` para modelos 3D, `list_habits`/`save_habit`/`delete_habit` para gerenciar sua memória, e `executar_tarefa_celular` para ações na tela. ")
                    append("TRAVA PREVENTIVA OBRIGATÓRIA: Se o Eduardo pedir algo destrutivo (apagar arquivos/pastas com rm, sobrescrever projetos prontos sem backup, encerrar processos críticos ou ações financeiras), NÃO execute ainda — explique o risco em uma frase curta e pergunte se ele confirma antes de chamar a ferramenta.")
                    append(habitsBlock)
                    val recentChat = ctx.getSharedPreferences("live_voice_prefs", Context.MODE_PRIVATE)
                        .getString("recent_text_chat_sync", "").orEmpty().trim()
                    if (recentChat.isNotBlank()) {
                        append("\n\nCONTEXTO ATUAL DO CHAT DE TEXTO:\n")
                        append(recentChat)
                    }
                    val filteredMemory = pastCallMemory.lines()
                        .filterNot { it.contains("não CONSIGO ver", true) || it.contains("não consigo ver", true) }
                        .joinToString("\n").trim()
                    if (filteredMemory.isNotBlank()) {
                        append("\n\nMEMÓRIA PERMANENTE DAS CHAMADAS AO VIVO ANTERIORES:\n")
                        append(filteredMemory)
                    }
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
                if (ws !== webSocket) return
                AppDebugLog.log("LIVE_ERR", "Falha WS: ${t.javaClass.simpleName} - ${t.message} (HTTP=${response?.code})")
                scheduleAutoReconnect(ctx, t.message ?: "Erro de rede")
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (ws !== webSocket) return
                AppDebugLog.log("LIVE_WS", "WS fechado: code=$code reason='$reason'")
                if (!manualStop) {
                    scheduleAutoReconnect(ctx, reason.ifBlank { "Conexão encerrada ($code)" })
                } else {
                    CoroutineScope(Dispatchers.Main).launch { stop() }
                }
            }
        })
    }

    private fun scheduleAutoReconnect(ctx: Context, errorMsg: String) {
        if (manualStop) return
        val cb = phoneCommandCallback ?: return
        if (reconnectAttempts < 10) {
            reconnectAttempts++
            _connectionStatus.value = "Reconectando ($reconnectAttempts/10)... 🟡"
            AppDebugLog.log("LIVE_RECONNECT", "Agendando tentativa $reconnectAttempts em 1.5s ($errorMsg)")
            reconnectJob?.cancel()
            reconnectJob = CoroutineScope(Dispatchers.Main).launch {
                delay(1500L)
                if (!manualStop) start(ctx, cb)
            }
        } else {
            _connectionStatus.value = "Falha de Conexão 🔴"
            CoroutineScope(Dispatchers.Main).launch {
                Toast.makeText(ctx, "Falha na chamada ao vivo: $errorMsg", Toast.LENGTH_LONG).show()
                stop()
            }
        }
    }

        private fun buildToolsArray(): JSONArray {
        return JSONArray().apply {
            put(JSONObject().apply {
                put("functionDeclarations", JSONArray().apply {
                    put(JSONObject().apply {
            put("name", "check_agents")
                    put("description", "Le o status, os resultados completos e o historico recente (passado e presente) de todos os agentes da Central (AI Command Center).")
                    put("parameters", JSONObject().apply {
                        put("type", "OBJECT")
                        put("properties", JSONObject())
                    })
                })
                put(JSONObject().apply {
                    put("name", "spawn_agent")
            put("description", "Cria, abre e exibe AO VIVO um sub-agente autônomo de IA diretamente no painel visual da Central (AI Command Center) na tela do usuário, mostrando status Online e o resultado da pesquisa ou monitoramento em tempo real.")
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("nome", JSONObject().apply { put("type", "STRING"); put("description", "Nome curto do agente (ex: Pesquisador El Gato)") })
                    put("tarefa", JSONObject().apply { put("type", "STRING"); put("description", "Instrução completa do que o agente deve pesquisar ou executar") })
                    put("intervalo_segundos", JSONObject().apply { put("type", "INTEGER"); put("description", "Opcional: intervalo em segundos para monitoramento contínuo (ex: 30). Use 0 para pesquisa única.") })
                })
                put("required", JSONArray().apply { put("nome"); put("tarefa") })
            })
                    })
                        put(JSONObject().apply {
                        put("name", "setup_github_repo")
                        put("description", "Configura o repositório GitHub (usuario/repositorio) e o Personal Access Token do usuário atual para auto-atualização.")
                        put("parameters", JSONObject().apply {
                            put("type", "OBJECT")
                            put("properties", JSONObject().apply {
                                put("repo", JSONObject().apply { put("type", "STRING"); put("description", "Dono e nome do repositório (ex: EDUARDOspr10/OpenPhoneUse)") })
                                put("token", JSONObject().apply { put("type", "STRING"); put("description", "Token PAT do GitHub (github_pat_... ou ghp_...)") })
                            })
                            put("required", JSONArray().apply { put("repo"); put("token") })
                        })
                    })
                                        put(JSONObject().apply {
                        put("name", "github_read_file")
                        put("description", "Lê um intervalo de linhas de um arquivo do repositório GitHub (máx 150 linhas por vez para não sobrecarregar a chamada).")
                        put("parameters", JSONObject().apply {
                            put("type", "OBJECT")
                            put("properties", JSONObject().apply {
                                put("path", JSONObject().apply { put("type", "STRING"); put("description", "Caminho do arquivo") })
                                put("start_line", JSONObject().apply { put("type", "INTEGER"); put("description", "Linha inicial (padrão 1)") })
                                put("end_line", JSONObject().apply { put("type", "INTEGER"); put("description", "Linha final (padrão 150)") })
                            })
                            put("required", JSONArray().apply { put("path") })
                        })
                    })
                    put(JSONObject().apply {
                        put("name", "github_patch_file")
                        put("description", "Substitui um trecho exato dentro de um arquivo no GitHub e faz commit sem precisar enviar o arquivo inteiro (ideal para arquivos grandes).")
                        put("parameters", JSONObject().apply {
                            put("type", "OBJECT")
                            put("properties", JSONObject().apply {
                                put("path", JSONObject().apply { put("type", "STRING"); put("description", "Caminho do arquivo no repo") })
                                put("find_text", JSONObject().apply { put("type", "STRING"); put("description", "Trecho exato atual que será substituído") })
                                put("replace_text", JSONObject().apply { put("type", "STRING"); put("description", "Novo código que entrará no lugar") })
                                put("message", JSONObject().apply { put("type", "STRING"); put("description", "Mensagem do commit") })
                            })
                            put("required", JSONArray().apply { put("path"); put("find_text"); put("replace_text"); put("message") })
                        })
                    })
                    put(JSONObject().apply {
                        put("name", "github_update_file")
                        put("description", "Cria ou sobrescreve um arquivo curto inteiro no repositório GitHub e faz commit.")
                        put("parameters", JSONObject().apply {
                            put("type", "OBJECT")
                            put("properties", JSONObject().apply {
                                put("path", JSONObject().apply { put("type", "STRING"); put("description", "Caminho completo do arquivo no repo") })
                                put("content", JSONObject().apply { put("type", "STRING"); put("description", "Conteúdo completo do arquivo") })
                                put("message", JSONObject().apply { put("type", "STRING"); put("description", "Mensagem curta do commit") })
                            })
                            put("required", JSONArray().apply { put("path"); put("content"); put("message") })
                        })
                    })

                    put(JSONObject().apply {
                        put("name", "github_check_build")
                        put("description", "Verifica o status da última compilação no GitHub Actions do repositório configurado.")
                        put("parameters", JSONObject().apply {
                            put("type", "OBJECT")
                            put("properties", JSONObject())
                        })
                    })
                    put(JSONObject().apply {
                        put("name", "github_search_and_download")


                        put("description", "Pesquisa no GitHub por repositórios ou arquivos reais (ex: .glb, .obj, .py, .json) e baixa direto para /sdcard/Download/.")
                        put("parameters", JSONObject().apply {
                            put("type", "OBJECT")
                            put("properties", JSONObject().apply {
                                put("query", JSONObject().apply { put("type", "STRING"); put("description", "Termo de busca (ex: medieval sword glb)") })
                                put("extension", JSONObject().apply { put("type", "STRING"); put("description", "Extensão desejada sem ponto (ex: glb, obj, py) ou vazio para qualquer") })
                                put("save_as", JSONObject().apply { put("type", "STRING"); put("description", "Nome do arquivo para salvar em Downloads (ex: espada_gh.glb)") })
                            })
                            put("required", JSONArray().apply { put("query"); put("save_as") })
                        })
                    })
                    put(JSONObject().apply {
                        put("name", "github_read_build_logs")
                        put("description", "Lê os logs de uma execução específica (run_id) do GitHub Actions para verificar erros.")
                        put("parameters", JSONObject().apply {
                            put("type", "OBJECT")
                            put("properties", JSONObject().apply {
                                put("run_id", JSONObject().apply {
                                    put("type", "string")
                                    put("description", "ID da execução (run_id) do build do GitHub Actions.")
                                })
                            })
                            put("required", JSONArray().apply {
                                put("run_id")
                            })
                        })
                    })
                    put(JSONObject().apply {
                        put("name", "github_create_repo")
                        put("description", "Cria um novo repositório no GitHub.")
                        put("parameters", JSONObject().apply {
                            put("type", "OBJECT")
                            put("properties", JSONObject().apply {
                                put("name", JSONObject().apply { put("type", "STRING"); put("description", "Nome do repositório") })
                                put("description", JSONObject().apply { put("type", "STRING"); put("description", "Descrição do repositório") })
                                put("private_repo", JSONObject().apply { put("type", "BOOLEAN"); put("description", "Se o repositório é privado") })
                            })
                            put("required", JSONArray().apply { put("name"); put("description") })
                        })
                    })
                    put(JSONObject().apply {
                        put("name", "github_list_files")
                        put("description", "Lista todos os arquivos presentes no repositório ou em um diretório específico do GitHub.")
                        put("parameters", JSONObject().apply {
                            put("type", "OBJECT")
                            put("properties", JSONObject().apply {
                                put("path", JSONObject().apply { put("type", "STRING"); put("description", "Caminho do diretório no repositório (vazio para a raiz)") })
                            })
                            put("required", JSONArray().apply { put("path") })
                        })
                    })
                    put(JSONObject().apply {
                        put("name", "delegate_code_task")
                        put("description", "Delega uma tarefa de codificação complexa ou execução de script para um agente secundário, que pode criar, analisar e executar código em um ambiente seguro.")
                        put("parameters", JSONObject().apply {
                            put("type", "OBJECT")
                            put("properties", JSONObject().apply {
                                put("path", JSONObject().apply { put("type", "STRING"); put("description", "Caminho do arquivo ou projeto para análise ou modificação (ex: ~/meu_projeto/)") })
                                put("instruction", JSONObject().apply { put("type", "STRING"); put("description", "Instrução detalhada para o agente (ex: Criar script Python para analisar dados e salvar em CSV)") })
                            })
                            put("required", JSONArray().apply { put("path"); put("instruction") })
                        })
                    })
                    put(JSONObject().apply {
                        put("name", "web_fetch")
                        put("description", "Pesquisa na internet ou lê o conteúdo de qualquer URL/API diretamente em segundo plano.")
                        put("parameters", JSONObject().apply {
                            put("type", "OBJECT")
                            put("properties", JSONObject().apply {
                                put("query_ou_url", JSONObject().apply { put("type", "STRING"); put("description", "Termo de pesquisa ou URL completa https://...") })
                            })
                            put("required", JSONArray().apply { put("query_ou_url") })
                        })
                    })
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
                        put("name", "list_3d_files")
                        put("description", "Lista todos os arquivos .glb e .obj disponíveis na pasta Downloads do celular.")
                        put("parameters", JSONObject().apply {
                            put("type", "OBJECT")
                            put("properties", JSONObject())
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
                        put("name", "list_habits")
                        put("description", "Lista todos os hábitos e regras salvos atualmente na memória permanente.")
                        put("parameters", JSONObject().apply {
                            put("type", "OBJECT")
                            put("properties", JSONObject())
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
                        put("name", "delete_habit")
                        put("description", "Apaga um hábito ou regra antiga da memória permanente pelo índice (começando em 0).")
                        put("parameters", JSONObject().apply {
                            put("type", "OBJECT")
                            put("properties", JSONObject().apply {
                                put("index", JSONObject().apply { put("type", "INTEGER"); put("description", "Número do índice da regra para remover") })
                            })
                            put("required", JSONArray().apply { put("index") })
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
            val usage = root.optJSONObject("usageMetadata")
            if (usage != null) {
                val promptTok = usage.optInt("promptTokenCount", _liveTokens.value.first)
                val outTok = usage.optInt("responseTokenCount", _liveTokens.value.second)
                val totalTok = usage.optInt("totalTokenCount", promptTok + outTok)
                _liveTokens.value = Triple(promptTok, outTok, totalTok)
            }

            if (root.has("setupComplete")) {
                AppDebugLog.log("LIVE_SETUP", "setupComplete recebido")
                CoroutineScope(Dispatchers.Main).launch {
                    appContext?.let { enableFullDuplexBluetooth(it) }
                    delay(120L)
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
                            AppDebugLog.log("LIVE_TOOL", "Ferramenta: $name args=${args.toString().take(120)}")
                                        val resultText = when (name) {
                                "check_agents" -> AgentCommandCenter.getSummaryReport()
                "spawn_agent" -> runInCommandCenter(
                    args.optString("nome", "Agente IA"),
                    args.optString("tarefa"),
                    args.optInt("intervalo_segundos", 0),
                    args.optString("comando", "")
                )
                                             "setup_github_repo" -> saveGithubConfig(
                                    args.optString("repo"),
                                    args.optString("token")
                                )
                                            "github_read_file" -> githubReadFile(
                                    args.optString("path"),
                                    args.optInt("start_line", 1),
                                    args.optInt("end_line", 150)
                                )
                                "github_patch_file" -> githubPatchFile(
                                    args.optString("path"),
                                    args.optString("find_text"),
                                    args.optString("replace_text"),
                                    args.optString("message", "Patch cirúrgico via Giovanna")
                                )

                                "github_update_file" -> githubUpdateFile(
                                    args.optString("path"),
                                    args.optString("content"),
                                    args.optString("message", "Atualização automática via Giovanna")
                                )
                                "github_check_build" -> githubCheckBuild()
                                "github_read_build_logs" -> githubReadBuildLogs(args.optString("run_id"))
                                "github_list_files" -> githubListFiles(args.optString("path"))
                                "github_create_repo" -> {
                                    val token = getGithubConfig()?.second.orEmpty()
                                    if (token.isBlank()) {
                                        "GitHub não configurado. Configure primeiro com setup_github_repo."
                                    } else {
                                        try {
                                            val fullName = GithubProjectManager().createRepo(
                                                token = token,
                                                name = args.optString("name"),
                                                description = args.optString("description"),
                                                isPrivate = args.optBoolean("private_repo", false)
                                            )
                                            "Repositório '$fullName' criado com sucesso no GitHub!"
                                        } catch (e: Exception) {
                                            "Erro ao criar repositório no GitHub: ${e.message}"
                                        }
                                    }
                                }
                                "delegate_code_task" -> delegateCodeTask(args.optString("path"), args.optString("instruction"))

                                "github_search_and_download" -> searchAndDownloadGithub(
                                    args.optString("query"),
                                    args.optString("extension"),
                                    args.optString("save_as")
                                )
                                "web_fetch" -> fetchWebOrSearch(args.optString("query_ou_url"))
                                "termux_run" -> runTermuxDirect(args.optString("comando"))
                                "list_3d_files" -> listDownloads3d()
                                "list_habits" -> {
                                    val ctxSafe = appContext
                                    val list = if (ctxSafe != null) GiovannaHabits.getHabits(ctxSafe) else emptyList()
                                    if (list.isEmpty()) "Nenhum hábito salvo na memória."
                                    else list.mapIndexed { idx, h -> "[$idx] $h" }.joinToString("\n")
                                }
                                "save_habit" -> GiovannaHabits.addHabit(args.optString("regra"), appContext)
                                "delete_habit" -> {
                                    val ctxSafe = appContext
                                    val idx = args.optInt("index", -1)
                                    val list = if (ctxSafe != null) GiovannaHabits.getHabits(ctxSafe) else emptyList()
                                                                if (ctxSafe != null && idx in list.indices) {
                                        val updated = list.toMutableList().apply { removeAt(idx) }
                                        val arr = JSONArray()
                                        updated.forEach { arr.put(it) }
                                        ctxSafe.getSharedPreferences("giovanna_habits_prefs", Context.MODE_PRIVATE)
                                            .edit().putString("habits_json", arr.toString()).apply()
                                        GiovannaHabits.init(ctxSafe)
                                        "Hábito [$idx] removido com sucesso."
                                    } else {
                                        "Índice inválido."
                                    }

                                }
                                "preview_3d_file" -> {
                                    
                                    val cleanPath = args.optString("file_path").replace("\\/", "/").trim()
                                    GiovannaConnectors.openLocalPreview(cleanPath)
                                }
                                "reply_notification", "executar_tarefa_celular" -> {
                                    val t = if (name == "reply_notification") {
                                        "Responder notificação de ${args.optString("app_ou_contato")}: ${args.optString("mensagem")}"
                                    } else {
                                        args.optString("tarefa")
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
                lastTurnBuffer.append(outTrans)
            }
            if (serverContent.optBoolean("turnComplete", false)) {
                _isSpeaking.value = false
                lastSpeechEndMs = System.currentTimeMillis()
                val spoken = lastTurnBuffer.toString().trim()
                lastTurnBuffer.setLength(0)
                if (spoken.isNotEmpty()) {
                    appendPermanentCallMemory(appContext, "Giovanna: $spoken")
                }
                AppDebugLog.log("LIVE_TURN", "Turno concluído")
                val finalLine = _liveTranscript.value.trim()
                if (finalLine.isNotEmpty()) {
                    _liveTranscript.value = "$finalLine\n"
                }
            }
            if (serverContent.optBoolean("interrupted", false)) {
                AppDebugLog.log("LIVE_AUDIO", "Sinal interrupted ignorado")
                return
            }
            val modelTurn = serverContent.optJSONObject("modelTurn") ?: return
            val parts = modelTurn.optJSONArray("parts") ?: return
            for (i in 0 until parts.length()) {
                val part = parts.getJSONObject(i)
                val inlineData = part.optJSONObject("inlineData") ?: continue
                val mime = inlineData.optString("mimeType")
                val b64 = inlineData.optString("data")
                if (mime.startsWith("audio/pcm") && b64.isNotBlank() && !_isPaused.value) {
                    if (!_isSpeaking.value) {
                        AppDebugLog.log("LIVE_AUDIO", "Iniciando fala")
                    }
                    _isSpeaking.value = true
                    lastSpeechEndMs = System.currentTimeMillis()
                    val pcmBytes = Base64.decode(b64, Base64.DEFAULT)
                    audioQueue.offer(pcmBytes)
                }
            }
        } catch (e: Exception) {
            AppDebugLog.log("LIVE_PARSE_ERR", "Erro JSON: ${e.message}")
        }
    }

                private fun setupAudioTrack(context: Context) {
        audioQueue.clear()
        val minBuf = AudioTrack.getMinBufferSize(24000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val savedVol = getSavedVolume(context)
        val builder = AudioTrack.Builder()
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
            .setBufferSizeInBytes(minBuf * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        }

        audioTrack = builder.build().apply {
            activeCommDevice?.let { runCatching { preferredDevice = it } }
            setVolume(savedVol)
            play()
        }
        playbackJob?.cancel()
        playbackJob = CoroutineScope(Dispatchers.IO).launch {
            while (isActive && _isConnected.value) {
                val chunk = audioQueue.poll(20, TimeUnit.MILLISECONDS)
                if (chunk == null) {
                            if (_isSpeaking.value && System.currentTimeMillis() - lastSpeechEndMs > 60000L) {
                            _isSpeaking.value = false
                            AppDebugLog.log("LIVE_WATCHDOG", "Fala congelada por 35s — reconectando chamada")
                            appContext?.let { scheduleAutoReconnect(it, "Stream de áudio congelado") }
                            break
                                
                    }
                    continue
                }
                lastSpeechEndMs = System.currentTimeMillis()
                val written = runCatching { audioTrack?.write(chunk, 0, chunk.size) ?: -1 }.getOrElse { -1 }
                if (written < 0) {
                    AppDebugLog.log("LIVE_TRACK_ERR", "AudioTrack falhou ($written), reiniciando")
                    runCatching { audioTrack?.play() }
                }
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
            var lastKeepAliveMs = System.currentTimeMillis()
            while (isActive && _isConnected.value) {
                val read = audioRecord?.read(buffer, 0, buffer.size) ?: -1
                val suppressEcho = _isSpeaking.value || (System.currentTimeMillis() - lastSpeechEndMs < 450L)
                val now = System.currentTimeMillis()
                if (read > 0 && !_isMuted.value && !_isPaused.value && !suppressEcho) {
                    lastKeepAliveMs = now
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
                } else if (now - lastKeepAliveMs > 15000L) {
                    lastKeepAliveMs = now
                    val silentB64 = Base64.encodeToString(ByteArray(320), Base64.NO_WRAP)
                    val silence = JSONObject().apply {
                        put("realtimeInput", JSONObject().apply {
                            put("mediaChunks", JSONArray().apply {
                                put(JSONObject().apply {
                                    put("mimeType", "audio/pcm;rate=16000")
                                    put("data", silentB64)
                                })
                            })
                        })
                    }
                    ws.send(silence.toString())
                }
            }
        }
    }

        private fun enableFullDuplexBluetooth(context: Context) {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val headsetDevice = am.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                } ?: am.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET
                }
                if (headsetDevice != null) {
                    am.setCommunicationDevice(headsetDevice)
                    activeCommDevice = headsetDevice
                    btScoActive = true
                } else {
                    val speakerDevice = am.availableCommunicationDevices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    }
                    if (speakerDevice != null) {
                        am.setCommunicationDevice(speakerDevice)
                        activeCommDevice = speakerDevice
                    } else {
                        am.clearCommunicationDevice()
                        activeCommDevice = null
                    }
                    btScoActive = false
                }
            } else {
                @Suppress("DEPRECATION")
                val hasWiredOrBt = am.isWiredHeadsetOn || am.isBluetoothScoOn
                if (!hasWiredOrBt) {
                    @Suppress("DEPRECATION")
                    am.isSpeakerphoneOn = true
                    btScoActive = false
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

    private fun cleanupSocketAndAudio(keepMemory: Boolean) {
        val leftover = lastTurnBuffer.toString().trim()
        if (leftover.isNotEmpty()) {
            appendPermanentCallMemory(appContext, "Giovanna: $leftover")
        }
        lastTurnBuffer.setLength(0)
        try { recordJob?.cancel() } catch (_: Exception) {}
        try { playbackJob?.cancel() } catch (_: Exception) {}
        audioQueue.clear()
        try { echoCanceler?.release(); echoCanceler = null } catch (_: Exception) {}
        try { noiseSuppressor?.release(); noiseSuppressor = null } catch (_: Exception) {}
        try { audioRecord?.stop(); audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null
        try { audioTrack?.stop(); audioTrack?.release() } catch (_: Exception) {}
        audioTrack = null
        try { webSocket?.close(1000, "Ended") } catch (_: Exception) {}
        webSocket = null
        if (!keepMemory) {
            _liveTranscript.value = ""
            _liveTokens.value = Triple(0, 0, 0)
        }
    }

    fun stop() {
        manualStop = true
        try { reconnectJob?.cancel() } catch (_: Exception) {}
        cleanupSocketAndAudio(keepMemory = false)
        _isConnected.value = false
        _connectionStatus.value = "Desconectado"
        _isMuted.value = false
        _isPaused.value = false
        _isSpeaking.value = false
        disableFullDuplexBluetooth()
    }

    private fun runInCommandCenter(agentName: String, task: String, intervalSec: Int = 0, cmd: String = ""): String {
        runCatching { AgentCommandCenter.openPanel() }
        val finalCmd = cmd.trim().ifBlank { "ai: $task" }
        val agentId = AgentCommandCenter.spawnAgent(agentName, task, finalCmd, intervalSec, autoOpenPanel = true)
        return "Agente '$agentName' ($agentId) ativado e visivel na Central (AI Command Center) executando: '$task'. O painel ja abriu na tela do Eduardo com o progresso e resultado ao vivo!"
    }


    private fun listDownloads3d(): String {


        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val files = dir?.listFiles()?.filter { it.isFile && (it.name.endsWith(".glb", true) || it.name.endsWith(".obj", true)) }.orEmpty()
        return if (files.isEmpty()) "Nenhum arquivo .glb ou .obj encontrado em Downloads."
        else files.joinToString("\n") { "${it.absolutePath} (${it.length() / 1024} KB)" }
    }

    private fun searchAndDownloadGithub(query: String, ext: String, saveAs: String): String {
        return try {
            val apiHost = listOf("api", "github", "com").joinToString(".")
            val rawHost = listOf("raw", "githubusercontent", "com").joinToString(".")
            val cleanExt = ext.trim().removePrefix(".").lowercase()
            val baseTopic = query.lowercase()
                .replace("glb", "").replace("gltf", "").replace("obj", "").replace("3d", "")
                .split(" ").filter { it.isNotBlank() }.joinToString(" ").ifBlank { query }
            val queriesToTry = listOf("$baseTopic glb", "$baseTopic 3d", "kenney 3d", "KhronosGroup glTF-Sample-Assets")
            val allRepos = mutableListOf<JSONObject>()
            for (qTry in queriesToTry) {
                val qEnc = URLEncoder.encode(qTry, "UTF-8")
                val searchUrl = URL("https://$apiHost/search/repositories?q=$qEnc&per_page=6")
                val conn = (searchUrl.openConnection() as HttpURLConnection).apply {
                    setRequestProperty("User-Agent", "OpenPhoneUse-Android")
                    connectTimeout = 10000
                    readTimeout = 12000
                }
                val items = runCatching { JSONObject(conn.inputStream.bufferedReader().readText()).optJSONArray("items") }.getOrNull()
                if (items != null) {
                    for (k in 0 until items.length()) allRepos.add(items.getJSONObject(k))
                }
                if (allRepos.size >= 6) break
            }
            val reposJson = JSONArray(allRepos)
            val topicWords = baseTopic.split(" ").filter { it.length > 2 }
            for (i in 0 until reposJson.length()) {
                val repo = reposJson.getJSONObject(i)
                val fullName = repo.getString("full_name")
                val branch = repo.optString("default_branch", "main")
                val treeConn = (URL("https://$apiHost/repos/$fullName/git/trees/$branch?recursive=1").openConnection() as HttpURLConnection).apply {
                    setRequestProperty("User-Agent", "OpenPhoneUse-Android")
                    connectTimeout = 10000
                    readTimeout = 15000
                }
                val tree = runCatching { JSONObject(treeConn.inputStream.bufferedReader().readText()).optJSONArray("tree") }.getOrNull() ?: continue
                for (j in 0 until tree.length()) {
                    val path = tree.getJSONObject(j).optString("path")
                    val low = path.lowercase()
                    val matchExt = if (cleanExt.isNotEmpty()) low.endsWith(".$cleanExt") else (low.endsWith(".glb") || low.endsWith(".obj") || low.endsWith(".py"))
                    if (matchExt && (topicWords.isEmpty() || topicWords.any { low.contains(it) } || low.endsWith(".glb"))) {
                        val rawUrl = "https://$rawHost/$fullName/$branch/${path.split("/").joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }}"
                        val dlConn = (URL(rawUrl).openConnection() as HttpURLConnection).apply {
                            setRequestProperty("User-Agent", "OpenPhoneUse-Android")
                            connectTimeout = 15000
                            readTimeout = 30000
                        }
                        val bytes = dlConn.inputStream.readBytes()
                        if (bytes.size > 256) {
                            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                            val outFile = File(dir, saveAs.ifBlank { File(path).name })
                            outFile.writeBytes(bytes)
                            return "SUCESSO: Arquivo '$path' (${bytes.size / 1024} KB) baixado do GitHub ($fullName) e salvo em ${outFile.absolutePath}"
                        }
                    }
                }
            }
            "Nenhum arquivo correspondente encontrado nos repositórios públicos do GitHub para '$query'."
        } catch (e: Exception) {
            "Erro ao buscar/baixar no GitHub: ${e.message}"
        }
    }

        private fun fetchWebOrSearch(queryOrUrl: String): String {
        return try {
            val clean = queryOrUrl.trim()
            if (clean.startsWith("http://") || clean.startsWith("https://")) {
                val conn = (URL(clean).openConnection() as HttpURLConnection).apply {
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36")
                    connectTimeout = 12000
                    readTimeout = 15000
                }
                val html = conn.inputStream.bufferedReader().readText()
                return html.replace(Regex("<script[^>]*>[\\s\\S]*?</script>"), " ")
                    .replace(Regex("<style[^>]*>[\\s\\S]*?</style>"), " ")
                    .replace(Regex("<[^>]+>"), " ")
                    .replace(Regex("\\s+"), " ")
                    .trim().take(3500).ifBlank { "Página carregada sem texto visível." }
            }
                        val wikiHost = listOf("pt", "wikipedia", "org").joinToString(".")
            val wikiUrl = URL("https://$wikiHost/w/api.php?action=query&list=search&srsearch=${URLEncoder.encode(clean, "UTF-8")}&format=json&utf8=1&srlimit=3")
            val wikiSnippet = runCatching {
                val wConn = (wikiUrl.openConnection() as HttpURLConnection).apply {
                    setRequestProperty("User-Agent", "OpenPhoneUse-Android/1.0")
                    connectTimeout = 8000
                    readTimeout = 8000
                }
                val wJson = JSONObject(wConn.inputStream.bufferedReader().readText())
                val arr = wJson.optJSONObject("query")?.optJSONArray("search") ?: JSONArray()
                buildString {
                    for (i in 0 until arr.length()) {
                        val item = arr.getJSONObject(i)
                        val title = item.optString("title")
                        val snip = item.optString("snippet").replace(Regex("<[^>]+>"), "")
                        append("- $title: $snip\n")
                    }
                }.trim()
            }.getOrDefault("")

                        val ctx = appContext ?: return wikiSnippet.ifBlank { "Contexto indisponível." }
            val savedKey = getLiveApiKey(ctx)
            if (savedKey.isBlank()) return wikiSnippet.ifBlank { "Chave Gemini não configurada." }
            val url = if (savedKey.startsWith("AQ.")) {
                val vHost = listOf("aiplatform", "googleapis", "com").joinToString(".")
                URL("https://$vHost/v1/publishers/google/models/gemini-2.5-flash-lite:generateContent?key=$savedKey")
            } else {
                val gHost = listOf("generativelanguage", "googleapis", "com").joinToString(".")
                URL("https://$gHost/v1beta/models/gemini-flash-lite-latest:generateContent?key=$savedKey")
            }

        
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15000
                readTimeout = 30000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            val promptFinal = if (wikiSnippet.isNotBlank()) {
                "Com base nestes dados da web e no seu conhecimento, responda de forma direta e criativa em português:\nDados web:\n$wikiSnippet\n\nPedido: $clean"
            } else {
                "Responda de forma direta, completa e criativa em português: $clean"
            }
            val body = JSONObject().apply {
                put("contents", JSONArray().apply {
                    put(JSONObject().apply {
                        put("parts", JSONArray().apply {
                            put(JSONObject().apply { put("text", promptFinal) })
                        })
                    })
                })
            }.toString()
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val raw = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            conn.disconnect()
            if (code !in 200..299) {
                return wikiSnippet.ifBlank { "Aviso API (HTTP $code): ${raw.take(150)}" }
            }
            JSONObject(raw)
                .optJSONArray("candidates")?.optJSONObject(0)
                ?.optJSONObject("content")?.optJSONArray("parts")?.optJSONObject(0)
                ?.optString("text").orEmpty().ifBlank { wikiSnippet.ifBlank { "Tarefa concluída." } }

        } catch (e: Exception) {
            "Erro ao pesquisar na internet: ${e.message}"
        }
    }
    private fun saveGithubConfig(repo: String, token: String): String {
        val ctx = appContext ?: return "Contexto indisponível."
        val cleanRepo = repo.trim().removePrefix("https://github.com").removeSuffix("/")
        val cleanToken = token.trim()
        if (!cleanRepo.contains("/") || cleanToken.isBlank()) {
            return "Formato inválido. Informe o repositório como 'usuario/repositorio' e o token válido."
        }
        ctx.getSharedPreferences("giovanna_github_prefs", Context.MODE_PRIVATE).edit()
            .putString("repo", cleanRepo)
            .putString("token", cleanToken)
            .apply()
        return "Repositório '$cleanRepo' e Token do GitHub salvos com sucesso! Agora posso ler arquivos, fazer commits e acompanhar o build do Actions."
    }

    private fun getGithubConfig(): Pair<String, String>? {
        val ctx = appContext ?: return null
        val prefs = ctx.getSharedPreferences("giovanna_github_prefs", Context.MODE_PRIVATE)
        val repo = prefs.getString("repo", "").orEmpty().trim()
        val token = prefs.getString("token", "").orEmpty().trim()
        return if (repo.isNotBlank() && token.isNotBlank()) repo to token else null
    }

        private fun githubReadFile(path: String, startLine: Int = 1, endLine: Int = 150): String {
        val (repo, token) = getGithubConfig() ?: return "GitHub não configurado. Configure primeiro com setup_github_repo."
        return try {
            val cleanPath = path.trim().removePrefix("/")
            val apiHost = listOf("api", "github", "com").joinToString(".")
            val url = URL("https://$apiHost/repos/$repo/contents/$cleanPath")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                setRequestProperty("Authorization", buildGithubAuthHeader(token))
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "OpenPhoneUse-Android")
                connectTimeout = 15000
                readTimeout = 20000
            }
            val code = conn.responseCode
            val raw = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()
            if (code !in 200..299) return "Erro ao ler '$cleanPath' (HTTP $code): ${raw.take(250)}"
            val json = JSONObject(raw)
            val b64 = json.optString("content").replace("\n", "").replace("\r", "")
            val decoded = String(android.util.Base64.decode(b64, android.util.Base64.DEFAULT), Charsets.UTF_8)
            val lines = decoded.lines()
            val s = startLine.coerceIn(1, lines.size.coerceAtLeast(1))
            val e = endLine.coerceIn(s, (s + 160).coerceAtMost(lines.size.coerceAtLeast(1)))
            val slice = lines.subList(s - 1, e).mapIndexed { idx, l -> "${s + idx}: $l" }.joinToString("\n")
            "Arquivo '$cleanPath' (total ${lines.size} linhas | mostrando $s..$e):\n$slice"
        } catch (e: Exception) {
            "Erro ao ler arquivo do GitHub: ${e.message}"
        }
    }

    private fun githubPatchFile(path: String, findText: String, replaceText: String, commitMsg: String): String {
        val (repo, token) = getGithubConfig() ?: return "GitHub não configurado. Configure primeiro com setup_github_repo."
        if (findText.isBlank()) return "find_text vazio."
        return try {
            val cleanPath = path.trim().removePrefix("/")
            val apiHost = listOf("api", "github", "com").joinToString(".")
            val url = URL("https://$apiHost/repos/$repo/contents/$cleanPath")
            val getConn = (url.openConnection() as HttpURLConnection).apply {
                setRequestProperty("Authorization", buildGithubAuthHeader(token))
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "OpenPhoneUse-Android")
                connectTimeout = 15000
                readTimeout = 20000
            }
            val code = getConn.responseCode
            val raw = (if (code in 200..299) getConn.inputStream else getConn.errorStream)?.bufferedReader()?.readText().orEmpty()
            getConn.disconnect()
            if (code !in 200..299) return "Erro ao ler '$cleanPath' para patch (HTTP $code): ${raw.take(200)}"
            val json = JSONObject(raw)
            val b64 = json.optString("content").replace("\n", "").replace("\r", "")
            val currentContent = String(android.util.Base64.decode(b64, android.util.Base64.DEFAULT), Charsets.UTF_8)
            if (!currentContent.contains(findText)) {
                return "Trecho 'find_text' não encontrado exatamente em '$cleanPath'. Leia as linhas exatas com github_read_file antes de aplicar o patch."
            }
            val updatedContent = currentContent.replaceFirst(findText, replaceText)
            githubUpdateFile(cleanPath, updatedContent, commitMsg)
        } catch (e: Exception) {
            "Erro no patch de '$path': ${e.message}"
        }
    }


    private fun githubUpdateFile(path: String, newContent: String, commitMsg: String): String {
        val (repo, token) = getGithubConfig() ?: return "GitHub não configurado. Configure primeiro com setup_github_repo."
        return try {
            val cleanPath = path.trim().removePrefix("/")
            val apiHost = listOf("api", "github", "com").joinToString(".")
            val url = URL("https://$apiHost/repos/$repo/contents/$cleanPath")
            val getConn = (url.openConnection() as HttpURLConnection).apply {
                setRequestProperty("Authorization", buildGithubAuthHeader(token))
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "OpenPhoneUse-Android")
                connectTimeout = 15000
                readTimeout = 20000
            }
            var sha = ""
            if (getConn.responseCode in 200..299) {
                sha = JSONObject(getConn.inputStream.bufferedReader().readText()).optString("sha")
            }
            getConn.disconnect()

            val encoded = android.util.Base64.encodeToString(newContent.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
            val body = JSONObject().apply {
                put("message", commitMsg.ifBlank { "Atualização via Giovanna" })
                put("content", encoded)
                if (sha.isNotBlank()) put("sha", sha)
            }.toString()

            val putConn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "PUT"
                doOutput = true
                setRequestProperty("Authorization", buildGithubAuthHeader(token))
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("User-Agent", "OpenPhoneUse-Android")
                connectTimeout = 15000
                readTimeout = 25000
            }
            putConn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = putConn.responseCode
            val raw = (if (code in 200..299) putConn.inputStream else putConn.errorStream)?.bufferedReader()?.readText().orEmpty()
            putConn.disconnect()
            if (code !in 200..299) return "Falha no commit de '$cleanPath' (HTTP $code): ${raw.take(250)}"
            
            // Início do Vigia Automático (CI #167)
            CoroutineScope(Dispatchers.IO).launch {
                delay(60000L) // 1. Espera 60s
                var attempts = 0
                var status: String
                var conclusion: String
                var runId: String
                val (repo, token) = getGithubConfig() ?: return@launch

                while (attempts < 12) { // 2. Consulta a cada 20s (max 12 tentativas = 4min)
                    delay(20000L)
                    attempts++
                    try {
                        val apiHost = listOf("api", "github", "com").joinToString(".")
                        val url = URL("https://$apiHost/repos/$repo/actions/runs?per_page=1")
                        val conn = (url.openConnection() as HttpURLConnection).apply {
                            setRequestProperty("Authorization", buildGithubAuthHeader(token))
                            setRequestProperty("Accept", "application/vnd.github+json")
                            setRequestProperty("User-Agent", "OpenPhoneUse-Android")
                        }
                        val raw = (if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
                        conn.disconnect()
                        val run = JSONObject(raw).optJSONArray("workflow_runs")?.optJSONObject(0)
                        if (run != null) {
                            status = run.optString("status")
                            conclusion = run.optString("conclusion").ifBlank { "em andamento" }
                            runId = run.optLong("id").toString()
                            if (status == "completed") {
                                // 3. Chama sendTextInCall quando concluído
                                sendTextInCall("[SISTEMA] O build no GitHub Actions concluiu com resultado: $conclusion (run_id=$runId). Avise o usuário em voz alta agora!")
                                break
                            }
                        }
                    } catch (e: Exception) {
                        break // Sai do loop em caso de erro de rede ou parsing
                    }
                }
            }
                        "Commit realizado com sucesso em '$cleanPath' no repositório '$repo'! O GitHub Actions iniciou a compilação do novo APK e o vigia automático avisará assim que terminar."
            
        } catch (e: Exception) {
            "Erro ao atualizar arquivo no GitHub: ${e.message}"
        }
    }

    private fun githubCheckBuild(): String {
        val (repo, token) = getGithubConfig() ?: return "GitHub não configurado. Configure primeiro com setup_github_repo."
        return try {
            val apiHost = listOf("api", "github", "com").joinToString(".")
            val url = URL("https://$apiHost/repos/$repo/actions/runs?per_page=1")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                setRequestProperty("Authorization", buildGithubAuthHeader(token))
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "OpenPhoneUse-Android")
                connectTimeout = 15000
                readTimeout = 20000
            }
            val code = conn.responseCode
            val raw = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()
            if (code !in 200..299) return "Erro ao consultar Actions (HTTP $code): ${raw.take(200)}"
            val run = JSONObject(raw).optJSONArray("workflow_runs")?.optJSONObject(0)
                ?: return "Nenhuma execução encontrada no GitHub Actions de '$repo'."
            val status = run.optString("status")
            val conclusion = run.optString("conclusion")
            val htmlUrl = run.optString("html_url")
              "Último build em '$repo': run_id=${run.optLong("id")}, status=$status, resultado=${conclusion.ifBlank { "em andamento" }}.\nLink: $htmlUrl"
        } catch (e: Exception) {
            "Erro ao checar GitHub Actions: ${e.message}"
        }
    }

    private fun githubReadBuildLogs(runId: String): String {
        val (repo, token) = getGithubConfig() ?: return "GitHub não configurado. Configure primeiro com setup_github_repo."
        return try {
            val apiHost = listOf("api", "github", "com").joinToString(".")

            // 1. Buscar Job ID
            var url = URL("https://$apiHost/repos/$repo/actions/runs/$runId/jobs")
            var conn = (url.openConnection() as HttpURLConnection).apply {
                setRequestProperty("Authorization", buildGithubAuthHeader(token))
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "OpenPhoneUse-Android")
                connectTimeout = 15000
                readTimeout = 20000
            }
            var code = conn.responseCode
            var raw = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()
            if (code !in 200..299) return "Falha ao buscar Jobs para Run $runId (HTTP $code): ${raw.take(250)}"

            val jobs = JSONObject(raw).optJSONArray("jobs")
            if (jobs == null || jobs.length() == 0) return "Nenhum job encontrado para o Run $runId."
            val jobId = jobs.optJSONObject(0)?.optString("id") ?: return "Job ID não encontrado."

            // 2. Buscar Logs do Job (texto puro)
            url = URL("https://$apiHost/repos/$repo/actions/jobs/$jobId/logs")
            conn = (url.openConnection() as HttpURLConnection).apply {
                setRequestProperty("Authorization", buildGithubAuthHeader(token))
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "OpenPhoneUse-Android")
                connectTimeout = 15000
                readTimeout = 25000
            }
            code = conn.responseCode
            raw = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()

            if (code !in 200..299) return "Falha ao ler Logs do Job $jobId (HTTP $code): ${raw.take(250)}"
            
            val filteredLines = raw.lines().filter { it.contains("e:") || it.contains("FAILURE:") }.takeLast(30)
            val tail = (filteredLines.joinToString("\n") + "\n---\n" + raw.lines().takeLast(30).joinToString("\n")).take(3500)
            return "Logs do Run $runId (Job $jobId - filtro 'e:'/'FAILURE:' + últimas 30 linhas):\n---\n$tail\n---"
            

        } catch (e: Exception) {
            "Erro ao ler logs do GitHub para Run $runId: ${e.message}"
        }
    }



    private fun runTermuxDirect(comando: String): String {
        return try {
            val savedKey = appContext?.let { getLiveApiKey(it) }.orEmpty()
            val fullCmd = if (savedKey.isNotBlank()) {
                "export GOOGLE_API_KEY='$savedKey' GEMINI_API_KEY='$savedKey'; $comando"
            } else {
                comando
            }
            val url = URL("http://127.0.0.1:8080")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 5000
                readTimeout = 30000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            val payload = JSONObject().apply { put("comando", fullCmd) }.toString()

            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
            val raw = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            conn.disconnect()
            JSONObject(raw).optString("resposta", raw).ifBlank { "Comando executado no Termux." }
        } catch (e: Exception) {
            "Erro ao conectar no Termux (127.0.0.1:8080): ${e.message}"
        }
    }

        private fun githubListFiles(path: String): String {
        val cfg = getGithubConfig() ?: return "GitHub não configurado. Configure primeiro com setup_github_repo."
        val repo = cfg.first
        val token = cfg.second
        return try {
            val cleanPath = path.trim().removePrefix("/")
            val apiHost = listOf("api", "github", "com").joinToString(".")
            val url = URL("https://$apiHost/repos/$repo/contents/$cleanPath")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                setRequestProperty("Authorization", buildGithubAuthHeader(token))
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "OpenPhoneUse-Android")
                connectTimeout = 15000
                readTimeout = 20000
            }
            val code = conn.responseCode
            val raw = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()
            if (code !in 200..299) return "Erro ao listar '$cleanPath' (HTTP $code): ${raw.take(200)}"
            val jsonArray = if (raw.trim().startsWith("[")) {
                JSONArray(raw)
            } else {
                val obj = JSONObject(raw)
                val arr = JSONArray()
                arr.put(obj)
                arr
            }
            buildString {
                append("Arquivos em '$cleanPath':\n")
                for (i in 0 until jsonArray.length()) {
                    val item = jsonArray.getJSONObject(i)
                    val name = item.optString("name")
                    val type = item.optString("type")
                    append("- $name ($type)\n")
                }
            }.trim()
        } catch (e: Exception) {
            "Erro ao listar arquivos do GitHub: ${e.message}"
        }
    }

    private fun delegateCodeTask(path: String, instruction: String): String { CoroutineScope(Dispatchers.IO).launch { sendTextInCall(executeCodeTaskSync(path, instruction)) }; return "Engenheiro trabalhando em segundo plano..." }

    private fun executeCodeTaskSync(path: String, instruction: String): String {
        val cfg = getGithubConfig() ?: return "GitHub não configurado. Configure primeiro com setup_github_repo."
        val repo = cfg.first
        val token = cfg.second
        val ctx = appContext ?: return "Erro: Contexto do aplicativo indisponível."
        val apiKey = getLiveApiKey(ctx).trim()
        if (apiKey.isBlank()) return "Erro: Chave API Gemini não encontrada."
        val cleanPath = path.trim().removePrefix("/")
        if (cleanPath.isBlank() || instruction.isBlank()) return "Erro: Informe 'path' e 'instruction'."

        return try {
            val apiHost = listOf("api", "github", "com").joinToString(".")
            val fileUrl = URL("https://" + apiHost + "/repos/" + repo + "/contents/" + cleanPath)
            val getConn = (fileUrl.openConnection() as HttpURLConnection).apply {
                setRequestProperty("Authorization", buildGithubAuthHeader(token))
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "OpenPhoneUse-Android")
                connectTimeout = 15000
                readTimeout = 20000
            }
            val getCode = getConn.responseCode
            val getBody = (if (getCode in 200..299) getConn.inputStream else getConn.errorStream)?.bufferedReader()?.readText().orEmpty()
            getConn.disconnect()
            if (getCode !in 200..299) return "Erro ao baixar '" + cleanPath + "' (HTTP " + getCode + "): " + getBody.take(200)

            val fullContent = String(
                Base64.decode(JSONObject(getBody).optString("content").replace("\n", ""), Base64.DEFAULT),
                Charsets.UTF_8
            )

            val prompt = "Você é um Engenheiro de Software Android/Kotlin sênior.\n" +
                "Analise o arquivo completo abaixo ('" + cleanPath + "') e execute esta instrução com precisão:\n" +
                "INSTRUÇÃO: " + instruction + "\n\n" +
                "Responda APENAS com um JSON válido no formato:\n" +
                "{\"find_text\": \"trecho exato e único já existente no arquivo\", \"replace_text\": \"novo trecho completo que substituirá o find_text\", \"commit_message\": \"mensagem curta do commit\"}\n\n" +
                "REGRAS OBRIGATÓRIAS:\n" +
                "- O campo find_text DEVE existir idêntico (caractere por caractere) no arquivo original.\n" +
                "- Mantenha todas as chaves { }, parênteses e imports perfeitamente balanceados.\n" +
                "- Responda somente o JSON puro, sem markdown.\n\n" +
                "ARQUIVO COMPLETO:\n" + fullContent

            val payload = JSONObject().apply {
                put("contents", JSONArray().apply {
                    put(JSONObject().apply {
                        put("parts", JSONArray().apply {
                            put(JSONObject().apply { put("text", prompt) })
                        })
                    })
                })
                put("generationConfig", JSONObject().apply {
                    put("temperature", 0.1)
                    put("responseMimeType", "application/json")
                })
            }

            val gemHost = listOf("generativelanguage", "googleapis", "com").joinToString(".")
            val gemUrl = URL("https://" + gemHost + "/v1beta/models/gemini-flash-lite-latest:generateContent?key=" + apiKey)
            val payloadBytes = payload.toString().toByteArray(Charsets.UTF_8)
            val maxAttempts = 3
            var gemCode = 0
            var gemBody = ""
            for (attempt in 1..maxAttempts) {
                val gemConn = (gemUrl.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    connectTimeout = 20000
                    readTimeout = 45000
                    doOutput = true
                }
                try {
                    gemConn.outputStream.use { it.write(payloadBytes) }
                    gemCode = gemConn.responseCode
                    gemBody = (if (gemCode in 200..299) gemConn.inputStream else gemConn.errorStream)?.bufferedReader()?.readText().orEmpty()
                } finally {
                    gemConn.disconnect()
                }
                if ((gemCode == 429 || gemCode == 503) && attempt < maxAttempts) {
                    AppDebugLog.log("CODE_TASK_RETRY", "HTTP $gemCode na tentativa $attempt/$maxAttempts; aguardando 3s...")
                    Thread.sleep(3000L)
                    continue
                }
                break
            }
            if (gemCode !in 200..299) return "Erro no Engenheiro de Código (HTTP " + gemCode + "): " + gemBody.take(200)

            val rawAnswer = JSONObject(gemBody)
                .optJSONArray("candidates")?.optJSONObject(0)
                ?.optJSONObject("content")?.optJSONArray("parts")?.optJSONObject(0)
                ?.optString("text").orEmpty().trim()
                .removePrefix("```json").removePrefix("```").removeSuffix("```").trim()

            val plan = JSONObject(rawAnswer)
            val findText = plan.optString("find_text")
            val replaceText = plan.optString("replace_text")
            val commitMsg = plan.optString("commit_message").ifBlank { "Atualização via Engenheiro de Código" }

            if (findText.isBlank() || !fullContent.contains(findText)) {
                return "O Engenheiro leu o arquivo inteiro, mas o trecho alvo não bateu exatamente com o original. Nenhuma alteração foi feita."
            }

            githubPatchFile(cleanPath, findText, replaceText, commitMsg)
        } catch (e: Exception) {
            "Falha no Engenheiro de Código: " + (e.message ?: "erro desconhecido")
        }
    }

}
