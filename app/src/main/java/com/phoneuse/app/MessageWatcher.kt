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

    private var watchJob: Job? = null

    fun toggle(context: Context, onCheckMessages: (String) -> Unit) {
        if (_isWatching.value) {
            stop()
            Toast.makeText(context, "Vigia de mensagens desativado", Toast.LENGTH_SHORT).show()
        } else {
            start(context, onCheckMessages)
        }
    }

    fun start(context: Context, onCheckMessages: (String) -> Unit) {
        stop()
        _isWatching.value = true
        Toast.makeText(context, "Vigia ativo: checando a cada 15s", Toast.LENGTH_SHORT).show()

        watchJob = CoroutineScope(Dispatchers.Main).launch {
            while (isActive && _isWatching.value) {
                onCheckMessages(
                    "Verifique as notificações recentes que chegaram agora no celular. Se houver alguma mensagem nova de WhatsApp ou Instagram que você ainda não leu, me dê um relatório rápido, carinhoso e direto em português dizendo quem mandou e o assunto, sem abrir nenhum aplicativo."
                )
                delay(15_000L)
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
