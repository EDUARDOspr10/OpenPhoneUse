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

    private val jobs = ConcurrentHashMap<String, Job>()
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    fun openPanel() {
        _isPanelVisible.value = true
    }

    fun closePanel() {
        _isPanelVisible.value = false
    }

    fun togglePanel() {
        _isPanelVisible.value = !_isPanelVisible.value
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

        val worker = WorkerAgent(
            id = id,
            name = cleanName,
            taskDescription = taskDescription.trim(),
            termuxCommand = cleanCmd,
            intervalSeconds = intervalSeconds,
            status = AgentStatus.EXECUTING,
            progress = 0.25f,
            lastOutput = "Inicializando tarefa..."
        )

        _agents.value = _agents.value + worker
        addLog("INFO", "Giovanna: Agente '$cleanName' inicializado")
        if (autoOpenPanel) {
            _isPanelVisible.value = true
        }

        val job = CoroutineScope(Dispatchers.IO).launch {
            while (true) {
                updateAgent(id, AgentStatus.EXECUTING, 0.65f, "Executando: $cleanCmd")
                val result = executeCommand(cleanCmd)
                if (result.first) {
                    _tasksCount.value += 1
                    val shortOut = result.second.replace("\n", " ").take(70).ifBlank { "Concluído" }
                    updateAgent(id, AgentStatus.ANALYZING, 0.90f, shortOut)
                    addLog("OK", "$cleanName: $shortOut")
                } else {
                    _errorsCount.value += 1
                    updateAgent(id, AgentStatus.ERROR, 1.0f, result.second.take(70))
                    addLog("ERRO", "$cleanName: ${result.second.take(60)}")
                }

                if (intervalSeconds <= 0) {
                    delay(2000L)
                    removeAgentInternal(id)
                    break
                } else {
                    updateAgent(id, AgentStatus.WAITING, 0.40f, "Aguardando próximo ciclo (${intervalSeconds}s)...")
                    delay(intervalSeconds * 1000L)
                }
            }
        }
        jobs[id] = job
        return "Agente '$cleanName' criado e rodando em segundo plano. O painel só será aberto se o usuário pedir."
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
        _logs.value = (listOf(LogEntry(time, level, message)) + _logs.value).take(15)
    }

    private fun executeCommand(cmd: String): Pair<Boolean, String> {
        if (cmd.isBlank()) return true to "Monitoramento ativo"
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
            false to "Termux offline (127.0.0.1:8080)"
        }
    }
}
