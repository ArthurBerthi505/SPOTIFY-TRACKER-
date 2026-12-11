// Ponte JNI entre o app e o llama.cpp: carrega um modelo GGUF e gera texto no próprio aparelho, sem rede.
//
// Regras desta camada:
//  - Texto entra e sai como bytes UTF-8 (jbyteArray), nunca como jstring: o JNI usa "UTF-8 modificado" e quebra com
//    emojis, que existem em nomes de músicas.
//  - Nada do que o usuário escreve nem do que o modelo responde vai para o log (só números e erros).
//  - Uma geração por vez por modelo; cancelamento a qualquer momento (nativeCancel), inclusive no meio de uma conta.
//  - Exceções de C++ nunca atravessam o JNI: viram códigos de status que o Kotlin traduz (NativeLlama.kt).

#include <jni.h>
#include <android/log.h>
#include <sys/auxv.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"

#define TAG "TrackerLlm"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

// Códigos devolvidos ao Kotlin. Mantenha igual a NativeLlama.kt.
constexpr jlong ST_STOP = 0;             // o modelo terminou (ou a gramática fechou)
constexpr jlong ST_MAX_TOKENS = 1;       // parou no limite de tokens: a resposta pode estar cortada
constexpr jlong ST_CANCELLED = 2;
constexpr jlong ST_ERR_TOKENIZE = -10;
constexpr jlong ST_ERR_CONTEXT = -11;    // sem memória para o contexto
constexpr jlong ST_ERR_DECODE = -12;
constexpr jlong ST_ERR_PROMPT_LONG = -13;
constexpr jlong ST_ERR_GRAMMAR = -14;
constexpr jlong ST_ERR_BUSY = -15;
// nativeLoad devolve o ponteiro do motor ou um destes códigos. ATENÇÃO: no Android os ponteiros do heap vêm "etiquetados"
// (0xb4...) e, vistos como jlong, são NEGATIVOS. Por isso o Kotlin trata como erro só a faixa -99..0, nunca "< 0".
constexpr jlong LOAD_ERR_CPU = -1;       // aparelho sem as instruções exigidas
constexpr jlong LOAD_ERR_FILE = -2;      // arquivo ilegível, corrompido ou formato não suportado

// Teto do contexto (prompt + resposta). Cada token de contexto custa ~144 KB de memória no Qwen3-4B, então 8192 = ~1,2 GB.
// O contexto de cada pedido tem só o tamanho de que ele precisa.
constexpr int CTX_CAP = 8192;
constexpr int BATCH_SIZE = 512;

struct Engine {
    llama_model * model = nullptr;
    const llama_vocab * vocab = nullptr;
    std::atomic<bool> cancel{false};
    std::mutex run;  // uma geração por vez
};

std::once_flag g_backend_once;

void log_callback(ggml_log_level level, const char * text, void * /*user*/) {
    int prio;
    switch (level) {
        case GGML_LOG_LEVEL_ERROR: prio = ANDROID_LOG_ERROR; break;
        case GGML_LOG_LEVEL_WARN:  prio = ANDROID_LOG_WARN; break;
        case GGML_LOG_LEVEL_DEBUG: return;
        default:                   prio = ANDROID_LOG_INFO; break;
    }
    __android_log_write(prio, TAG, text);
}

// O ggml foi compilado com dotprod e meia precisão (CMakeLists.txt). Sem elas, o aparelho morreria com SIGILL.
bool cpu_supported() {
#if defined(__aarch64__)
    // Os valores vêm do kernel (asm/hwcap.h); estes só entram se o cabeçalho do NDK não os trouxer.
#ifndef HWCAP_ASIMDHP
#define HWCAP_ASIMDHP (1 << 10)
#endif
#ifndef HWCAP_ASIMDDP
#define HWCAP_ASIMDDP (1 << 20)
#endif
    const unsigned long hw = getauxval(AT_HWCAP);
    return (hw & HWCAP_ASIMDHP) != 0 && (hw & HWCAP_ASIMDDP) != 0;
#else
    return true;
#endif
}

std::string to_string(JNIEnv * env, jbyteArray arr) {
    if (arr == nullptr) return {};
    const jsize n = env->GetArrayLength(arr);
    std::string s(static_cast<size_t>(n), '\0');
    if (n > 0) env->GetByteArrayRegion(arr, 0, n, reinterpret_cast<jbyte *>(&s[0]));
    return s;
}

jbyteArray to_bytes(JNIEnv * env, const std::string & s) {
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(s.size()));
    if (arr != nullptr && !s.empty()) {
        env->SetByteArrayRegion(arr, 0, static_cast<jsize>(s.size()), reinterpret_cast<const jbyte *>(s.data()));
    }
    return arr;
}

struct CtxDel { void operator()(llama_context * c) const { if (c) llama_free(c); } };
struct BatchDel { void operator()(llama_batch_ext * b) const { if (b) llama_batch_ext_free(b); } };
struct SamplerDel { void operator()(llama_sampler * s) const { if (s) llama_sampler_free(s); } };
using CtxPtr = std::unique_ptr<llama_context, CtxDel>;
using BatchPtr = std::unique_ptr<llama_batch_ext, BatchDel>;
using SamplerPtr = std::unique_ptr<llama_sampler, SamplerDel>;

// Processa um trecho de tokens [first, first+n) das posições do contexto. Só o último pode pedir logits.
// Devolve 0 se deu certo, 2 se foi cancelado, outro valor se falhou.
int process_tokens(llama_context * ctx, llama_batch_ext * batch, const llama_token * toks, int n, int first_pos, bool logits_on_last) {
    llama_batch_ext_clear(batch);
    for (int i = 0; i < n; i++) {
        const int32_t idx = llama_batch_ext_add_token(batch, 0, toks[i]);
        if (idx < 0) return -100;
        const llama_pos pos = first_pos + i;
        if (!llama_batch_ext_set_pos(batch, idx, &pos)) return -101;
        if (logits_on_last && i == n - 1) {
            if (!llama_batch_ext_set_output_logits(batch, idx, true)) return -102;
        }
    }
    return llama_process(ctx, LLAMA_PROCESS_TYPE_DECODE, batch);
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_app_tracker_llm_NativeLlama_nativeLoad(JNIEnv * env, jobject /*thiz*/, jbyteArray jpath, jboolean repack) {
    try {
        if (!cpu_supported()) return LOAD_ERR_CPU;
        std::call_once(g_backend_once, [] {
            llama_log_set(log_callback, nullptr);
            llama_backend_init();
        });
        const std::string path = to_string(env, jpath);
        llama_model_params mp = llama_model_default_params();
        mp.n_gpu_layers = 0;
        // mmap: os pesos são lidos do arquivo sob demanda e o Android pode devolver essas páginas se faltar memória.
        mp.load_mode = LLAMA_LOAD_MODE_MMAP;
        // "repack" reorganiza os pesos na memória para contas mais rápidas, mas guarda uma cópia (~2,3 GB no Qwen3-4B)
        // fora do arquivo, memória que o Android não consegue devolver. Sem ele, os pesos ficam só no mapeamento do arquivo.
        mp.use_extra_bufts = repack == JNI_TRUE;
        llama_model * model = llama_model_load_from_file(path.c_str(), mp);
        if (model == nullptr) return LOAD_ERR_FILE;
        auto * e = new Engine();
        e->model = model;
        e->vocab = llama_model_get_vocab(model);
        return reinterpret_cast<jlong>(e);
    } catch (const std::exception & ex) {
        LOGE("nativeLoad: %s", ex.what());
        return LOAD_ERR_FILE;
    } catch (...) {
        return LOAD_ERR_FILE;
    }
}

JNIEXPORT void JNICALL
Java_app_tracker_llm_NativeLlama_nativeCancel(JNIEnv * /*env*/, jobject /*thiz*/, jlong handle) {
    auto * e = reinterpret_cast<Engine *>(handle);
    if (e != nullptr) e->cancel.store(true);
}

JNIEXPORT void JNICALL
Java_app_tracker_llm_NativeLlama_nativeFree(JNIEnv * /*env*/, jobject /*thiz*/, jlong handle) {
    auto * e = reinterpret_cast<Engine *>(handle);
    if (e == nullptr) return;
    e->cancel.store(true);
    {
        std::lock_guard<std::mutex> wait_for_running_generation(e->run);
        if (e->model != nullptr) llama_model_free(e->model);
        e->model = nullptr;
    }
    delete e;
}

// "descrição do modelo\ntamanho em bytes\nnúmero de parâmetros\ncontexto de treino"
JNIEXPORT jbyteArray JNICALL
Java_app_tracker_llm_NativeLlama_nativeDescribe(JNIEnv * env, jobject /*thiz*/, jlong handle) {
    auto * e = reinterpret_cast<Engine *>(handle);
    if (e == nullptr || e->model == nullptr) return to_bytes(env, "");
    char desc[256] = {0};
    llama_model_desc(e->model, desc, sizeof(desc));
    std::string s = std::string(desc) + "\n" + std::to_string(llama_model_size(e->model)) + "\n" +
                    std::to_string(llama_model_n_params(e->model)) + "\n" + std::to_string(llama_model_n_ctx_train(e->model));
    return to_bytes(env, s);
}

JNIEXPORT jbyteArray JNICALL
Java_app_tracker_llm_NativeLlama_nativeSystemInfo(JNIEnv * env, jobject /*thiz*/) {
    std::call_once(g_backend_once, [] {
        llama_log_set(log_callback, nullptr);
        llama_backend_init();
    });
    return to_bytes(env, llama_print_system_info());
}

// stats (5 posições): [0] status, [1] tokens do prompt, [2] tokens gerados, [3] µs do prompt, [4] µs da geração.
// Devolve o texto gerado quando status é 0 ou 1; null em cancelamento ou erro.
JNIEXPORT jbyteArray JNICALL
Java_app_tracker_llm_NativeLlama_nativeComplete(JNIEnv * env, jobject /*thiz*/, jlong handle, jbyteArray jprompt, jbyteArray jgrammar,
                                                jint max_new, jint n_threads, jint seed, jfloat temp, jint top_k, jfloat top_p,
                                                jlongArray jstats) {
    jlong stats[5] = {0, 0, 0, 0, 0};
    auto finish = [&](jlong status, const std::string & text) -> jbyteArray {
        stats[0] = status;
        if (jstats != nullptr) env->SetLongArrayRegion(jstats, 0, 5, stats);
        return status >= ST_STOP && status != ST_CANCELLED ? to_bytes(env, text) : nullptr;
    };

    try {
        auto * e = reinterpret_cast<Engine *>(handle);
        if (e == nullptr || e->model == nullptr) return finish(ST_ERR_DECODE, "");
        std::unique_lock<std::mutex> lock(e->run, std::try_to_lock);
        if (!lock.owns_lock()) return finish(ST_ERR_BUSY, "");
        e->cancel.store(false);

        const std::string prompt = to_string(env, jprompt);
        const std::string grammar = to_string(env, jgrammar);

        // 1) Tokenizar (os marcadores especiais do ChatML, como <|im_start|>, precisam ser reconhecidos).
        const int32_t need = -llama_tokenize(e->vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()), nullptr, 0, true, true);
        if (need <= 0) return finish(ST_ERR_TOKENIZE, "");
        std::vector<llama_token> tokens(static_cast<size_t>(need));
        if (llama_tokenize(e->vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()), tokens.data(), need, true, true) < 0) {
            return finish(ST_ERR_TOKENIZE, "");
        }
        const int n_prompt = need;
        stats[1] = n_prompt;

        // 2) Dimensionar o contexto para este pedido: prompt + o que se pode gerar + folga. Menos memória de KV cache.
        const int n_train = llama_model_n_ctx_train(e->model);
        const int ctx_limit = n_train > 0 ? std::min(CTX_CAP, n_train) : CTX_CAP;
        constexpr int HEADROOM = 16;
        if (n_prompt + 64 + HEADROOM > ctx_limit) return finish(ST_ERR_PROMPT_LONG, "");
        const int n_new_cap = std::max(16, std::min<int>(max_new, ctx_limit - n_prompt - HEADROOM));
        int n_ctx = ((n_prompt + n_new_cap + HEADROOM) + 255) / 256 * 256;
        n_ctx = std::min(n_ctx, ctx_limit);

        llama_context_params cp = llama_context_default_params();
        cp.n_ctx = static_cast<uint32_t>(n_ctx);
        cp.n_batch = static_cast<uint32_t>(std::min(BATCH_SIZE, n_ctx));
        cp.n_ubatch = cp.n_batch;
        cp.n_threads = std::max(1, static_cast<int>(n_threads));
        cp.n_threads_batch = cp.n_threads;
        cp.no_perf = true;
        cp.abort_callback = [](void * data) -> bool { return static_cast<std::atomic<bool> *>(data)->load(); };
        cp.abort_callback_data = &e->cancel;
        CtxPtr ctx(llama_init_from_model(e->model, cp));
        if (!ctx) return finish(ST_ERR_CONTEXT, "");
        BatchPtr batch(llama_batch_ext_init(ctx.get()));
        if (!batch) return finish(ST_ERR_CONTEXT, "");

        // 3) Amostragem. A gramática (se houver) garante JSON válido; o resto é top-k / top-p / temperatura.
        SamplerPtr grammar_smpl;
        if (!grammar.empty()) {
            grammar_smpl.reset(llama_sampler_init_grammar(e->vocab, grammar.c_str(), "root"));
            if (!grammar_smpl) return finish(ST_ERR_GRAMMAR, "");
        }
        llama_sampler_chain_params sp = llama_sampler_chain_default_params();
        sp.no_perf = true;
        SamplerPtr chain(llama_sampler_chain_init(sp));
        if (top_k > 0) llama_sampler_chain_add(chain.get(), llama_sampler_init_top_k(top_k));
        if (top_p > 0.0f && top_p < 1.0f) llama_sampler_chain_add(chain.get(), llama_sampler_init_top_p(top_p, 1));
        if (temp > 0.0f) {
            llama_sampler_chain_add(chain.get(), llama_sampler_init_temp(temp));
            llama_sampler_chain_add(chain.get(), llama_sampler_init_dist(static_cast<uint32_t>(seed)));
        } else {
            llama_sampler_chain_add(chain.get(), llama_sampler_init_greedy());
        }

        // 4) Ler o prompt, em pedaços do tamanho do lote.
        const int64_t t_prompt = llama_time_us();
        const int chunk_max = static_cast<int>(llama_n_batch(ctx.get()));
        for (int done = 0; done < n_prompt;) {
            const int n = std::min(chunk_max, n_prompt - done);
            const int rc = process_tokens(ctx.get(), batch.get(), tokens.data() + done, n, done, done + n == n_prompt);
            if (rc == 2 || e->cancel.load()) return finish(ST_CANCELLED, "");
            if (rc != 0) {
                LOGE("falha ao ler o prompt: código %d", rc);
                return finish(ST_ERR_DECODE, "");
            }
            done += n;
        }
        stats[3] = llama_time_us() - t_prompt;

        // 5) Gerar, um token por vez. Primeiro amostra sem a gramática (rápido) e só confere esse token contra ela;
        //    se não servir, amostra de novo com a gramática aplicada ao vocabulário inteiro (lento, mas raro).
        const int n_vocab = llama_vocab_n_tokens(e->vocab);
        std::vector<llama_token_data> cand(static_cast<size_t>(n_vocab));
        auto fill = [&]() {
            const float * logits = llama_get_logits_ith(ctx.get(), -1);
            for (int i = 0; i < n_vocab; i++) cand[static_cast<size_t>(i)] = llama_token_data{i, logits[i], 0.0f};
            return llama_token_data_array{cand.data(), cand.size(), -1, false};
        };

        std::string out;
        out.reserve(4096);
        char piece[256];
        int n_gen = 0;
        jlong status = ST_MAX_TOKENS;
        const int64_t t_gen = llama_time_us();
        while (n_gen < n_new_cap) {
            if (e->cancel.load()) { status = ST_CANCELLED; break; }

            llama_token_data_array arr = fill();
            llama_sampler_apply(chain.get(), &arr);
            llama_token tok = arr.data[arr.selected].id;
            if (grammar_smpl) {
                llama_token_data one{tok, 1.0f, 0.0f};
                llama_token_data_array one_arr{&one, 1, -1, false};
                llama_sampler_apply(grammar_smpl.get(), &one_arr);
                if (one.logit == -INFINITY) {
                    arr = fill();
                    llama_sampler_apply(grammar_smpl.get(), &arr);
                    llama_sampler_apply(chain.get(), &arr);
                    tok = arr.data[arr.selected].id;
                }
                llama_sampler_accept(grammar_smpl.get(), tok);
            }
            llama_sampler_accept(chain.get(), tok);

            if (llama_vocab_is_eog(e->vocab, tok)) { status = ST_STOP; break; }

            const int len = llama_token_to_piece(e->vocab, tok, piece, sizeof(piece), 0, false);
            if (len > 0) {
                out.append(piece, static_cast<size_t>(len));
            } else if (len < 0) {
                std::string big(static_cast<size_t>(-len), '\0');
                const int len2 = llama_token_to_piece(e->vocab, tok, &big[0], static_cast<int32_t>(big.size()), 0, false);
                if (len2 > 0) out.append(big.data(), static_cast<size_t>(len2));
            }
            n_gen++;

            const int rc = process_tokens(ctx.get(), batch.get(), &tok, 1, n_prompt + n_gen - 1, true);
            if (rc == 2 || e->cancel.load()) { status = ST_CANCELLED; break; }
            if (rc != 0) {
                LOGE("falha ao gerar: código %d", rc);
                status = ST_ERR_DECODE;
                break;
            }
        }
        stats[2] = n_gen;
        stats[4] = llama_time_us() - t_gen;
        return finish(status, out);
    } catch (const std::bad_alloc &) {
        LOGE("sem memória");
        return finish(ST_ERR_CONTEXT, "");
    } catch (const std::exception & ex) {
        LOGE("nativeComplete: %s", ex.what());
        return finish(ST_ERR_DECODE, "");
    } catch (...) {
        return finish(ST_ERR_DECODE, "");
    }
}

}  // extern "C"
