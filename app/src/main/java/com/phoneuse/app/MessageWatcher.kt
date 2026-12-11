package com.phoneuse.app

import android.content.Context
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.Collections

object MessageWatcher {
    private val _isWatching = MutableStateFlow(false)
    val isWatching: StateFlow<Boolean> = _isWatching

    private val _currentSeconds = MutableStateFlow(0)
    val currentSeconds: StateFlow<Int> = _currentSeconds

    private var activeCallback: ((String) -> Unit)? = null
    private var cooldownJob: Job? = null
    private val answeredKeys = Collections.synchronizedSet(LinkedHashSet<String>())

    val SUPPORTED_APPS = listOf(
        "com.instagram.android" to "Instagram",
        "com.whatsapp" to "WhatsApp",
        "com.whatsapp.w4b" to "WhatsApp Business",
        "org.telegram.messenger" to "Telegram",
        "com.facebook.orca" to "Messenger"
    )

    private const val DEFAULT_PROMPT =
        "Responda de forma natural, rápida e bem-humorada como se fosse eu, usando a ferramenta reply_notification."

    fun getSavedPrompt(context: Context): String {
        val prefs = context.getSharedPreferences("vigia_prefs", Context.MODE_PRIVATE)
        return prefs.getString("custom_prompt", DEFAULT_PROMPT) ?: DEFAULT_PROMPT
    }

    fun getSavedSeconds(context: Context): Int {
        val prefs = context.getSharedPreferences("vigia_prefs", Context.MODE_PRIVATE)
        val saved = prefs.getInt("custom_seconds", 0)
        _currentSeconds.value = saved
        return saved
    }

    fun getAllowedPackages(context: Context): Set<String> {
        val prefs = context.getSharedPreferences("vigia_prefs", Context.MODE_PRIVATE)
        return prefs.getStringSet("allowed_packages", setOf("com.instagram.android"))
            ?: setOf("com.instagram.android")
    }

    fun setAllowedPackages(context: Context, packages: Set<String>) {
        context.getSharedPreferences("vigia_prefs", Context.MODE_PRIVATE)
            .edit()
            .putStringSet("allowed_packages", packages)
            .apply()
    }

    fun formatLabel(seconds: Int): String {
        return if (seconds <= 0) "Auto" else if (seconds >= 60) "${seconds / 60}m" else "${seconds}s"
    }

    fun startWithConfig(
        context: Context,
        customPrompt: String,
        intervalSeconds: Int,
        onCheckMessages: (String) -> Unit
    ) {
        val userOrder = customPrompt.trim().ifBlank { DEFAULT_PROMPT }

        context.getSharedPreferences("vigia_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("custom_prompt", userOrder)
            .putInt("custom_seconds", intervalSeconds)
            .apply()

        stop()
        activeCallback = onCheckMessages
        _currentSeconds.value = intervalSeconds
        _isWatching.value = true

        val allowedNames = SUPPORTED_APPS
            .filter { getAllowedPackages(context).contains(it.first) }
            .joinToString(", ") { it.second }
            .ifBlank { "Nenhum app marcado" }

        Toast.makeText(context, "Vigia ativo ($allowedNames) — dispara ao receber msg", Toast.LENGTH_SHORT).show()
    }

    fun onNewNotification(
        context: Context,
        packageName: String,
        appLabel: String,
        sender: String,
        message: String,
        notificationKey: String
    ) {
        if (!_isWatching.value) return
        val callback = activeCallback ?: return
        val allowed = getAllowedPackages(context)
        if (!allowed.contains(packageName)) return

        val fingerprint = "$packageName|$sender|$message"
        if (!answeredKeys.add(fingerprint)) return
        if (answeredKeys.size > 100) {
            answeredKeys.clear()
            answeredKeys.add(fingerprint)
        }

        val userOrder = getSavedPrompt(context)
        val prompt = """
            MODO VIGIA INVISÍVEL (POR BAIXO DOS PANOS):
            Chegou uma nova notificação agora:
            - Aplicativo: $appLabel ($packageName)
            - Remetente: $sender
            - Mensagem: $message
            - Chave da notificação: $notificationKey

            REGRAS OBRIGATÓRIAS:
            1. É PROIBIDO usar get_screen, open_app, tap ou scroll na tela. Faça tudo invisível em segundo plano.
            2. Siga esta instrução do Eduardo para decidir se e como responder: $userOrder
            3. Se decidir responder, use OBRIGATORIAMENTE a ferramenta `reply_notification` passando `sender_or_key` = "$notificationKey" e `reply_text` com a sua resposta.
            4. Se a instrução disser para ignorar esse contato ou assunto, apenas diga que ignorou sem chamar `reply_notification`.
        """.trimIndent()

        cooldownJob = CoroutineScope(Dispatchers.Main).launch {
            delay(1500L)
            if (_isWatching.value) {
                callback(prompt)
            }
        }
    }

    fun stop() {
        _isWatching.value = false
        activeCallback = null
        try {
            cooldownJob?.cancel()
        } catch (_: Exception) {}
        cooldownJob = null
    }
}
