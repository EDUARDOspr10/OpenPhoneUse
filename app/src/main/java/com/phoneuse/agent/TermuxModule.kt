package com.phoneuse.agent

import com.phoneuse.model.ToolSpec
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
import java.util.concurrent.TimeUnit

internal class TermuxModule : ToolModule {
    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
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
    )

    override suspend fun run(name: String, args: JsonObject, context: ToolContext): ToolResult {
        if (name != NAME) return ToolResult("Unknown tool", null, null, null)
        val cmd = args["command"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (cmd.isBlank()) return ToolResult("Empty command", null, null, null)

        val output = withContext(Dispatchers.IO) {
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

        return ToolResult(output, null, null, null)
    }

    companion object {
        const val NAME = "termux_run"
    }
}
