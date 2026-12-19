// JNI bridge: com.aashu.pocketagent.LlamaBridge  <->  llama.cpp (C API, 2025 "vocab/memory" generation)
#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"

#define TAG "llama_jni"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

static llama_model*        g_model = nullptr;
static llama_context*      g_ctx   = nullptr;
static const llama_vocab*  g_vocab = nullptr;
static int                 g_nctx  = 0;
static std::string         g_err;
static std::mutex          g_mu;            // serialises load / unload / generate
static std::atomic<bool>   g_cancel{false}; // set from any thread, no lock needed

static void log_cb(ggml_log_level level, const char* text, void*) {
    if (level >= GGML_LOG_LEVEL_ERROR) LOGE("%s", text);
}

static std::string to_str(JNIEnv* env, jbyteArray a) {
    if (!a) return {};
    jsize n = env->GetArrayLength(a);
    std::string s(static_cast<size_t>(n), '\0');
    if (n > 0) env->GetByteArrayRegion(a, 0, n, reinterpret_cast<jbyte*>(&s[0]));
    return s;
}
static jbyteArray to_bytes(JNIEnv* env, const std::string& s) {
    jbyteArray a = env->NewByteArray(static_cast<jsize>(s.size()));
    if (!s.empty()) env->SetByteArrayRegion(a, 0, static_cast<jsize>(s.size()), reinterpret_cast<const jbyte*>(s.data()));
    return a;
}
static std::string jstr(JNIEnv* env, jstring js) {
    if (!js) return {};
    const char* c = env->GetStringUTFChars(js, nullptr);
    std::string s(c);
    env->ReleaseStringUTFChars(js, c);
    return s;
}

// Length of the longest prefix of s that does not end inside a UTF-8 multi-byte sequence.
static size_t utf8_complete_prefix(const std::string& s) {
    const size_t n = s.size();
    size_t i = n;
    int back = 0;
    while (i > 0 && back < 4) {
        unsigned char c = static_cast<unsigned char>(s[i - 1]);
        if ((c & 0xC0) == 0x80) { --i; ++back; continue; }          // continuation byte
        size_t need = c >= 0xF0 ? 4 : c >= 0xE0 ? 3 : c >= 0xC0 ? 2 : 1;
        return (n - (i - 1) < need) ? (i - 1) : n;                  // lead byte found
    }
    return n;
}

static void unload_locked() {
    if (g_ctx)   { llama_free(g_ctx);         g_ctx = nullptr; }
    if (g_model) { llama_model_free(g_model); g_model = nullptr; }
    g_vocab = nullptr;
    g_nctx = 0;
}

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_aashu_pocketagent_LlamaBridge_nativeLoad(JNIEnv* env, jobject, jstring jpath, jint nctx, jint threads) {
    std::lock_guard<std::mutex> lk(g_mu);
    unload_locked();
    g_err.clear();
    try {
        static bool inited = false;
        if (!inited) { llama_log_set(log_cb, nullptr); llama_backend_init(); inited = true; }

        llama_model_params mp = llama_model_default_params();
        mp.n_gpu_layers = 0;       // CPU only: portable across all arm64 phones
        mp.use_mmap = true;        // weights are paged from storage, lowers peak RAM
        mp.use_mlock = false;
        g_model = llama_model_load_from_file(jstr(env, jpath).c_str(), mp);
        if (!g_model) { g_err = "Could not load model (corrupt file, or architecture/quantization not supported by this llama.cpp build)."; return JNI_FALSE; }
        g_vocab = llama_model_get_vocab(g_model);

        llama_context_params cp = llama_context_default_params();
        cp.n_ctx = static_cast<uint32_t>(nctx);
        cp.n_batch = static_cast<uint32_t>(std::min<int>(nctx, 512));
        cp.n_ubatch = cp.n_batch;
        cp.n_threads = threads;
        cp.n_threads_batch = threads;
        g_ctx = llama_init_from_model(g_model, cp);
        if (!g_ctx) { unload_locked(); g_err = "Not enough memory to create the context. Lower the context size or pick a smaller model."; return JNI_FALSE; }
        g_nctx = static_cast<int>(llama_n_ctx(g_ctx));
        return JNI_TRUE;
    } catch (const std::exception& e) {
        unload_locked();
        g_err = std::string("Native error: ") + e.what();
        return JNI_FALSE;
    }
}

JNIEXPORT void JNICALL
Java_com_aashu_pocketagent_LlamaBridge_nativeCancel(JNIEnv*, jobject) { g_cancel = true; }

JNIEXPORT void JNICALL
Java_com_aashu_pocketagent_LlamaBridge_nativeUnload(JNIEnv*, jobject) {
    g_cancel = true;                       // let a running generation stop first
    std::lock_guard<std::mutex> lk(g_mu);
    unload_locked();
}

JNIEXPORT jboolean JNICALL
Java_com_aashu_pocketagent_LlamaBridge_nativeIsLoaded(JNIEnv*, jobject) { return g_ctx != nullptr; }

JNIEXPORT jstring JNICALL
Java_com_aashu_pocketagent_LlamaBridge_nativeLastError(JNIEnv* env, jobject) {
    std::lock_guard<std::mutex> lk(g_mu);
    return env->NewStringUTF(g_err.c_str());
}

// Applies the model's own chat template (falls back to ChatML). Text travels as UTF-8 byte arrays
// because JNI's NewStringUTF uses *modified* UTF-8 and would corrupt emoji.
JNIEXPORT jbyteArray JNICALL
Java_com_aashu_pocketagent_LlamaBridge_nativeFormatChat(JNIEnv* env, jobject, jobjectArray roles, jobjectArray contents) {
    std::lock_guard<std::mutex> lk(g_mu);
    if (!g_model) return to_bytes(env, "");
    const jsize n = env->GetArrayLength(roles);
    std::vector<std::string> r(n), c(n);
    for (jsize i = 0; i < n; ++i) {
        jstring jr = static_cast<jstring>(env->GetObjectArrayElement(roles, i));
        r[i] = jstr(env, jr);
        env->DeleteLocalRef(jr);
        jbyteArray jc = static_cast<jbyteArray>(env->GetObjectArrayElement(contents, i));
        c[i] = to_str(env, jc);
        env->DeleteLocalRef(jc);
    }
    std::vector<llama_chat_message> msgs(n);
    for (jsize i = 0; i < n; ++i) msgs[i] = { r[i].c_str(), c[i].c_str() };

    const char* tmpl = llama_model_chat_template(g_model, nullptr);
    std::vector<char> buf(16384);
    auto apply = [&](const char* t) {
        int len = llama_chat_apply_template(t, msgs.data(), msgs.size(), true, buf.data(), static_cast<int32_t>(buf.size()));
        if (len > static_cast<int>(buf.size())) {
            buf.resize(static_cast<size_t>(len) + 1);
            len = llama_chat_apply_template(t, msgs.data(), msgs.size(), true, buf.data(), static_cast<int32_t>(buf.size()));
        }
        return len;
    };
    int len = apply(tmpl ? tmpl : "chatml");
    if (len < 0) len = apply("chatml");
    if (len < 0) return to_bytes(env, "");
    return to_bytes(env, std::string(buf.data(), static_cast<size_t>(len)));
}

// Returns number of generated tokens, or -1 error, -2 prompt too long, -3 no model.
JNIEXPORT jint JNICALL
Java_com_aashu_pocketagent_LlamaBridge_nativeGenerate(JNIEnv* env, jobject, jbyteArray jprompt, jint maxTokens, jfloat temp, jobject cb) {
    std::lock_guard<std::mutex> lk(g_mu);
    if (!g_ctx || !g_model) return -3;
    g_cancel = false;
    g_err.clear();

    jclass cls = env->GetObjectClass(cb);
    jmethodID onToken = env->GetMethodID(cls, "onToken", "([B)Z");
    if (!onToken) { g_err = "Callback method missing"; return -1; }

    const std::string prompt = to_str(env, jprompt);
    if (prompt.empty()) { g_err = "Empty prompt (chat template failed)"; return -1; }

    llama_memory_clear(llama_get_memory(g_ctx), true);   // each request re-evaluates the full chat

    // Template text already carries its special tokens -> add_special=false, parse_special=true.
    int n = -llama_tokenize(g_vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()), nullptr, 0, false, true);
    if (n <= 0) { g_err = "Tokenization failed"; return -1; }
    std::vector<llama_token> toks(static_cast<size_t>(n));
    if (llama_tokenize(g_vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()), toks.data(), n, false, true) < 0) {
        g_err = "Tokenization failed"; return -1;
    }
    if (n + 8 >= g_nctx) return -2;
    const int budget = std::min<int>(maxTokens, g_nctx - n - 1);

    // Prompt in n_batch-sized chunks.
    const int nb = static_cast<int>(llama_n_batch(g_ctx));
    for (int i = 0; i < n; i += nb) {
        if (g_cancel) return 0;
        const int cnt = std::min(nb, n - i);
        llama_batch b = llama_batch_get_one(toks.data() + i, cnt);
        if (llama_decode(g_ctx, b) != 0) { g_err = "Decode failed while reading the prompt"; return -1; }
    }

    llama_sampler* smpl = llama_sampler_chain_init(llama_sampler_chain_default_params());
    llama_sampler_chain_add(smpl, llama_sampler_init_penalties(64, 1.1f, 0.0f, 0.0f));
    llama_sampler_chain_add(smpl, llama_sampler_init_top_k(40));
    llama_sampler_chain_add(smpl, llama_sampler_init_top_p(0.95f, 1));
    llama_sampler_chain_add(smpl, llama_sampler_init_temp(temp > 0.f ? temp : 0.7f));
    llama_sampler_chain_add(smpl, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    std::string pending;
    int produced = 0, rc = 0;
    auto emit = [&](const std::string& s) -> bool {
        jbyteArray arr = to_bytes(env, s);
        jboolean cont = env->CallBooleanMethod(cb, onToken, arr);
        env->DeleteLocalRef(arr);
        if (env->ExceptionCheck()) { env->ExceptionClear(); return false; }
        return cont == JNI_TRUE;
    };

    while (produced < budget && !g_cancel) {
        llama_token tok = llama_sampler_sample(smpl, g_ctx, -1);
        if (llama_vocab_is_eog(g_vocab, tok)) break;

        char piece[256];
        int pl = llama_token_to_piece(g_vocab, tok, piece, sizeof(piece), 0, true);
        if (pl > 0) pending.append(piece, static_cast<size_t>(pl));
        ++produced;

        size_t ok = utf8_complete_prefix(pending);
        if (ok > 0) {
            if (!emit(pending.substr(0, ok))) break;
            pending.erase(0, ok);
        }
        llama_batch b = llama_batch_get_one(&tok, 1);
        if (llama_decode(g_ctx, b) != 0) { g_err = "Decode failed during generation"; rc = -1; break; }
    }
    llama_sampler_free(smpl);
    return rc < 0 ? rc : produced;
}

} // extern "C"
