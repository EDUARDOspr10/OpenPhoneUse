package com.phoneuse.app

import android.content.Context
import org.json.JSONArray

object GiovannaHabits {
    private const val PREFS_NAME = "giovanna_habits_prefs"
    private const val KEY_HABITS = "saved_habits_json"
    private const val KEY_INITIALIZED = "defaults_initialized_v3"

    private val DEFAULT_HABITS = listOf(
        "Para comandos do Termux ou servidor local, use SEMPRE a ferramenta `termux_run` por baixo dos panos sem abrir o aplicativo Termux na tela.",
        "Para pesquisar informações rápidas na internet, use `web_search` em segundo plano sem abrir o navegador, a menos que o usuário peça para ver a página.",
        "Para responder mensagens de texto de notificações recentes em segundo plano, use `reply_notification` sem abrir o app na tela.",
        "No Termux local (127.0.0.1:8080), o usuário possui o Google Antigravity CLI (`agy` com Gemini 4 Hydrogen High) e as bibliotecas Python `trimesh`, `numpy` e 'scipy' instalados. Para criar jogos, aplicativos, scripts complexos ou modelos 3D, sempre execute `!agy -p \"...\"` via `termux_run` sem abrir o app na tela.",
        "Sempre que criar ou modificar um modelo 3D (.glb ou .obj) no Termux usando `trimesh` ou `agy`, salve em `/sdcard/Download/` e abra imediatamente o visualizador 3D interno usando a ferramenta `preview_3d_file` em vez de abrir o Prisma 3D.",
        "APRENDIZADO CONTÍNUO: Sempre que o usuário ensinar um procedimento novo, corrigir um erro ou definir uma preferência importante na conversa, salve automaticamente usando `save_habit` sem precisar que ele peça.",
        "TRAVA PREVENTIVA: Antes de executar comandos destrutivos (apagar arquivos/pastas, sobrescrever projetos sem backup, encerrar serviços críticos), enviar mensagens externas, fazer ações financeiras ou gravar regras contraditórias, pause, explique o risco em uma frase curta e peça confirmação explícita do usuário."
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
            val existing = getHabits(ctx).toMutableList()
            DEFAULT_HABITS.forEach { rule ->
                if (existing.none { it.equals(rule, ignoreCase = true) }) {
                    existing.add(rule)
                }
            }
            saveList(ctx, existing)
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
