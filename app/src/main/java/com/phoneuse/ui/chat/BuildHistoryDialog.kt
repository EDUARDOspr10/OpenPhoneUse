package com.phoneuse.ui.chat

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.border
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.app.AppGraph
import com.phoneuse.app.buildGithubAuthHeader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private const val GITHUB_PREFS_NAME = "giovanna_github_prefs"
private const val KEY_REPO = "repo"
private const val KEY_TOKEN = "token"
private const val MAX_WORKFLOW_RUNS = 5

private val BUILD_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm")

data class BuildRun(
    val id: Long,
    val title: String,
    val status: String,
    val conclusion: String?,
    val branch: String,
    val createdAt: String,
    val htmlUrl: String,
)

private sealed interface BuildHistoryState {
    data object Loading : BuildHistoryState
    data class NotConfigured(val message: String) : BuildHistoryState
    data class Error(val message: String) : BuildHistoryState
    data class Loaded(val repo: String, val runs: List<BuildRun>) : BuildHistoryState
}

@Composable
fun BuildHistoryDialog(
    onDismiss: () -> Unit,
    httpClient: OkHttpClient = AppGraph.http,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val prefs = remember { context.getSharedPreferences(GITHUB_PREFS_NAME, Context.MODE_PRIVATE) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var showConfig by remember { mutableStateOf(false) }
    var repoInput by remember { mutableStateOf(prefs.getString(KEY_REPO, "EDUARDOspr10/OpenPhoneUse") ?: "EDUARDOspr10/OpenPhoneUse") }
    var tokenInput by remember { mutableStateOf(prefs.getString(KEY_TOKEN, "") ?: "") }
    var state by remember { mutableStateOf<BuildHistoryState>(BuildHistoryState.Loading) }

    LaunchedEffect(refreshTick) {
        state = BuildHistoryState.Loading
        state = try {
            withContext(Dispatchers.IO) {
                loadBuildHistory(context, httpClient)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            BuildHistoryState.Error("Erro ao consultar GitHub Actions: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text("Histórico de Builds")
                val loadedRepo = (state as? BuildHistoryState.Loaded)?.repo
                if (!loadedRepo.isNullOrBlank()) {
                    Text(
                        text = loadedRepo,
                        fontSize = 12.sp,
                        color = Color(0xFF94A3B8),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 380.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (showConfig) {
                    Text("Repositório (dono/repo):", fontSize = 12.sp, color = Color(0xFF94A3B8))
                    BasicTextField(
                        value = repoInput,
                        onValueChange = { repoInput = it },
                        singleLine = true,
                        textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 13.sp),
                        cursorBrush = SolidColor(Color.White),
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, Color(0xFF475569), RoundedCornerShape(8.dp))
                            .padding(10.dp)
                    )
                    Text("Token do GitHub (ghp_... ou github_pat_...):", fontSize = 12.sp, color = Color(0xFF94A3B8))
                    BasicTextField(
                        value = tokenInput,
                        onValueChange = { tokenInput = it },
                        singleLine = true,
                        textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 13.sp),
                        cursorBrush = SolidColor(Color.White),
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, Color(0xFF475569), RoundedCornerShape(8.dp))
                            .padding(10.dp)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            onClick = {
                                val clip = clipboard.getText()?.text?.trim()?.replace("\n", "")?.replace("\r", "") ?: ""
                                if (clip.isNotEmpty()) {
                                    tokenInput = clip
                                    prefs.edit()
                                        .putString(KEY_REPO, repoInput.trim())
                                        .putString(KEY_TOKEN, clip)
                                        .apply()
                                    showConfig = false
                                    refreshTick++
                                }
                            }
                        ) {
                            Text("Colar da Memória e Conectar")
                        }
                        TextButton(
                            onClick = {
                                prefs.edit()
                                    .putString(KEY_REPO, repoInput.trim())
                                    .putString(KEY_TOKEN, tokenInput.trim())
                                    .apply()
                                showConfig = false
                                refreshTick++
                            }
                        ) {
                            Text("Salvar")
                        }
                    }
                }
                when (val current = state) {
                    is BuildHistoryState.Loading -> {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 20.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(12.dp))
                            Text("Consultando últimos $MAX_WORKFLOW_RUNS workflows...", fontSize = 13.sp)
                        }
                    }

                    is BuildHistoryState.NotConfigured -> {
                        Text(current.message, fontSize = 13.sp)
                    }

                    is BuildHistoryState.Error -> {
                        Text(
                            text = current.message,
                            color = Color(0xFFEF4444),
                            fontSize = 13.sp,
                        )
                    }

                    is BuildHistoryState.Loaded -> {
                        if (current.runs.isEmpty()) {
                            Text(
                                text = "Nenhuma execução de workflow encontrada em '${current.repo}'.",
                                fontSize = 13.sp,
                            )
                        } else {
                            current.runs.forEach { run ->
                                BuildRunCard(
                                    run = run,
                                    onClick = {
                                        if (run.htmlUrl.startsWith("https://") || run.htmlUrl.startsWith("http://")) {
                                            runCatching {
                                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(run.htmlUrl)))
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { refreshTick++ },
                enabled = state !is BuildHistoryState.Loading,
            ) {
                Text("Atualizar")
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = { showConfig = !showConfig }) {
                    Text(if (showConfig) "Ocultar Config" else "Configurar")
                }
                TextButton(onClick = onDismiss) {
                    Text("Fechar")
                }
            }
        },
    )
}

@Composable
private fun BuildRunCard(
    run: BuildRun,
    onClick: () -> Unit,
) {
    val (statusLabel, statusColor) = formatBuildStatus(run.status, run.conclusion)
    val canOpen = run.htmlUrl.startsWith("https://") || run.htmlUrl.startsWith("http://")

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF1E293B))
            .let { if (canOpen) it.clickable(onClick = onClick) else it }
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(statusColor),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = statusLabel,
                color = statusColor,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp,
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = formatBuildTimestamp(run.createdAt),
                color = Color(0xFF94A3B8),
                fontSize = 11.sp,
            )
        }
        Text(
            text = run.title,
            color = Color.White,
            fontWeight = FontWeight.SemiBold,
            fontSize = 13.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Branch: ${run.branch.ifBlank { "-" }}",
                color = Color(0xFFCBD5E1),
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (canOpen) {
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Abrir ▶",
                    color = Color(0xFF38BDF8),
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.sp,
                )
            }
        }
    }
}

private fun loadBuildHistory(
    context: Context,
    client: OkHttpClient,
): BuildHistoryState {
    val prefs = context.getSharedPreferences(GITHUB_PREFS_NAME, Context.MODE_PRIVATE)
    val rawRepo = prefs.getString(KEY_REPO, "").orEmpty().trim()
    val token = prefs.getString(KEY_TOKEN, "").orEmpty().trim()

    val repo = rawRepo
        .removePrefix("https://github.com/")
        .removePrefix("http://github.com/")
        .removePrefix("/")
        .removeSuffix("/")

    if (repo.isBlank() || token.isBlank()) {
        return BuildHistoryState.NotConfigured(
            "GitHub não configurado. Configure o repositório (usuario/repositorio) e o token antes de consultar os builds.",
        )
    }

    val segments = repo.split("/")
    val validRepo = segments.size == 2 && segments.all { seg ->
        seg.isNotBlank() && !seg.contains("..") && !seg.contains('?') && !seg.contains('#') && seg.none(Char::isWhitespace)
    }
    if (!validRepo) {
        return BuildHistoryState.Error("Repositório salvo inválido: '$repo'. Use o formato 'usuario/repositorio'.")
    }

    val request = Request.Builder()
        .url("https://api.github.com/repos/$repo/actions/runs?per_page=$MAX_WORKFLOW_RUNS")
        .header("Authorization", buildGithubAuthHeader(token))
        .header("Accept", "application/vnd.github+json")
        .header("User-Agent", "OpenPhoneUse-Android")
        .get()
        .build()

    client.newCall(request).execute().use { response ->
        val body = response.body?.string().orEmpty()
        if (!response.isSuccessful) {
            val apiMessage = runCatching { JSONObject(body).optString("message") }.getOrDefault("")
            val detail = apiMessage.ifBlank { body.take(200) }.trim()
            return BuildHistoryState.Error(
                if (detail.isNotBlank()) {
                    "Erro ao consultar GitHub Actions (HTTP ${response.code}): $detail"
                } else {
                    "Erro ao consultar GitHub Actions (HTTP ${response.code})."
                },
            )
        }
        val runs = parseWorkflowRuns(body)
        return BuildHistoryState.Loaded(repo = repo, runs = runs)
    }
}

internal fun parseWorkflowRuns(rawJson: String): List<BuildRun> {
    if (rawJson.isBlank()) return emptyList()
    val root = JSONObject(rawJson)
    val array = root.optJSONArray("workflow_runs") ?: return emptyList()
    val result = mutableListOf<BuildRun>()
    val limit = minOf(array.length(), MAX_WORKFLOW_RUNS)
    for (i in 0 until limit) {
        val item = array.optJSONObject(i) ?: continue
        val id = item.optLong("id")
        val title = item.optString("display_title")
            .ifBlank { item.optString("name") }
            .ifBlank { "Workflow #$id" }
        val status = item.optString("status")
        val conclusion = item.optString("conclusion").takeIf { it.isNotBlank() && it != "null" }
        val branch = item.optString("head_branch")
        val createdAt = item.optString("created_at")
            .ifBlank { item.optString("run_started_at") }
            .ifBlank { item.optString("updated_at") }
        val htmlUrl = item.optString("html_url")
        result.add(
            BuildRun(
                id = id,
                title = title,
                status = status,
                conclusion = conclusion,
                branch = branch,
                createdAt = createdAt,
                htmlUrl = htmlUrl,
            ),
        )
    }
    return result
}

internal fun formatBuildStatus(status: String, conclusion: String?): Pair<String, Color> {
    val normalizedStatus = status.lowercase()
    val normalizedConclusion = conclusion?.lowercase()
    return when {
        normalizedStatus == "completed" && normalizedConclusion == "success" -> "Sucesso" to Color(0xFF22C55E)
        normalizedStatus == "completed" && normalizedConclusion == "failure" -> "Falhou" to Color(0xFFEF4444)
        normalizedStatus == "completed" && normalizedConclusion == "cancelled" -> "Cancelado" to Color(0xFF94A3B8)
        normalizedStatus == "completed" && normalizedConclusion == "skipped" -> "Ignorado" to Color(0xFF94A3B8)
        normalizedStatus == "completed" && normalizedConclusion == "timed_out" -> "Tempo esgotado" to Color(0xFFF59E0B)
        normalizedStatus == "completed" && normalizedConclusion == "action_required" -> "Ação necessária" to Color(0xFFF59E0B)
        normalizedStatus == "in_progress" -> "Em andamento" to Color(0xFF38BDF8)
        normalizedStatus in setOf("queued", "waiting", "pending", "requested") -> "Na fila" to Color(0xFFF59E0B)
        !normalizedConclusion.isNullOrBlank() -> normalizedConclusion.replace('_', ' ').replaceFirstChar(Char::uppercase) to Color(0xFFCBD5E1)
        normalizedStatus.isNotBlank() -> normalizedStatus.replace('_', ' ').replaceFirstChar(Char::uppercase) to Color(0xFFCBD5E1)
        else -> "Desconhecido" to Color(0xFF94A3B8)
    }
}

internal fun formatBuildTimestamp(isoTimestamp: String): String {
    if (isoTimestamp.isBlank()) return "-"
    return runCatching {
        Instant.parse(isoTimestamp)
            .atZone(ZoneId.systemDefault())
            .format(BUILD_TIME_FORMATTER)
    }.getOrDefault(isoTimestamp)
}
