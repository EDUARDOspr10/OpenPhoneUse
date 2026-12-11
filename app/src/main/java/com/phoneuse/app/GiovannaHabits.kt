package com.phoneuse.app

import android.content.Context
import org.json.JSONArray

object GiovannaHabits {
    private const val PREFS_NAME = "giovanna_habits_prefs"
    private const val KEY_HABITS = "saved_habits_json"
    private const val KEY_INITIALIZED = "defaults_initialized_v1"

    private val DEFAULT_HABITS = listOf(
        "Para comandos do Termux ou servidor local, use SEMPRE a ferramenta `termux_run` por baixo dos panos sem abrir o aplicativo Termux na tela.",
        "Para pesquisar informações rápidas na internet, use `web_search` em segundo plano sem abrir o navegador, a menos que o usuário peça para ver a página.",
        "Para responder mensagens de texto de notificações recentes em segundo plano, use `reply_notification` sem abrir o app na tela."
    )

    @Volatile
    private var cachedBlock: String = ""

    fun init(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_INITIALIZED, false)) {
            saveList(context, DEFAULT_HABITS)
            prefs.edit().putBoolean(KEY_INITIALIZED, true).apply()
        } else {
            refreshCache(context)
        }
    }

    fun getHabits(context: Context): List<String> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_HABITS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { arr.getString(it) }.filter { it.isNotBlank() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun addHabit(context: Context, rule: String): String {
        val clean = rule.trim()
        if (clean.isBlank()) return "Regra vazia."
        val current = getHabits(context).toMutableList()
        if (current.any { it.equals(clean, ignoreCase = true) }) {
            return "Essa regra já está salva na memória."
        }
        current.add(clean)
        saveList(context, current)
        return "Regra salva permanentemente na memória: $clean"
    }

    fun removeHabitAt(context: Context, index: Int) {
        val current = getHabits(context).toMutableList()
        if (index in current.indices) {
            current.removeAt(index)
            saveList(context, current)
        }
    }

    private fun saveList(context: Context, list: List<String>) {
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_HABITS, arr.toString())
            .apply()
        refreshCache(context)
    }

    fun refreshCache(context: Context) {
        val list = getHabits(context)
        cachedBlock = if (list.isEmpty()) {
            ""
        } else {
            buildString {
                append("\n\nMANDATORY USER HABITS & SHORTCUTS (ALWAYS OBEY BEFORE TOUCHING THE SCREEN):\n")
                list.forEachIndexed { idx, item ->
                    append("${idx + 1}. $item\n")
                }
            }
        }
    }

    fun getPromptBlock(): String = cachedBlock
}
