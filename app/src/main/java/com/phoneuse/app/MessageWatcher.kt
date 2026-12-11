package com.phoneuse.app

import android.content.Context
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

object MessageWatcher {
    private val _isWatching = MutableStateFlow(false)
    val isWatching: StateFlow<Boolean> = _isWatching

    private val _currentSeconds = MutableStateFlow(15)
    val currentSeconds: StateFlow<Int> = _currentSeconds

    private var watchJob: Job? = null

    private const val DEFAULT_PROMPT =
        "Verifique as notificações recentes de WhatsApp ou Instagram. Se houver mensagem nova que ainda não foi lida, me dê um resumo rápido e carinhoso dizendo quem mandou e o assunto. Se não houver novidade, responda apenas: Sem novidades."

    fun getSavedPrompt(context: Context): String {
        val prefs = context.getSharedPreferences("vigia_prefs", Context.MODE_PRIVATE)
        return prefs.getString("custom_prompt", DEFAULT_PROMPT) ?: DEFAULT_PROMPT
    }

    fun getSavedSeconds(context: Context): Int {
        val prefs = context.getSharedPreferences("vigia_prefs", Context.MODE_PRIVATE)
        val saved = prefs.getInt("custom_seconds", 15)
        _currentSeconds.value = saved
        return saved
    }

    fun formatLabel(seconds: Int): String {
        return if (seconds >= 60) "${seconds / 60}m" else "${seconds}s"
    }

    fun startWithConfig(
        context: Context,
        customPrompt: String,
        intervalSeconds: Int,
        onCheckMessages: (String) -> Unit
    ) {
        val userOrder = customPrompt.trim().ifBlank { DEFAULT_PROMPT }
        val finalSeconds = if (intervalSeconds < 5) 15 else intervalSeconds

        context.getSharedPreferences("vigia_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("custom_prompt", userOrder)
            .putInt("custom_seconds", finalSeconds)
            .apply()

        val silentSystemPrompt =
            "MODO VIGIA SILENCIOSO (SEGUNDO PLANO): Use APENAS a ferramenta interna notifications_recent para ler as notificações do sistema. É PROIBIDO usar get_screen, open_app, tap ou scroll na tela. Execute a seguinte instrução do Eduardo apenas lendo os dados das notificações: $userOrder"

        stop()
        _currentSeconds.value = finalSeconds
        _isWatching.value = true

        val label = formatLabel(finalSeconds)
        Toast.makeText(context, "Vigia silencioso ativo a cada $label", Toast.LENGTH_SHORT).show()

        watchJob = CoroutineScope(Dispatchers.Main).launch {
            while (isActive && _isWatching.value) {
                onCheckMessages(silentSystemPrompt)
                delay(finalSeconds * 1000L)
            }
        }
    }

    fun stop() {
        _isWatching.value = false
        try {
            watchJob?.cancel()
        } catch (_: Exception) {}
        watchJob = null
    }
}
