package com.aashu.pocketagent

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/** OpenAI-compatible streaming chat (OpenAI, Gemini /openai, NVIDIA, Groq, OpenRouter ...). Native HTTP => no CORS. */
object CloudClient {
    fun stream(
        base: String, key: String, model: String, messages: JSONArray,
        maxTokens: Int, temp: Double, cancel: AtomicBoolean, onToken: (String) -> Unit
    ) {
        require(base.startsWith("https://")) { "Cloud base URL must start with https://" }
        val c = URL(base.trimEnd('/') + "/chat/completions").openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.doOutput = true
            c.connectTimeout = 15000
            c.readTimeout = 90000
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("Authorization", "Bearer $key")
            val body = JSONObject().put("model", model).put("messages", messages)
                .put("stream", true).put("max_tokens", maxTokens).put("temperature", temp)
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            if (c.responseCode !in 200..299) {
                val err = c.errorStream?.bufferedReader()?.use { it.readText() }?.take(300) ?: ""
                throw IOException("HTTP ${c.responseCode} $err")
            }
            c.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                while (!cancel.get()) {
                    val line = r.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val d = line.substring(5).trim()
                    if (d == "[DONE]") break
                    val delta = JSONObject(d).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta") ?: continue
                    if (!delta.isNull("content")) {
                        val t = delta.optString("content")
                        if (t.isNotEmpty()) onToken(t)
                    }
                }
            }
        } finally { c.disconnect() }
    }
}
