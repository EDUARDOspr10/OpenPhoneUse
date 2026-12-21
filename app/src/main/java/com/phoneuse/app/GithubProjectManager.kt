package com.phoneuse.app

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException

internal fun buildGithubAuthHeader(token: String): String {
    val cleanToken = token.trim()
    return when {
        cleanToken.startsWith("Bearer ", ignoreCase = true) ||
            cleanToken.startsWith("token ", ignoreCase = true) -> cleanToken
        cleanToken.startsWith("github_pat_") ||
            cleanToken.startsWith("gho_") ||
            cleanToken.startsWith("ghu_") ||
            cleanToken.startsWith("ghs_") ||
            cleanToken.startsWith("ghr_") -> "Bearer $cleanToken"
        else -> "token $cleanToken"
    }
}

class GithubProjectManager {

    fun createRepo(token: String, name: String, description: String, isPrivate: Boolean): String {
        val client = OkHttpClient()
        val json = JSONObject()
        json.put("name", name)
        json.put("description", description)
        json.put("private", isPrivate)
        json.put("auto_init", true)

        val body = json.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val request = Request.Builder()
            .url("https://api.github.com/user/repos")
            .header("Authorization", buildGithubAuthHeader(token))
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "OpenPhoneUse-Android")
            .post(body)
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Unexpected code $response")
            val responseBody = response.body?.string() ?: throw IOException("Empty response body from GitHub")
            val jsonResponse = JSONObject(responseBody)
            return jsonResponse.getString("full_name")
        }
    }
}
