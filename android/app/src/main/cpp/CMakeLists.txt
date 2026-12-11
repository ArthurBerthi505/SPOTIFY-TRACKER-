cmake_minimum_required(VERSION 3.22.1)
project("tracker_llm" LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# O llama.cpp é compilado aqui dentro, só para CPU e só o núcleo (a pasta llama.cpp/ é uma cópia reduzida; veja README.md).
# Nada disto baixa coisas da internet: sem common/, sem ferramentas, sem testes, sem KleidiAI, sem OpenSSL.
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL OFF CACHE BOOL "" FORCE)
set(LLAMA_LLGUIDANCE OFF CACHE BOOL "" FORCE)

# CPU arm64 com instruções de produto escalar (dotprod) e meia precisão. O código nativo confere em tempo de execução
# (tracker_llm.cpp, cpu_supported) e recusa, com mensagem clara, aparelhos que não as têm.
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
set(GGML_CPU_KLEIDIAI OFF CACHE BOOL "" FORCE)
set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod+fp16" CACHE STRING "" FORCE)

add_subdirectory(llama.cpp llama-build)

add_library(tracker_llm SHARED tracker_llm.cpp)
target_link_libraries(tracker_llm PRIVATE llama android log)
# Menos símbolos exportados e código morto removido: o .so fica menor.
target_compile_options(tracker_llm PRIVATE -fvisibility=hidden -ffunction-sections -fdata-sections)
target_link_options(tracker_llm PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)
