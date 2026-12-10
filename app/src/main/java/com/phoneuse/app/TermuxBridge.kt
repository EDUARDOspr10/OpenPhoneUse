package com.phoneuse.app

import android.content.Context
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

object TermuxBridge {
    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    fun sendCommand(context: Context, comando: String, onResult: ((String) -> Unit)? = null) {
        val cleanCmd = comando.trim()
        if (cleanCmd.isBlank()) {
            Toast.makeText(context, "Digite um comando na barra antes de tocar em Termux", Toast.LENGTH_SHORT).show()
            return
        }

        Toast.makeText(context, "Enviando ao Termux...", Toast.LENGTH_SHORT).show()

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val json = JSONObject().apply {
                    put("comando", cleanCmd)
                }
                val request = Request.Builder()
                    .url("http://127.0.0.1:8080")
                    .addHeader("Content-Type", "application/json")
                    .post(json.toString().toRequestBody("application/json".toMediaType()))
                    .build()

                client.newCall(request).execute().use { response ->
                    val bodyStr = response.body?.string().orEmpty()
                    val reply = try {
                        JSONObject(bodyStr).optString("resposta", bodyStr)
                    } catch (_: Exception) {
                        bodyStr
                    }.ifBlank { "Termux respondeu sem texto." }

                    CoroutineScope(Dispatchers.Main).launch {
                     Toast.makeText(context, reply, Toast.LENGTH_LONG).show()
                        GiovannaSpeaker.speak(context, reply)
                        onResult?.invoke(reply)
                        
                    }
                }
            } catch (e: Exception) {
                CoroutineScope(Dispatchers.Main).launch {
                    val msg = "Termux desconectado. Rode 'python ponte.py &' no Termux."
                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                    GiovannaSpeaker.speak(context, msg)
                }
            }
        }
    }
}
