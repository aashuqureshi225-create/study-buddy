package com.aashu.pocketagent

import android.content.Context
import java.io.File

/** App-private model folder: /data/data/<pkg>/files/models */
class ModelStore(ctx: Context) {
    val dir: File = File(ctx.filesDir, "models").apply { mkdirs() }

    fun list(): List<File> =
        dir.listFiles { f -> f.isFile && f.name.endsWith(".gguf") }?.sortedBy { it.name } ?: emptyList()

    /** Only files that live directly inside [dir] are accepted (blocks path tricks from the WebView). */
    fun resolve(path: String): File? {
        val f = File(path).canonicalFile
        return if (f.parentFile == dir.canonicalFile && f.isFile && f.name.endsWith(".gguf")) f else null
    }

    fun delete(name: String): Boolean {
        val f = File(dir, File(name).name)
        File(dir, f.name + ".part").delete()
        return f.exists() && resolve(f.path)?.delete() == true
    }
}
