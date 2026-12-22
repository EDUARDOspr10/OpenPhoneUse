package com.phoneuse.app

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

object AgentCommandCenter {
    enum class AgentStatus(val label: String) {
        EXECUTING("Executando"),
        ANALYZING("Analisando"),
        WAITING("Aguardando"),
        COMPLETED("Concluído"),
        COMPLETED("Concluído"),
        ERROR("Com erro")
    }

    data class WorkerAgent(
        val id: String,
        val name: String,
        val taskDescription: String,
        val termuxCommand: String,
        val intervalSeconds: Int,
        val status: AgentStatus,
        val progress: Float,
        val lastOutput: String
    )

    data class LogEntry(
        val time: String,
        val level: String,
        val message: String
    )

    private val _isPanelVisible = MutableStateFlow(false)
    val isPanelVisible: StateFlow<Boolean> = _isPanelVisible

    private val _agents = MutableStateFlow<List<WorkerAgent>>(emptyList())
    val agents: StateFlow<List<WorkerAgent>> = _agents

    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs

    private val _tasksCount = MutableStateFlow(0)
    val tasksCount: StateFlow<Int> = _tasksCount

    private val _errorsCount = MutableStateFlow(0)
    val errorsCount: StateFlow<Int> = _errorsCount

    @Volatile
    private var appCtx: Context? = null

    private val jobs = ConcurrentHashMap<String, Job>()
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    fun init(context: Context) {
        appCtx = context.applicationContext
    }

    fun openPanel() {
        _isPanelVisible.value = true
    }

    fun closePanel() {
        _isPanelVisible.value = false
    }

    fun togglePanel() {
        _isPanelVisible.value = !_isPanelVisible.value
    }

    fun getLiveStatusReport(): String {
        val current = _agents.value
        val recentLogs = _logs.value.take(5).joinToString(" | ") { "${it.time} [${it.level}] ${it.message}" }
        if (current.isEmpty()) {
            return "Nenhum agente ativo no momento. Últimos registros: ${recentLogs.ifBlank { "nenhum" }}"
        }
        val summary = current.joinToString("\n") { ag ->
            "- ${ag.name} (${ag.status.label}, ${(ag.progress * 100).toInt()}%): ${ag.lastOutput}"
        }
        return "Agentes ativos agora (${current.size}):\n$summary\nÚltimos eventos: $recentLogs"
    }

        fun spawnAgent(
        name: String,
        taskDescription: String,
        termuxCommand: String,
        intervalSeconds: Int = 15,
        autoOpenPanel: Boolean = false
    ): String {
        val cleanName = name.trim().ifBlank { "Agente Auxiliar" }
        val cleanCmd = termuxCommand.trim()
        val id = "agent_${System.currentTimeMillis()}"
        val isOneShotUntilSuccess = cleanCmd.startsWith("3d:", ignoreCase = true) ||
            cleanCmd.startsWith("img:", ignoreCase = true) ||
            cleanCmd.startsWith("ai:", ignoreCase = true)

        val worker = WorkerAgent(
            id = id,
            name = cleanName,
            taskDescription = taskDescription.trim(),
            termuxCommand = cleanCmd,
            intervalSeconds = intervalSeconds,
            status = AgentStatus.EXECUTING,
            progress = 0.25f,
            lastOutput = "Inicializando missão..."
        )

        _agents.value = _agents.value + worker
        addLog("INFO", "Giovanna: Agente '$cleanName' iniciado")
        if (autoOpenPanel) {
            _isPanelVisible.value = true
        }

        val job = CoroutineScope(Dispatchers.IO).launch {
            while (true) {
                updateAgent(id, AgentStatus.EXECUTING, 0.65f, "Processando: $cleanCmd")
                val result = executeAction(cleanCmd)
                if (result.first) {
                    _tasksCount.value += 1
                                        val fullOut = result.second.trim().ifBlank { "Concluído" }
                    val isDone = (intervalSeconds <= 0 || isOneShotUntilSuccess || (!taskDescription.contains("monitorar", true) && !taskDescription.contains("a cada", true)))
                    val nextStatus = if (isDone) AgentStatus.values().firstOrNull { it.name.contains("COMPLET", true) || it.name.contains("DONE", true) || it.name.contains("IDLE", true) } ?: AgentStatus.ANALYZING else AgentStatus.ANALYZING
                    updateAgent(id, nextStatus, 1.0f, fullOut)
                    addLog("OK", cleanName + ": " + fullOut)

                    if (isDone) {
                        appCtx?.let { ctx ->
                            GiovannaSpeaker.speak(ctx, "Eduardo, o agente $cleanName concluiu a missão!")
                        }
                        break
                    }
                } else {
                    _errorsCount.value += 1
                    val shortErr = result.second.replace("\n", " ").take(80)
                    updateAgent(id, AgentStatus.ERROR, 0.50f, shortErr)
                    addLog("ERRO", "$cleanName: $shortErr")
                }

                val waitSec = if (intervalSeconds > 0) intervalSeconds else 20
                updateAgent(id, AgentStatus.WAITING, 0.40f, "Aguardando (${waitSec}s) | Último: ${result.second.take(40)}")
                delay(waitSec * 1000L)
            }
        }
        jobs[id] = job
        return "Agente '$cleanName' criado e trabalhando em segundo plano. Painel permanece oculto até o usuário pedir."
    }

    fun stopAgent(nameOrId: String): String {
        val target = _agents.value.firstOrNull {
            it.id == nameOrId || it.name.contains(nameOrId.trim(), ignoreCase = true)
        } ?: return "Nenhum agente ativo encontrado com '$nameOrId'."

        removeAgentInternal(target.id)
        addLog("INFO", "Agente '${target.name}' encerrado")
        return "Agente '${target.name}' encerrado com sucesso."
    }

    fun stopAll() {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        _agents.value = emptyList()
        addLog("INFO", "Todos os agentes foram encerrados")
    }

    private fun removeAgentInternal(id: String) {
        jobs.remove(id)?.cancel()
        _agents.value = _agents.value.filterNot { it.id == id }
    }

    private fun updateAgent(id: String, status: AgentStatus, progress: Float, lastOutput: String) {
        _agents.value = _agents.value.map {
            if (it.id == id) it.copy(status = status, progress = progress, lastOutput = lastOutput) else it
        }
    }

    private fun addLog(level: String, message: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        _logs.value = (listOf(LogEntry(time, level, message)) + _logs.value).take(20)
    }

    private fun executeAction(cmd: String): Pair<Boolean, String> {
        if (cmd.isBlank()) return true to "Monitoramento ativo"

        if (cmd.startsWith("3d:", ignoreCase = true)) {
            val prompt3d = cmd.substring(3).trim()
            val out = GiovannaConnectors.generate3dModel(prompt3d, allowFallback = false)
            val ok = out.contains("sucesso", ignoreCase = true) || out.contains("gerado usando", ignoreCase = true)
            return ok to out
        }

        if (cmd.startsWith("img:", ignoreCase = true)) {
            val promptImg = cmd.substring(4).trim()
            val out = GiovannaConnectors.generateImageAsset(promptImg, allowFallback = false)
            val ok = out.contains("salva em", ignoreCase = true)
            return ok to out
        }

        if (cmd.startsWith("ai:", ignoreCase = true)) {
            val promptAi = cmd.substring(3).trim()
            val apiKey = GeminiLiveSession.lastActiveKey.ifBlank { appCtx?.let { GeminiLiveSession.getLiveApiKey(it) }.orEmpty() }
            if (apiKey.isBlank()) {
                return false to "Chave da API Gemini não configurada"
            }
            val url = "https://generativelanguage.googleapis.com/v1beta/models/gemini-flash-lite-latest:generateContent?key=$apiKey"
            val bodyJson = JSONObject().apply {
                put("contents", org.json.JSONArray().put(JSONObject().apply {
                    put("parts", org.json.JSONArray().put(JSONObject().apply {
                        put("text", promptAi)
                    }))
                }))
                put("tools", org.json.JSONArray().put(JSONObject().apply {
                    put("googleSearch", JSONObject())
                }))
            }
            val request = Request.Builder()
                .url(url)
                .addHeader("Content-Type", "application/json")
                .post(bodyJson.toString().toRequestBody("application/json".toMediaType()))
                .build()
            
            return try {
                client.newCall(request).execute().use { response ->
                    val bodyStr = response.body?.string().orEmpty()
                    if (response.code == 429) {
                        val stopWords = setOf("pesquise", "pesquisar", "busque", "buscar", "procure", "procurar", "me", "de", "dê", "um", "uma", "resumo", "resuma", "detalhado", "sobre", "historia", "história", "da", "do", "das", "dos", "as", "os", "principais", "notícias", "noticias", "hoje", "agora")
                        val cleanQ = promptAi.lowercase()
                            .replace("futebol br", "futebol no brasil")
                            .split(" ", ",", ".", "?", "!", ":", ";")
                            .filter { it.isNotBlank() && it !in stopWords }
                            .joinToString(" ")
                            .ifBlank { promptAi }
                        val q = java.net.URLEncoder.encode(cleanQ, "UTF-8")
                        val wikiHost = listOf("pt", "wikipedia", "org").joinToString(".")
                        val searchUrl = "https://" + wikiHost + "/w/api.php?action=query&list=search&srsearch=" + q + "&srlimit=2&format=json"
                        val searchReq = Request.Builder().url(searchUrl).header("User-Agent", "OpenPhoneUse/1.0 (https://github.com; contato@openphoneuse.app) OkHttp/4.12").build()
                        val searchJson = runCatching { client.newCall(searchReq).execute().use { it.body?.string().orEmpty() } }.getOrDefault("")
                        val hits = runCatching { org.json.JSONObject(searchJson).optJSONObject("query")?.optJSONArray("search") }.getOrNull()
                        val pageIds = mutableListOf<String>()
                        if (hits != null) {
                            for (i in 0 until hits.length()) {
                                val pid = hits.optJSONObject(i)?.optLong("pageid", 0L) ?: 0L
                                if (pid > 0L) pageIds.add(pid.toString())
                            }
                        }
                        val summaries = mutableListOf<String>()
                        if (pageIds.isNotEmpty()) {
                            val extUrl = "https://" + wikiHost + "/w/api.php?action=query&pageids=" + pageIds.joinToString("|") + "&prop=extracts&exintro=1&explaintext=1&format=json"
                            val extReq = Request.Builder().url(extUrl).header("User-Agent", "OpenPhoneUse/1.0 (https://github.com; contato@openphoneuse.app) OkHttp/4.12").build()
                            val extJson = runCatching { client.newCall(extReq).execute().use { it.body?.string().orEmpty() } }.getOrDefault("")
                            val pages = runCatching { org.json.JSONObject(extJson).optJSONObject("query")?.optJSONObject("pages") }.getOrNull()
                            if (pages != null) {
                                for (pid in pageIds) {
                                    val pg = pages.optJSONObject(pid)
                                    val title = pg?.optString("title").orEmpty()
                                    val extract = pg?.optString("extract").orEmpty().trim()
                                    if (extract.isNotBlank()) summaries.add(title + ": " + extract)
                                }
                            }
                        }
                        if (summaries.isNotEmpty()) {
                            return@use true to summaries.joinToString(Character.toString(10.toChar()) + Character.toString(10.toChar()))
                        }
                        val newsHost = listOf("news", "google", "com").joinToString(".")
                        val rssUrl = "https://" + newsHost + "/rss/search?q=" + q + "&hl=pt-BR&gl=BR&ceid=BR:pt-419"
                        val rssReq = Request.Builder().url(rssUrl).header("User-Agent", "Mozilla/5.0").build()
                        val xml = runCatching { client.newCall(rssReq).execute().use { it.body?.string().orEmpty() } }.getOrDefault("")
                        val items = xml.split("<item>").drop(1).take(5).mapNotNull { chunk ->
                            val t = chunk.substringAfter("<title>", "").substringBefore("</title>", "")
                                .replace("<![CDATA[", "").replace("]]>", "").trim()
                            if (t.isNotBlank()) "• " + t else null
                        }
                        return@use if (items.isNotEmpty()) {
                            true to items.joinToString(Character.toString(10.toChar()))
                        } else {
                            false to "Nenhum resultado encontrado para: " + cleanQ
                        }
                    }
                    if (!response.isSuccessful) {
                        return@use false to "Erro Gemini: $bodyStr"
                    }
                    val jsonResp = JSONObject(bodyStr)
                    val textOut = jsonResp.optJSONArray("candidates")
                        ?.optJSONObject(0)
                        ?.optJSONObject("content")
                        ?.optJSONArray("parts")
                        ?.optJSONObject(0)
                        ?.optString("text", "")
                        .orEmpty()
                    
                    if (textOut.isNotBlank()) {
                        true to textOut
                    } else {
                        false to "Resposta vazia do Gemini"
                    }
                }
            } catch (e: Exception) {
                false to "Falha na requisição Gemini: ${e.message}"
            }
        }

        if (cmd.startsWith("web:", ignoreCase = true)) {
            val query = cmd.substring(4).trim()
            return searchWebQuick(query)
        }

        if (cmd.startsWith("echo 'Agente", ignoreCase = true)) {
            return true to cmd.removePrefix("echo '").removeSuffix("'").trim()
        }
        

        return try {
            val clean = if (cmd.startsWith("!")) cmd.substring(1).trim() else cmd
            val payload = JSONObject().apply { put("comando", "!$clean") }
            val request = Request.Builder()
                .url("http://127.0.0.1:8080")
                .addHeader("Content-Type", "application/json")
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()

            client.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                val parsed = try {
                    JSONObject(bodyStr).optString("resposta", bodyStr)
                } catch (_: Exception) {
                    bodyStr
                }
                true to parsed.trim()
            }
        } catch (e: Exception) {
            false to "Falha de conexão com Termux (127.0.0.1:8080). Verifique 'ponte.py' ou use 'echo 'Agente,' para bypass."
        }
    }

    private fun searchWebQuick(query: String): Pair<Boolean, String> =
        try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val url = "https://duckduckgo.com"
            val req = Request.Builder()
                .url(url)
                .addHeader("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36")
                .build()
            client.newCall(req).execute().use { resp ->
                val html = resp.body?.string().orEmpty()
                val first = Regex("""class="result__snippet"[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)
                    .find(html)?.groupValues?.get(1)
                    ?.replace(Regex("<[^>]+>"), "")
                    ?.replace(Regex("\\s+"), " ")
                    ?.trim()
                if (!first.isNullOrBlank()) true to first else false to "Sem novos resultados"
            }
        } catch (e: Exception) {
            false to "Erro web: ${e.message}"
        }
    
    fun getSummaryReport(): String {
        var waitMs = 0
        while (waitMs < 4000 && _agents.value.any { it.status.label.contains("Analisando", ignoreCase = true) }) {
            try { Thread.sleep(400) } catch (_: Exception) { break }
            waitMs += 400
        }
        val ags = _agents.value
        val logs = _logs.value
        if (ags.isEmpty() && logs.isEmpty()) return "Nenhum agente ativo ou historico na Central no momento."
        val sb = StringBuilder()
        if (ags.isNotEmpty()) {
            sb.appendLine("=== AGENTES NA CENTRAL ===")
            ags.forEach { a ->
                sb.appendLine("- ${a.name} [${a.status.label}]: ${a.lastOutput}")
            }
        }
        if (logs.isNotEmpty()) {
            sb.appendLine("=== HISTORICO RECENTE ===")
            logs.take(10).forEach { l ->
                sb.appendLine("[${l.time}] [${l.level}] ${l.message}")
            }
        }
        return sb.toString().trim()
    }

}
