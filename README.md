# Study Buddy (merged): Agent UI + on-device llama.cpp

One app: the Agent UI (Auto/Manual routing, cloud models, Live voice, PPT/Excel, call/SMS/WhatsApp cards)
running on the native engine (GGUF models on-device, Hugging Face downloader, native HTTP, native voice).

## 1. Add llama.cpp once (not bundled)
    git clone --depth 1 --branch b6000 https://github.com/ggml-org/llama.cpp app/src/main/cpp/llama.cpp
(The GitHub Actions workflow does this for you.)

## 2. Build
GitHub: push -> Actions -> "Build APK" -> download artifact `pocketagent-apk`.
Local: `gradle :app:assembleDebug` (SDK 34, NDK 26.1.10909125, CMake 3.22.1).

## Layout
    app/src/main/assets/www/index.html           Agent UI
    app/src/main/java/com/aashu/pocketagent/     MainActivity, NativeLLM (bridge), LlamaEngine/Bridge, Downloader,
                                                  HfClient, ModelStore, CloudClient, Office (PPTX/XLSX)
    app/src/main/cpp/                            CMakeLists.txt, llama_jni.cpp, llama.cpp/ (you clone)
