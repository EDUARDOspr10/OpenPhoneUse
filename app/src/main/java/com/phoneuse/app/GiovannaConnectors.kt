package com.phoneuse.app

import android.content.Context
import android.content.Intent
import android.os.Environment
import android.widget.Toast
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

object GiovannaConnectors {
    private const val PREFS = "giovanna_connectors_v2"
    private const val KEY_LIST = "connectors_json_list"
    private const val KEY_INIT = "connectors_initialized_v2"

    data class AiConnector(
        val id: String,
        val name: String,
        val category: String,
        val endpointUrl: String,
        val modelId: String,
        val apiKey: String,
        val enabled: Boolean
    )

    data class Model3DPreview(
        val tempFilePath: String,
        val fileName: String,
        val sourceAi: String,
        val prompt: String
    )

    private val _active3dPreview = MutableStateFlow<Model3DPreview?>(null)
    val active3dPreview: StateFlow<Model3DPreview?> = _active3dPreview

    @Volatile
    private var appCtx: Context? = null

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    fun init(context: Context) {
        val ctx = context.applicationContext
        appCtx = ctx
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_INIT, false)) {
            val defaults = listOf(
                AiConnector(
                    id = "builtin_tripo3d",
                    name = "Tripo3D AI",
                    category = "3D",
                    endpointUrl = "https://" + "api.tripo3d.ai/v2/openapi/task",
                    modelId = "text_to_model",
                    apiKey = "",
                    enabled = true
                ),
                AiConnector(
                    id = "builtin_openrouter",
                    name = "OpenRouter (DeepSeek / Llama)",
                    category = "TEXT",
                    endpointUrl = "https://" + "openrouter.ai/api/v1/chat/completions",
                    modelId = "deepseek/deepseek-r1:free",
                    apiKey = "",
                    enabled = true
                ),
                AiConnector(
                    id = "builtin_pollinations",
                    name = "Pollinations AI (Flux/Turbo)",
                    category = "IMAGE",
                    endpointUrl = "https://" + "image.pollinations.ai/prompt/",
                    modelId = "flux",
                    apiKey = "",
                    enabled = true
                )
            )
            saveConnectors(ctx, defaults)
            prefs.edit().putBoolean(KEY_INIT, true).apply()
        }
    }

    fun getConnectors(context: Context): List<AiConnector> {
        val ctx = context.applicationContext
        appCtx = ctx
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LIST, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                AiConnector(
                    id = o.optString("id"),
                    name = o.optString("name"),
                    category = o.optString("category", "TEXT"),
                    endpointUrl = o.optString("endpointUrl"),
                    modelId = o.optString("modelId"),
                    apiKey = o.optString("apiKey"),
                    enabled = o.optBoolean("enabled", true)
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveConnectors(context: Context, list: List<AiConnector>) {
        val arr = JSONArray()
        list.forEach { c ->
            arr.put(JSONObject().apply {
                put("id", c.id)
                put("name", c.name)
                put("category", c.category)
                put("endpointUrl", c.endpointUrl)
                put("modelId", c.modelId)
                put("apiKey", c.apiKey)
                put("enabled", c.enabled)
            })
        }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_LIST, arr.toString()).apply()
    }

    fun addConnector(
        context: Context,
        name: String,
        category: String,
        endpointUrl: String,
        modelId: String,
        apiKey: String
    ) {
        val current = getConnectors(context).toMutableList()
        current.add(
            AiConnector(
                id = "custom_${System.currentTimeMillis()}",
                name = name.trim(),
                category = category.trim().uppercase(),
                endpointUrl = endpointUrl.trim(),
                modelId = modelId.trim(),
                apiKey = apiKey.trim(),
                enabled = true
            )
        )
        saveConnectors(context, current)
    }

    fun toggleConnector(context: Context, id: String, enabled: Boolean) {
        val updated = getConnectors(context).map { if (it.id == id) it.copy(enabled = enabled) else it }
        saveConnectors(context, updated)
    }

    fun updateApiKey(context: Context, id: String, newKey: String, newModel: String) {
        val updated = getConnectors(context).map {
            if (it.id == id) it.copy(apiKey = newKey.trim(), modelId = newModel.trim()) else it
        }
        saveConnectors(context, updated)
    }

    fun removeConnector(context: Context, id: String) {
        val updated = getConnectors(context).filterNot { it.id == id }
        saveConnectors(context, updated)
    }

    fun closePreview(deleteTemp: Boolean = true) {
        val current = _active3dPreview.value
        if (deleteTemp && current != null) {
            try { File(current.tempFilePath).delete() } catch (_: Exception) {}
        }
        _active3dPreview.value = null
    }

    fun openLocalPreview(filePath: String, sourceAi: String = "Termux / Antigravity 3D"): String {
        val ctx = appCtx ?: return "Contexto não inicializado."
        val tempDir = File(ctx.cacheDir, "3d_previews").apply { mkdirs() }
        val fileName = File(filePath).name.ifBlank { "modelo_${System.currentTimeMillis() % 10000}.glb" }
        val localTemp = File(tempDir, fileName)

        val directFile = File(filePath)
        if (directFile.exists() && directFile.canRead() && directFile.length() > 0L) {
            directFile.copyTo(localTemp, overwrite = true)
        } else {
            try {
                val payload = JSONObject().apply { put("comando", "!base64 -w 0 \"$filePath\"") }
                val req = Request.Builder()
                    .url("http://127.0.0.1:8080")
                    .addHeader("Content-Type", "application/json")
                    .post(payload.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                client.newCall(req).execute().use { resp ->
                    val b64 = JSONObject(resp.body?.string().orEmpty()).optString("resposta").trim()
                    if (b64.length > 50 && !b64.contains("No such file")) {
                        val bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                        localTemp.writeBytes(bytes)
                    }
                }
            } catch (_: Exception) {}
        }

        if (!localTemp.exists() || localTemp.length() == 0L) {
            return "Não foi possível carregar o arquivo 3D de: $filePath"
        }

        _active3dPreview.value = Model3DPreview(
            tempFilePath = localTemp.absolutePath,
            fileName = fileName,
            sourceAi = sourceAi,
            prompt = File(fileName).nameWithoutExtension
        )
        return "Prévia 3D interativa aberta na tela para '$fileName' (gerado por $sourceAi)."
    }


    fun approveAndSavePreview(context: Context, openPrisma: Boolean = false) {
        val current = _active3dPreview.value ?: return
        try {
            val tempFile = File(current.tempFilePath)
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!downloadsDir.exists()) downloadsDir.mkdirs()
            val finalFile = File(downloadsDir, current.fileName)
            if (tempFile.exists()) {
                tempFile.copyTo(finalFile, overwrite = true)
                if (tempFile.absolutePath != finalFile.absolutePath) {
                    tempFile.delete()
                }
            }
            _active3dPreview.value = null
            Toast.makeText(context, "Salvo em Downloads: ${finalFile.name}", Toast.LENGTH_LONG).show()

            if (openPrisma) {
                val launch = context.packageManager.getLaunchIntentForPackage("com.prisma3D.prisma3D")
                    ?: context.packageManager.getLaunchIntentForPackage("com.prisma3d.prisma3d")
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(launch)
                } else {
                    Toast.makeText(context, "Prisma 3D não encontrado, mas o arquivo já está em Downloads!", Toast.LENGTH_SHORT).show()
                }
            }
        } catch (e: Exception) {
            Toast.makeText(context, "Erro ao salvar: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

        fun consultSpecialistAi(
        prompt: String,
        preferredNameOrModel: String = "",
        allowFallback: Boolean = false
    ): String {
        val ctx = appCtx ?: return "Conectores ainda não inicializados."
        val activeTextAis = getConnectors(ctx).filter { it.enabled && it.category == "TEXT" }
        if (activeTextAis.isEmpty()) {
            return "Nenhum conector de Texto/Código está ativado no menu Conectores."
        }

        val ordered = if (preferredNameOrModel.isNotBlank()) {
            val q = preferredNameOrModel.lowercase()
            val match = activeTextAis.filter {
                it.name.lowercase().contains(q) || it.modelId.lowercase().contains(q)
            }
            (match + activeTextAis).distinctBy { it.id }
        } else {
            activeTextAis
        }

        val candidates = if (allowFallback) ordered else listOf(ordered.first())
        val failedNotes = mutableListOf<String>()

        for (conn in candidates) {
            if (conn.apiKey.isBlank()) {
                failedNotes.add("${conn.name} (sem chave API configurada)")
                continue
            }
            try {
                val modelToUse = conn.modelId.ifBlank { "deepseek/deepseek-r1:free" }
                val bodyJson = JSONObject().apply {
                    put("model", modelToUse)
                    put("messages", JSONArray().apply {
                        put(JSONObject().apply {
                            put("role", "user")
                            put("content", prompt)
                        })
                    })
                }
                val url = if (conn.endpointUrl.length > 25) conn.endpointUrl else "https://" + "openrouter.ai/api/v1/chat/completions"
                val request = Request.Builder()
                    .url(url)
                    .addHeader("Authorization", "Bearer ${conn.apiKey}")
                    .addHeader("Content-Type", "application/json")
                    .post(bodyJson.toString().toRequestBody("application/json".toMediaType()))
                    .build()

                client.newCall(request).execute().use { response ->
                    val raw = response.body?.string().orEmpty()
                    if (response.isSuccessful) {
                        val answer = JSONObject(raw)
                            .getJSONArray("choices")
                            .getJSONObject(0)
                            .getJSONObject("message")
                            .getString("content")
                            .trim()
                        return "[Gerado por: ${conn.name} - modelo $modelToUse]\n$answer"
                    } else {
                        failedNotes.add("${conn.name} (cota esgotada ou erro HTTP ${response.code})")
                    }
                }
            } catch (e: Exception) {
                failedNotes.add("${conn.name} (${e.message})")
            }
        }

        val remaining = ordered.drop(1).map { it.name }
        return if (!allowFallback && remaining.isNotEmpty()) {
            "A IA principal falhou: ${failedNotes.joinToString(", ")}. Você tem outras IAs disponíveis (${remaining.joinToString(", ")}). PERGUNTE AO USUÁRIO agora se ele autoriza pular para a próxima IA!"
        } else {
            "Falha ao consultar as IAs de texto: ${failedNotes.joinToString("; ")}. Informe naturalmente ao usuário."
        }
    }

    fun generate3dModel(description: String, allowFallback: Boolean = false): String {
        val ctx = appCtx ?: return "Conectores ainda não inicializados."
        val active3d = getConnectors(ctx).filter { it.enabled && it.category == "3D" }
        if (active3d.isEmpty()) {
            return "Nenhum conector 3D está ativado no menu Conectores."
        }

        val candidates = if (allowFallback) active3d else listOf(active3d.first())
        val failedNotes = mutableListOf<String>()

        for (conn in candidates) {
            if (conn.apiKey.isBlank()) {
                failedNotes.add("${conn.name} (sem chave API configurada)")
                continue
            }
            try {
                val tempDir = File(ctx.cacheDir, "3d_previews").apply { mkdirs() }
                val safeName = description.lowercase().replace(Regex("[^a-z0-9]+"), "_").take(22).trim('_').ifBlank { "modelo" }
                val fileName = "${safeName}_${System.currentTimeMillis() % 10000}.glb"
                val tempFile = File(tempDir, fileName)

                // 1. MOTOR UNIVERSAL HUGGING FACE / GRADIO SPACES (hf_...)
                if (conn.apiKey.startsWith("hf_") || conn.endpointUrl.contains("hf.space", ignoreCase = true) || conn.endpointUrl.contains("huggingface", ignoreCase = true)) {
                    val encodedPrompt = URLEncoder.encode("$description, isolated 3d asset on plain white background, studio lighting, centered", "UTF-8")
                    val imgUrl = "https://" + "image.pollinations.ai/prompt/$encodedPrompt?width=512&height=512&nologo=true"
                    val imgFile = File(tempDir, "ref_${System.currentTimeMillis()}.png")
                    client.newCall(Request.Builder().url(imgUrl).build()).execute().use { r ->
                        if (r.isSuccessful) imgFile.writeBytes(r.body?.bytes() ?: ByteArray(0))
                    }

                    val spaceUrl = if (conn.endpointUrl.contains("hf.space")) {
                        conn.endpointUrl.trimEnd('/')
                    } else {
                        "https://" + "stabilityai-triposr.hf.space"
                    }

                    val uploadBody = MultipartBody.Builder()
                        .setType(MultipartBody.FORM)
                        .addFormDataPart("files", imgFile.name, imgFile.readBytes().toRequestBody("image/png".toMediaType()))
                        .build()

                    val uploadReq = Request.Builder()
                        .url("$spaceUrl/gradio_api/upload")
                        .addHeader("Authorization", "Bearer ${conn.apiKey}")
                        .post(uploadBody)
                        .build()

                    val uploadedPath = client.newCall(uploadReq).execute().use { upResp ->
                        val raw = upResp.body?.string().orEmpty()
                        if (upResp.isSuccessful && raw.startsWith("[")) JSONArray(raw).getString(0) else null
                    }

                    if (uploadedPath != null) {
                        val callJson = JSONObject().apply {
                            put("data", JSONArray().apply {
                                put(JSONObject().apply { put("path", uploadedPath) })
                                put(true)
                                put(0.85)
                            })
                        }
                        val callReq = Request.Builder()
                            .url("$spaceUrl/gradio_api/call/run")
                            .addHeader("Authorization", "Bearer ${conn.apiKey}")
                            .addHeader("Content-Type", "application/json")
                            .post(callJson.toString().toRequestBody("application/json".toMediaType()))
                            .build()

                        val eventId = client.newCall(callReq).execute().use { cResp ->
                            val raw = cResp.body?.string().orEmpty()
                            if (cResp.isSuccessful) JSONObject(raw).optString("event_id") else ""
                        }

                        if (eventId.isNotBlank()) {
                            val sseReq = Request.Builder()
                                .url("$spaceUrl/gradio_api/call/run/$eventId")
                                .addHeader("Authorization", "Bearer ${conn.apiKey}")
                                .build()
                            client.newCall(sseReq).execute().use { sseResp ->
                                val bodyText = sseResp.body?.string().orEmpty()
                                val urlMatch = Regex("""https://[^\s"']+\.glb""").find(bodyText)?.value
                                if (!urlMatch.isNullOrBlank()) {
                                    client.newCall(Request.Builder().url(urlMatch).build()).execute().use { dl ->
                                        tempFile.writeBytes(dl.body?.bytes() ?: ByteArray(0))
                                    }
                                }
                            }
                        }
                    }

                    if (tempFile.exists() && tempFile.length() > 100) {
                        _active3dPreview.value = Model3DPreview(tempFile.absolutePath, fileName, "${conn.name} (Hugging Face)", description)
                        return "Modelo 3D gerado usando '${conn.name}' (Hugging Face) e aberto na prévia interativa na tela! Fale naturalmente qual IA você usou."
                    } else {
                        failedNotes.add("${conn.name} (servidor gratuito ocupado no momento)")
                        continue
                    }
                }

                                // 2. MOTOR UNIVERSAL MESHY AI (msy_...)
                if (conn.apiKey.startsWith("msy_") || conn.endpointUrl.contains("meshy.ai", ignoreCase = true)) {
                    val meshyUrl = "https://" + "api.meshy.ai/openapi/v2/text-to-3d"
                    val createJson = JSONObject().apply {
                        put("mode", "preview")
                        put("prompt", description)
                        put("art_style", "realistic")
                    }
                    val createReq = Request.Builder()
                        .url(meshyUrl)
                        .addHeader("Authorization", "Bearer ${conn.apiKey}")
                        .addHeader("Content-Type", "application/json")
                        .post(createJson.toString().toRequestBody("application/json".toMediaType()))
                        .build()

                    val taskId = client.newCall(createReq).execute().use { resp ->
                        val raw = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) {
                            failedNotes.add("${conn.name} (créditos esgotados ou erro ${resp.code})")
                            null
                        } else {
                            JSONObject(raw).optString("result")
                        }
                    } ?: continue

                    var glbUrl = ""
                    for (attempt in 1..20) {
                        Thread.sleep(3000L)
                        val pollReq = Request.Builder()
                            .url("$meshyUrl/$taskId")
                            .addHeader("Authorization", "Bearer ${conn.apiKey}")
                            .build()
                        client.newCall(pollReq).execute().use { pResp ->
                            val pJson = JSONObject(pResp.body?.string().orEmpty())
                            val st = pJson.optString("status")
                            if (st == "SUCCEEDED") {
                                glbUrl = pJson.optJSONObject("model_urls")?.optString("glb").orEmpty()
                            } else if (st == "FAILED" || st == "EXPIRED") {
                                failedNotes.add("${conn.name} (falhou: $st)")
                                break
                            }
                        }
                        if (glbUrl.isNotBlank()) break
                    }

                    if (glbUrl.isNotBlank()) {
                        client.newCall(Request.Builder().url(glbUrl).build()).execute().use { dl ->
                            tempFile.writeBytes(dl.body?.bytes() ?: ByteArray(0))
                        }
                        _active3dPreview.value = Model3DPreview(tempFile.absolutePath, fileName, "${conn.name} (Meshy AI)", description)
                        return "Modelo 3D gerado usando '${conn.name}' (Meshy AI) e aberto na prévia interativa na tela! Fale naturalmente qual IA você usou."
                    }
                    continue
                }

                // 3. MOTOR PADRÃO TRIPO3D / REST (tsk_...)
                val baseUrl = if (conn.endpointUrl.length > 25) conn.endpointUrl.trimEnd('/') else "https://" + "api.tripo3d.ai/v2/openapi/task"
                val createBody = JSONObject().apply {
                    put("type", "text_to_model")
                    put("prompt", description)
                }
                val createReq = Request.Builder()
                    .url(baseUrl)
                    .addHeader("Authorization", "Bearer ${conn.apiKey}")
                    .addHeader("Content-Type", "application/json")
                    .post(createBody.toString().toRequestBody("application/json".toMediaType()))
                    .build()

                val taskId = client.newCall(createReq).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        failedNotes.add("${conn.name} (créditos esgotados ou erro ${resp.code})")
                        null
                    } else {
                        JSONObject(raw).getJSONObject("data").getString("task_id")
                    }
                } ?: continue

                var modelUrl = ""
                for (attempt in 1..18) {
                    Thread.sleep(3000L)
                    val statusReq = Request.Builder()
                        .url("$baseUrl/$taskId")
                        .addHeader("Authorization", "Bearer ${conn.apiKey}")
                        .build()
                    client.newCall(statusReq).execute().use { sResp ->
                        val sJson = JSONObject(sResp.body?.string().orEmpty()).getJSONObject("data")
                        val status = sJson.optString("status")
                        if (status == "success") {
                            val output = sJson.optJSONObject("output")
                            modelUrl = output?.optString("model").orEmpty()
                                .ifBlank { output?.optString("pbr_model").orEmpty() }
                        } else if (status == "failed" || status == "cancelled") {
                            failedNotes.add("${conn.name} (falhou na nuvem)")
                            break
                        }
                    }
                    if (modelUrl.isNotBlank()) break
                }

                if (modelUrl.isNotBlank()) {
                    client.newCall(Request.Builder().url(modelUrl).build()).execute().use { dlResp ->
                        tempFile.writeBytes(dlResp.body?.bytes() ?: ByteArray(0))
                    }
                    _active3dPreview.value = Model3DPreview(tempFile.absolutePath, fileName, conn.name, description)
                    return "Modelo 3D gerado com sucesso pela IA '${conn.name}' e aberto na prévia 3D interativa na tela! Fale naturalmente qual IA você usou."
                }
            } catch (e: Exception) {
                failedNotes.add("${conn.name} (${e.message})")
            }
        }

        val remaining = active3d.drop(1).map { it.name }
        return if (!allowFallback && remaining.isNotEmpty()) {
            "A IA 3D principal falhou: ${failedNotes.joinToString(", ")}. Você tem outras IAs 3D disponíveis (${remaining.joinToString(", ")}). PERGUNTE AO USUÁRIO agora se ele autoriza pular para a próxima IA!"
        } else {
            "Não foi possível gerar o modelo 3D (${failedNotes.joinToString("; ")}). Informe naturalmente ao usuário."
        }
    }

    fun generateImageAsset(prompt: String, allowFallback: Boolean = false): String {
        val ctx = appCtx ?: return "Conectores ainda não inicializados."
        val activeImg = getConnectors(ctx).filter { it.enabled && it.category == "IMAGE" }
        if (activeImg.isEmpty()) {
            return "Nenhum conector de Imagem está ativado no menu Conectores."
        }
        val engines = if (allowFallback) listOf("flux", "turbo") else listOf("flux")
        for (engine in engines) {
            try {
                val encoded = URLEncoder.encode(prompt, "UTF-8")
                val url = "https://" + "image.pollinations.ai/prompt/$encoded?model=$engine&nologo=true"
                val req = Request.Builder().url(url).build()
                val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (!downloadsDir.exists()) downloadsDir.mkdirs()
                val outFile = File(downloadsDir, "giovanna_art_${System.currentTimeMillis() % 100000}.jpg")

                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val bytes = resp.body?.bytes() ?: ByteArray(0)
                        if (bytes.isNotEmpty()) {
                            outFile.writeBytes(bytes)
                            return "Imagem gerada pela IA 'Pollinations AI (motor $engine)' e salva em: ${outFile.absolutePath}. Conte naturalmente ao usuário qual IA gerou."
                        }
                    }
                }
            } catch (_: Exception) {}
        }
        return if (!allowFallback) {
            "O motor principal de imagem (Flux) falhou ou está esgotado. PERGUNTE AO USUÁRIO agora se ele autoriza pular para o motor alternativo (Turbo)!"
        } else {
            "Os motores de imagem estão temporariamente indisponíveis."
        }
    }
}
