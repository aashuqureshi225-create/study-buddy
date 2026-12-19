package com.aashu.pocketagent

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

object HfClient {
    private val repoRe = Regex("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")
    private val splitRe = Regex("-\\d{5}-of-\\d{5}")

    fun search(q: String): JSONArray {
        val url = "https://huggingface.co/api/models?search=${URLEncoder.encode(q, "UTF-8")}&filter=gguf&sort=downloads&direction=-1&limit=25"
        val src = JSONArray(get(url))
        val out = JSONArray()
        for (i in 0 until src.length()) {
            val m = src.getJSONObject(i)
            out.put(JSONObject().put("id", m.optString("id")).put("downloads", m.optLong("downloads")).put("likes", m.optLong("likes")))
        }
        return out
    }

    /** .gguf files of a repo with real sizes (LFS size when present). Split shards and mmproj files are skipped. */
    fun files(repo: String): JSONArray {
        require(repoRe.matches(repo)) { "Invalid repo id" }
        val src = JSONArray(get("https://huggingface.co/api/models/$repo/tree/main?recursive=true"))
        val out = JSONArray()
        for (i in 0 until src.length()) {
            val f = src.getJSONObject(i)
            val path = f.optString("path")
            if (f.optString("type") != "file" || !path.endsWith(".gguf")) continue
            if (path.contains("mmproj", true) || splitRe.containsMatchIn(path)) continue
            val size = f.optJSONObject("lfs")?.optLong("size", 0L)?.takeIf { it > 0 } ?: f.optLong("size")
            out.put(JSONObject().put("name", path).put("size", size))
        }
        return out
    }

    fun isValidRepo(repo: String) = repoRe.matches(repo)

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 20000
        c.setRequestProperty("User-Agent", "PocketAgent/1.0")
        if (c.responseCode != 200) throw IOException("Hugging Face returned HTTP ${c.responseCode}")
        return c.inputStream.bufferedReader().use { it.readText() }
    }
}
