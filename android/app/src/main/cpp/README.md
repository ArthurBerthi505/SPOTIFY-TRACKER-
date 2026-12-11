# Código nativo (modelo de IA dentro do celular)

| Arquivo | O que é |
|---|---|
| `CMakeLists.txt` | Configura o llama.cpp (só CPU, só o núcleo, sem rede) e a biblioteca `tracker_llm`. |
| `tracker_llm.cpp` | Ponte JNI. Carrega um modelo GGUF, lê o prompt, gera texto e obedece a uma gramática (JSON válido). Cancela a qualquer momento. |
| `llama.cpp/` | **Cópia reduzida** do [llama.cpp](https://github.com/ggml-org/llama.cpp), licença MIT (arquivo `llama.cpp/LICENSE`). |

## A cópia do llama.cpp

- **Versão:** tag `b13151` (commit `f7c9e79`, 2026-12-10), baixada de `https://github.com/ggml-org/llama.cpp` com `git clone --depth 1`.
- **O que ficou:** `CMakeLists.txt`, `LICENSE`, `cmake/`, `include/`, `src/`, `vendor/` (sem `cpp-httplib`) e `ggml/` com o backend de CPU.
- **O que saiu** (o app não usa): `common/`, `tools/`, `tests/`, `examples/`, `docs/`, `models/`, `scripts/`, os backends de GPU e de outras plataformas do `ggml/src` (CUDA, Metal, Vulkan, SYCL, OpenCL, CANN, HIP, MUSA, BLAS, RPC, WebGPU, Hexagon etc.). Nenhum arquivo mantido foi editado.
- **Sem downloads durante o build:** o llama.cpp só baixa coisas pelo CMake em opções que estão desligadas aqui (`LLAMA_LLGUIDANCE`, `GGML_CPU_KLEIDIAI`, testes).
- **Para atualizar:** baixe a nova versão, copie as mesmas pastas por cima, compile e rode os testes (`ModelOnDeviceTest` precisa do modelo no aparelho). A API do llama.cpp muda bastante entre versões; `tracker_llm.cpp` usa só funções públicas de `include/llama.h`.

## Por que só `dotprod`

O ggml é compilado com `-march=armv8.2-a+dotprod+fp16`. Quase todo arm64 de 2018 em diante tem isso. `cpu_supported()` em `tracker_llm.cpp` confere em tempo de execução e recusa os que não têm, com uma mensagem clara, em vez de o app fechar com `SIGILL`.
