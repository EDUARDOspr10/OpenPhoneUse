package com.phoneuse.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AppDebugLog {
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())
    private val entries = ArrayDeque<String>(300)

    private val _logText = MutableStateFlow("Nenhum evento registrado ainda.")
    val logText: StateFlow<String> = _logText

    @Synchronized
    fun log(tag: String, msg: String) {
        val line = "[${fmt.format(Date())}] [$tag] $msg"
        if (entries.size >= 300) entries.removeFirst()
        entries.addLast(line)
        _logText.value = entries.joinToString("\n")
    }

    @Synchronized
    fun clear() {
        entries.clear()
        _logText.value = "Log limpo."
    }

    fun copyToClipboard(context: Context) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("OpenPhoneUse Logs", _logText.value))
        Toast.makeText(context, "Log completo copiado!", Toast.LENGTH_SHORT).show()
    }
}
