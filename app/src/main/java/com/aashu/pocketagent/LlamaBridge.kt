package com.aashu.pocketagent

/** Called from C++ for every chunk of generated text (always complete UTF-8). Return value is ignored by cancel logic. */
fun interface TokenCallback {
    fun onToken(bytes: ByteArray): Boolean
}

/** Thin JNI surface of libllama_jni.so. Text crosses the boundary as UTF-8 byte arrays. */
object LlamaBridge {
    init { System.loadLibrary("llama_jni") }

    external fun nativeLoad(path: String, nCtx: Int, threads: Int): Boolean
    external fun nativeUnload()
    external fun nativeIsLoaded(): Boolean
    external fun nativeLastError(): String
    external fun nativeCancel()
    external fun nativeFormatChat(roles: Array<String>, contents: Array<ByteArray>): ByteArray
    external fun nativeGenerate(prompt: ByteArray, maxTokens: Int, temperature: Float, cb: TokenCallback): Int
}
