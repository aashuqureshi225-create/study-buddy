package com.aashu.pocketagent

import android.app.ActivityManager
import android.content.ContentValues
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * JS bridge exposed as `window.NativeLLM`. Every async method takes a callbackId; results are pushed to
 * `window.NativeCb(callbackId, eventObject)`. Channel "__events" carries unsolicited events (unloaded, mic).
 */
class NativeLLM(private val act: MainActivity, private val web: WebView) {
    private val prefs = act.getSharedPreferences("pocketagent", 0)
    private val engine = LlamaEngine()
    private val store = ModelStore(act)
    private val downloader = Downloader(store.dir)
    private val io = Executors.newCachedThreadPool()
    private val cancelCloud = AtomicBoolean(false)

    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    private var recognizer: SpeechRecognizer? = null

    init {
        act.runOnUiThread {
            tts = TextToSpeech(act) { st -> ttsReady = st == TextToSpeech.SUCCESS }
        }
    }

    // ---------- plumbing ----------
    fun emit(cb: String, o: JSONObject) {
        val js = "window.NativeCb&&window.NativeCb(${JSONObject.quote(cb)},$o)"
        web.post { web.evaluateJavascript(js, null) }
    }
    private fun err(m: String) = JSONObject().put("type", "error").put("message", m)
    private fun ev(type: String) = JSONObject().put("type", type)
    private fun safe(cb: String, body: () -> Unit) = io.execute {
        try { body() } catch (t: Throwable) { emit(cb, err(t.message ?: t.javaClass.simpleName)) }
    }
    private fun cores() = Runtime.getRuntime().availableProcessors()
    private fun safeThreads() = (cores() / 2).coerceIn(2, 6)

    // ---------- device / models ----------
    @JavascriptInterface
    fun deviceInfo(): String {
        val am = act.getSystemService(ActivityManager::class.java)
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val cm = act.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val online = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        return JSONObject()
            .put("totalRamMb", mi.totalMem / 1048576).put("availRamMb", mi.availMem / 1048576)
            .put("cores", cores()).put("threads", safeThreads()).put("online", online)
            .put("freeDiskMb", store.dir.usableSpace / 1048576)
            .put("loaded", engine.loadedPath?.let { File(it).name } ?: JSONObject.NULL)
            .put("loadedCtx", engine.nCtx).toString()
    }

    @JavascriptInterface
    fun listModels(): String {
        val arr = JSONArray()
        for (f in store.list()) arr.put(JSONObject().put("name", f.name).put("path", f.path)
            .put("sizeMb", f.length() / 1048576).put("loaded", f.path == engine.loadedPath))
        store.dir.listFiles { x -> x.name.endsWith(".part") }?.forEach {
            arr.put(JSONObject().put("name", it.name.removeSuffix(".part")).put("partial", true).put("sizeMb", it.length() / 1048576))
        }
        return arr.toString()
    }

    @JavascriptInterface
    fun loadModel(path: String, ctx: Int, threads: Int, cb: String) = safe(cb) {
        val f = store.resolve(path) ?: error("Model file not found in app storage")
        val c = ctx.coerceIn(512, 4096)
        val t = threads.coerceIn(1, cores())
        val am = act.getSystemService(ActivityManager::class.java)
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        if (f.length() > mi.availMem * 0.9) error("Not enough free RAM for this model (${f.length() / 1048576} MB file, ${mi.availMem / 1048576} MB free). Close other apps or pick a smaller quant.")
        emit(cb, ev("loading"))
        engine.load(f.path, c, t) { ok, msg ->
            if (ok) emit(cb, ev("loaded").put("name", f.name).put("ctx", c).put("threads", t)) else emit(cb, err(msg))
        }
    }

    @JavascriptInterface fun unloadModel() { cancelCloud.set(true); engine.unload { emit("__events", ev("unloaded").put("reason", "manual")) } }
    @JavascriptInterface fun deleteModel(name: String): Boolean {
        if (File(name).name == engine.loadedPath?.let { File(it).name }) return false
        return store.delete(name)
    }
    @JavascriptInterface fun cancel() { cancelCloud.set(true); engine.cancel() }

    // ---------- generation (local llama.cpp or cloud) ----------
    @JavascriptInterface
    fun generateStream(prompt: String, cb: String) {
        cancelCloud.set(false)
        safe(cb) {
            val req = JSONObject(prompt)
            val msgs = req.getJSONArray("messages")
            val maxTok = req.optInt("max_tokens", 512).coerceIn(16, 4096)
            val temp = req.optDouble("temperature", 0.7)
            if (req.optString("mode") == "cloud") {
                val p = cloudProviders().firstOrNull { it.optString("id") == req.optString("provider") }
                    ?: error("Cloud provider not configured")
                CloudClient.stream(p.getString("base"), p.getString("key"), p.getString("model"), msgs, maxTok, temp, cancelCloud) {
                    emit(cb, ev("token").put("text", it))
                }
                emit(cb, ev("done").put("cancelled", cancelCloud.get()))
            } else {
                if (engine.loadedPath == null) error("No local model is loaded")
                engine.generate(msgs, maxTok, temp.toFloat(), { emit(cb, ev("token").put("text", it)) }) { n, e ->
                    emit(cb, if (e == null) ev("done").put("tokens", n) else err(e))
                }
            }
        }
    }

    // ---------- cloud providers (kept native so keys never sit in JS storage) ----------
    private fun cloudProviders(): List<JSONObject> {
        val a = JSONArray(prefs.getString("cloud", "[]"))
        return (0 until a.length()).map { a.getJSONObject(it) }
    }
    @JavascriptInterface
    fun getCloud(): String {
        val a = JSONArray()
        cloudProviders().forEach { a.put(JSONObject(it.toString()).put("key", "••••" + it.optString("key").takeLast(4))) }
        return a.toString()
    }
    @JavascriptInterface
    fun saveCloud(json: String): Boolean = try {
        val old = cloudProviders().associateBy { it.optString("id") }
        val incoming = JSONArray(json)
        val out = JSONArray()
        for (i in 0 until incoming.length()) {
            val p = incoming.getJSONObject(i)
            val key = p.optString("key")
            if (key.startsWith("••")) p.put("key", old[p.optString("id")]?.optString("key") ?: "")
            if (!p.optString("base").startsWith("https://") || p.optString("key").isEmpty() || p.optString("model").isEmpty()) continue
            out.put(p)
        }
        prefs.edit().putString("cloud", out.toString()).apply(); true
    } catch (_: Throwable) { false }

    // ---------- Hugging Face ----------
    @JavascriptInterface fun searchModels(q: String, cb: String) = safe(cb) { emit(cb, ev("result").put("data", HfClient.search(q))) }
    @JavascriptInterface fun repoFiles(repo: String, cb: String) = safe(cb) { emit(cb, ev("result").put("data", HfClient.files(repo))) }

    @JavascriptInterface
    fun downloadModel(repo: String, file: String, size: Long, cb: String) = safe(cb) {
        require(HfClient.isValidRepo(repo)) { "Invalid repo id" }
        downloader.start(cb, repo, file, size,
            { d, t -> emit(cb, ev("progress").put("done", d).put("total", t).put("pct", if (t > 0) (d * 100 / t).toInt() else -1)) },
            { f, e -> emit(cb, if (f != null) ev("done").put("name", f.name) else if (e == "cancelled") ev("cancelled") else err(e ?: "Download failed")) })
    }
    @JavascriptInterface fun cancelDownload(id: String) = downloader.cancel(id)

    // ---------- voice ----------
    @JavascriptInterface fun requestMic() { act.runOnUiThread { act.requestMic() } }

    @JavascriptInterface
    fun startListening(lang: String, cb: String) {
        act.runOnUiThread {
            if (!act.hasMic()) { emit(cb, err("perm")); act.requestMic(); return@runOnUiThread }
            if (!SpeechRecognizer.isRecognitionAvailable(act)) { emit(cb, err("unavailable")); return@runOnUiThread }
            recognizer?.destroy()
            val r = SpeechRecognizer.createSpeechRecognizer(act)
            recognizer = r
            var lastLevel = 0L
            r.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(p: Bundle?) { emit(cb, ev("ready")) }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(v: Float) { val n = System.currentTimeMillis(); if (n - lastLevel > 90) { lastLevel = n; emit(cb, ev("level").put("v", v.toDouble())) } }
                override fun onBufferReceived(b: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onError(code: Int) {
                    emit(cb, err(when (code) { SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "nomatch"; SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "perm"; else -> "error$code" }))
                }
                override fun onResults(b: Bundle?) { emit(cb, ev("final").put("text", b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: "")) }
                override fun onPartialResults(b: Bundle?) { emit(cb, ev("partial").put("text", b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: "")) }
                override fun onEvent(t: Int, p: Bundle?) {}
            })
            r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            })
        }
    }
    @JavascriptInterface fun stopListening() { act.runOnUiThread { recognizer?.cancel() } }

    @JavascriptInterface
    fun speak(text: String, lang: String, cb: String) {
        act.runOnUiThread {
            val t = tts
            if (t == null || !ttsReady) { emit(cb, ev("done")); return@runOnUiThread }
            t.language = Locale.forLanguageTag(lang)
            t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { emit(cb, ev("done")) }
                @Deprecated("Deprecated in Java") override fun onError(id: String?) { emit(cb, ev("done")) }
                override fun onStop(id: String?, interrupted: Boolean) { emit(cb, ev("done")) }
            })
            t.speak(text.take(3500), TextToSpeech.QUEUE_FLUSH, null, "u" + System.nanoTime())
        }
    }
    @JavascriptInterface fun stopSpeaking() { act.runOnUiThread { tts?.stop() } }

    // ---------- PPTX / XLSX export (saved to Downloads/PocketAgent) ----------
    @JavascriptInterface
    fun exportFile(kind: String, specJson: String, name: String, cb: String) = safe(cb) {
        val spec = JSONObject(specJson)
        val (bytes, mime, ext) = when (kind) {
            "xlsx" -> Triple(Office.xlsx(spec), "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "xlsx")
            "pptx" -> Triple(Office.pptx(spec), "application/vnd.openxmlformats-officedocument.presentationml.presentation", "pptx")
            else -> error("Unknown file type")
        }
        val safeName = name.replace(Regex("[^A-Za-z0-9 _.-]"), "_").take(60).ifBlank { "export" }.removeSuffix(".$ext") + ".$ext"
        val v = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, safeName)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/PocketAgent")
        }
        val uri = act.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: error("Could not create file in Downloads")
        act.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
        emit(cb, ev("saved").put("uri", uri.toString()).put("name", safeName).put("mime", mime))
    }

    @JavascriptInterface
    fun openFile(uri: String, mime: String) {
        act.runOnUiThread {
            try {
                act.startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(uri), mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Open with"))
            } catch (_: Throwable) {}
        }
    }

    // ---------- native HTTP for the WebView (no CORS, survives JS throttling) ----------
    private val httpConns = ConcurrentHashMap<String, HttpURLConnection>()

    @JavascriptInterface
    fun httpRequest(reqJson: String, cb: String) = safe(cb) {
        val r = JSONObject(reqJson)
        val url = r.getString("url")
        require(url.startsWith("https://")) { "Only https:// URLs are allowed" }
        val c = URL(url).openConnection() as HttpURLConnection
        httpConns[cb] = c
        try {
            c.requestMethod = r.optString("method", "GET").uppercase()
            c.connectTimeout = 20000
            c.readTimeout = 120000
            r.optJSONObject("headers")?.let { h -> h.keys().forEach { k -> c.setRequestProperty(k, h.optString(k)) } }
            val body = if (r.isNull("body")) null else r.getString("body")
            if (body != null && c.requestMethod != "GET") {
                c.doOutput = true
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = c.responseCode
            val stream = if (code >= 400) c.errorStream else c.inputStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            emit(cb, ev("done").put("status", code).put("body", text).put("ctype", c.contentType ?: "application/json"))
        } finally {
            httpConns.remove(cb)
            c.disconnect()
        }
    }

    @JavascriptInterface
    fun cancelHttp(id: String) { httpConns[id]?.disconnect() }

    @JavascriptInterface
    fun saveText(name: String, mime: String, text: String, cb: String) = safe(cb) {
        val safeName = name.replace(Regex("[^A-Za-z0-9 _.-]"), "_").take(80).ifBlank { "file.txt" }
        val v = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, safeName)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/PocketAgent")
        }
        val uri = act.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: error("Could not create file in Downloads")
        act.contentResolver.openOutputStream(uri)!!.use { it.write(text.toByteArray(Charsets.UTF_8)) }
        emit(cb, ev("saved").put("uri", uri.toString()).put("name", safeName).put("mime", mime))
    }

    // ---------- lifecycle ----------
    fun autoUnload(reason: String) {
        if (engine.loadedPath == null) return
        cancelCloud.set(true)
        engine.unload { emit("__events", ev("unloaded").put("reason", reason)) }
    }

    fun shutdown() {
        try { recognizer?.destroy(); tts?.shutdown() } catch (_: Throwable) {}
        engine.unload()
    }
}
