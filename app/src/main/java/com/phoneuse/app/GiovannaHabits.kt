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
    private var appCtx: Context? = null

    @Volatile
    private var cachedBlock: String = ""

    fun init(context: Context) {
        val ctx = context.applicationContext
        appCtx = ctx
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_INITIALIZED, false)) {
            saveList(ctx, DEFAULT_HABITS)
            prefs.edit().putBoolean(KEY_INITIALIZED, true).apply()
        } else {
            refreshCache(ctx)
        }
    }

    fun getHabits(context: Context): List<String> {
        val ctx = context.applicationContext
        appCtx = ctx
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_HABITS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { arr.getString(it) }.filter { it.isNotBlank() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun addHabit(rule: String, context: Context? = null): String {
        val ctx = context?.applicationContext ?: appCtx
            ?: return "Memória ainda não inicializada."
        val clean = rule.trim()
        if (clean.isBlank()) return "Regra vazia."
        val current = getHabits(ctx).toMutableList()
        if (current.any { it.equals(clean, ignoreCase = true) }) {
            return "Essa regra já está salva na memória."
        }
        current.add(clean)
        saveList(ctx, current)
        return "Regra salva permanentemente na memória: $clean"
    }

    fun removeHabitAt(context: Context, index: Int) {
        val ctx = context.applicationContext
        val current = getHabits(ctx).toMutableList()
        if (index in current.indices) {
            current.removeAt(index)
            saveList(ctx, current)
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
