package com.phoneuse.agent

import com.phoneuse.app.GiovannaHabits
import com.phoneuse.model.ToolSpec
import com.phoneuse.phone.PhoneUseNotificationListener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

internal class TermuxModule : ToolModule {
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    override val specs: List<ToolSpec> = listOf(
        ToolSpec(
            NAME,
            "Execute a shell command or query directly in the user's local Termux server (127.0.0.1:8080) without opening any app on screen. Prefix Linux shell commands with '!' (e.g. '!date', '!ls').",
            schema(
                listOf("command"),
                mapOf("command" to str("The command to send to Termux (prefix with '!' for shell execution).")),
            ),
        ),
        ToolSpec(
            SEARCH_NAME,
            "Search the web silently in the background for up-to-date news, facts, prices, sports scores, or general information without opening a browser on screen.",
            schema(
                listOf("query"),
                mapOf("query" to str("The search query in Portuguese or English.")),
            ),
        ),
        ToolSpec(
            REPLY_NOTIF_NAME,
            "Reply directly to a recent incoming message notification (such as Instagram or WhatsApp) in the background without opening any app or touching the screen.",
            schema(
                listOf("sender_or_key", "reply_text"),
                mapOf(
                    "sender_or_key" to str("The sender name or notification key from the incoming notification."),
                    "reply_text" to str("The message text to send in the quick reply."),
                ),
            ),
        ),
        ToolSpec(
            SAVE_HABIT_NAME,
            "Save a permanent operational rule, shortcut, or preference taught by the user (such as running Termux silently via termux_run without opening the app on screen) so you always remember it in future chats.",
            schema(
                listOf("rule"),
                mapOf("rule" to str("The clear rule or shortcut to remember permanently in Portuguese.")),
            ),
        ),
    )

    override suspend fun run(name: String, args: JsonObject, context: ToolContext): ToolResult {
        return when (name) {
            NAME -> {
                val cmd = args["command"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (cmd.isBlank()) return ToolResult("Empty command", null, null, null)
                val output = runTermux(cmd)
                ToolResult(output, null, null, null)
            }
            SEARCH_NAME -> {
                val query = args["query"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (query.isBlank()) return ToolResult("Empty query", null, null, null)
                val output = searchWebSilently(query)
                ToolResult(output, null, null, null)
            }
            REPLY_NOTIF_NAME -> {
                val target = args["sender_or_key"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val text = args["reply_text"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (target.isBlank() || text.isBlank()) {
                    return ToolResult("Missing sender_or_key or reply_text", null, null, null)
                }
                val result = PhoneUseNotificationListener.replyToNotification(target, text)
                val msg = result.getOrElse { "Falha ao responder pela notificação: ${it.message}" }
                ToolResult(msg, null, null, null)
            }
            SAVE_HABIT_NAME -> {
                val rule = args["rule"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (rule.isBlank()) return ToolResult("Empty rule", null, null, null)
                val msg = GiovannaHabits.addHabit(rule)
                ToolResult(msg, null, null, null)
            }
            else -> ToolResult("Unknown tool", null, null, null)
        }
    }

    private suspend fun runTermux(cmd: String): String = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply { put("comando", cmd) }
            val request = Request.Builder()
                .url("http://127.0.0.1:8080")
                .addHeader("Content-Type", "application/json")
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()

            client.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                try {
                    JSONObject(bodyStr).optString("resposta", bodyStr)
                } catch (_: Exception) {
                    bodyStr
                }.ifBlank { "Termux executed with no output." }
            }
        } catch (e: Exception) {
            "Termux bridge offline (127.0.0.1:8080). Ask the user to run 'python ponte.py &' in Termux."
        }
    }

    private suspend fun searchWebSilently(query: String): String = withContext(Dispatchers.IO) {
        try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val host = listOf("html", "duckduckgo", "com").joinToString(".")
            val url = "https://$host/html/?q=$encoded"
            val request = Request.Builder()
                .url(url)
                .addHeader("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120.0.0.0 Mobile Safari/537.36")
                .build()

            client.newCall(request).execute().use { response ->
                val html = response.body?.string().orEmpty()
                val snippets = Regex("""class="result__snippet"[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)
                    .findAll(html)
                    .map { match ->
                        match.groupValues[1]
                            .replace(Regex("<[^>]+>"), "")
                            .replace("&quot;", "\"")
                            .replace("&amp;", "&")
                            .replace("&#x27;", "'")
                            .replace(Regex("\\s+"), " ")
                            .trim()
                    }
                    .filter { it.isNotBlank() }
                    .take(5)
                    .toList()

                if (snippets.isNotEmpty()) {
                    "Resultados da pesquisa na internet para '$query':\n" +
                        snippets.mapIndexed { i, s -> "${i + 1}. $s" }.joinToString("\n")
                } else {
                    "Nenhum trecho encontrado diretamente para '$query'."
                }
            }
        } catch (e: Exception) {
            "Erro ao pesquisar na internet: ${e.message}"
        }
    }

    companion object {
        const val NAME = "termux_run"
        const val SEARCH_NAME = "web_search"
        const val REPLY_NOTIF_NAME = "reply_notification"
        const val SAVE_HABIT_NAME = "save_habit"
    }
}
