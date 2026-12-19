package com.aashu.pocketagent

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Resumable (.part + HTTP Range) downloader with progress, cancel, size and GGUF-magic verification. */
class Downloader(private val dir: File) {
    private val jobs = ConcurrentHashMap<String, AtomicBoolean>()

    fun cancel(id: String) { jobs[id]?.set(true) }

    fun start(
        id: String, repo: String, file: String, expectedSize: Long,
        onProgress: (done: Long, total: Long) -> Unit,
        onDone: (File?, String?) -> Unit
    ) {
        val cancel = AtomicBoolean(false)
        jobs[id] = cancel
        Thread {
            try {
                val name = file.substringAfterLast('/')
                require(name.endsWith(".gguf")) { "Only .gguf files are supported" }
                val out = File(dir, name)
                val part = File(dir, "$name.part")
                if (out.exists() && (expectedSize <= 0 || out.length() == expectedSize)) { onDone(out, null); return@Thread }

                val encPath = file.split('/').joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
                val url = "https://huggingface.co/$repo/resolve/main/$encPath?download=true"

                var offset = part.length()
                var conn = open(url, offset)
                var code = conn.responseCode
                if (code == 416) {                           // part file is bigger than / equal to the remote file
                    conn.disconnect(); part.delete(); offset = 0
                    conn = open(url, 0); code = conn.responseCode
                }
                if (code == 200 && offset > 0) { part.delete(); offset = 0 }   // server ignored Range -> restart
                if (code != 200 && code != 206) throw IOException("Server returned HTTP $code")

                val total = when {
                    code == 206 -> conn.getHeaderField("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: (offset + conn.contentLengthLong)
                    else -> conn.contentLengthLong
                }
                val want = if (expectedSize > 0) expectedSize else total
                if (want > 0 && dir.usableSpace < (want - offset) + 200L * 1024 * 1024)
                    throw IOException("Not enough free storage (need ${(want - offset) / 1048576 + 200} MB)")

                var done = offset
                var last = 0L
                conn.inputStream.use { input ->
                    FileOutputStream(part, offset > 0).use { fos ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            if (cancel.get()) { onDone(null, "cancelled"); return@Thread }   // keep .part for resume
                            val n = input.read(buf)
                            if (n < 0) break
                            fos.write(buf, 0, n)
                            done += n
                            val now = System.currentTimeMillis()
                            if (now - last > 400) { last = now; onProgress(done, want) }
                        }
                    }
                }
                onProgress(done, want)
                if (want > 0 && part.length() != want) throw IOException("Size mismatch: got ${part.length()} bytes, expected $want. Tap download again to resume.")
                part.inputStream().use { s ->
                    val magic = ByteArray(4); s.read(magic)
                    if (String(magic, Charsets.US_ASCII) != "GGUF") { part.delete(); throw IOException("Downloaded file is not a valid GGUF") }
                }
                if (out.exists()) out.delete()
                if (!part.renameTo(out)) throw IOException("Could not finalize file")
                onDone(out, null)
            } catch (t: Throwable) {
                onDone(null, t.message ?: "Download failed")
            } finally { jobs.remove(id) }
        }.start()
    }

    /** Follows redirects by hand so the Range header survives the hop to the CDN. */
    private fun open(start: String, offset: Long): HttpURLConnection {
        var u = start
        for (i in 0 until 6) {
            val c = URL(u).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 15000
            c.readTimeout = 30000
            c.setRequestProperty("User-Agent", "PocketAgent/1.0")
            c.setRequestProperty("Accept-Encoding", "identity")
            if (offset > 0) c.setRequestProperty("Range", "bytes=$offset-")
            val code = c.responseCode
            if (code in 301..308 && code != 304) {
                val loc = c.getHeaderField("Location") ?: throw IOException("Bad redirect")
                u = URL(URL(u), loc).toString()
                c.disconnect()
                continue
            }
            return c
        }
        throw IOException("Too many redirects")
    }
}
