cmake_minimum_required(VERSION 3.22.1)
project(llama_jni LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

if(NOT EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp/CMakeLists.txt")
    message(FATAL_ERROR
        "llama.cpp sources are missing. From the project root run:\n"
        "  git clone --depth 1 --branch b6000 https://github.com/ggml-org/llama.cpp app/src/main/cpp/llama.cpp")
endif()

# Static llama/ggml are linked into one libllama_jni.so (nothing else to package or strip).
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
add_subdirectory(llama.cpp ${CMAKE_CURRENT_BINARY_DIR}/llama.cpp-build)

add_library(llama_jni SHARED llama_jni.cpp)
target_include_directories(llama_jni PRIVATE llama.cpp/include llama.cpp/ggml/include)
target_link_libraries(llama_jni PRIVATE llama android log)
