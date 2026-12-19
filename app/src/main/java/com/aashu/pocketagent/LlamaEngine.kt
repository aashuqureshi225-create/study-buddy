package com.aashu.pocketagent

import org.json.JSONArray
import java.util.concurrent.Executors

/** Single worker thread owns all heavy native calls. cancel()/unload() may be called from any thread. */
class LlamaEngine {
    private val exec = Executors.newSingleThreadExecutor { r -> Thread(null, r, "llama-worker", 8L * 1024 * 1024) }

    @Volatile var loadedPath: String? = null; private set
    @Volatile var nCtx: Int = 0; private set
    @Volatile var busy: Boolean = false; private set

    fun load(path: String, ctx: Int, threads: Int, done: (Boolean, String) -> Unit) {
        exec.execute {
            val ok = try { LlamaBridge.nativeLoad(path, ctx, threads) } catch (t: Throwable) { false }
            if (ok) { loadedPath = path; nCtx = ctx } else { loadedPath = null; nCtx = 0 }
            done(ok, if (ok) "" else LlamaBridge.nativeLastError().ifEmpty { "Model load failed" })
        }
    }

    fun unload(done: () -> Unit = {}) {
        LlamaBridge.nativeCancel()
        exec.execute {
            try { LlamaBridge.nativeUnload() } catch (_: Throwable) {}
            loadedPath = null; nCtx = 0
            done()
        }
    }

    fun cancel() = LlamaBridge.nativeCancel()

    /** [done] gets (generatedTokens, errorOrNull). Oldest non-system turns are dropped if the chat outgrows the context. */
    fun generate(messages: JSONArray, maxTokens: Int, temp: Float, onToken: (String) -> Unit, done: (Int, String?) -> Unit) {
        exec.execute {
            busy = true
            try {
                val list = (0 until messages.length()).map { messages.getJSONObject(it) }.toMutableList()
                var rc: Int
                while (true) {
                    val roles = Array(list.size) { list[it].getString("role") }
                    val contents = Array(list.size) { list[it].getString("content").toByteArray(Charsets.UTF_8) }
                    val prompt = LlamaBridge.nativeFormatChat(roles, contents)
                    rc = LlamaBridge.nativeGenerate(prompt, maxTokens, temp) { b -> onToken(String(b, Charsets.UTF_8)); true }
                    if (rc == -2 && list.size > 2) {
                        val i = list.indexOfFirst { it.getString("role") != "system" }
                        if (i >= 0 && i < list.size - 1) {
                            list.removeAt(i)
                            if (i < list.size - 1) list.removeAt(i)   // keep user/assistant alternation intact
                            continue
                        }
                    }
                    break
                }
                if (rc >= 0) done(rc, null)
                else done(rc, when (rc) {
                    -2 -> "The message is longer than the context window. Use a bigger context or start a new chat."
                    -3 -> "No model is loaded."
                    else -> LlamaBridge.nativeLastError().ifEmpty { "Generation failed" }
                })
            } catch (t: Throwable) {
                done(-1, t.message ?: "Generation error")
            } finally { busy = false }
        }
    }
}
