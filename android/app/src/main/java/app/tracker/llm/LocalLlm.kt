package app.tracker.llm

import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/** Mantém o processador acordado enquanto o modelo gera (uma resposta leva de dezenas de segundos a minutos). */
interface AwakeGuard {
    suspend fun <T> hold(block: suspend () -> T): T

    /** Não segura nada (testes e quando não há como). */
    object None : AwakeGuard {
        override suspend fun <T> hold(block: suspend () -> T): T = block()
    }
}

/**
 * O modelo aberto rodando dentro do próprio celular, sem rede: o [LlamaEngine] (llama.cpp) com o arquivo GGUF baixado.
 *
 * Duas coisas fazem um modelo de 4 bilhões de parâmetros servir para devolver JSON confiável:
 *  - a gramática ([JsonGrammar]) só deixa o motor escrever o que o esquema permite;
 *  - o raciocínio do Qwen3 é desligado (bloco <think> vazio), porque no celular cada token custa segundos.
 */
class LocalLlm(
    private val modelFile: () -> File?,
    private val engine: LlamaEngine = NativeLlamaEngine(),
    private val threads: Int = defaultThreads(),
    private val awake: AwakeGuard = AwakeGuard.None,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    /**
     * Se informado, o modelo é descarregado da memória [idleReleaseMs] depois da última resposta. Carregado, ele ocupa
     * gigabytes que o Android precisaria tirar de outros apps; recarregar leva só alguns segundos.
     */
    private val scope: CoroutineScope? = null,
    private val idleReleaseMs: Long = DEFAULT_IDLE_RELEASE_MS,
) : Llm {
    private val gate = Mutex()

    @Volatile
    private var idleJob: Job? = null

    /** Números da última resposta (para a tela de diagnóstico e as medições): tokens por segundo do prompt e da geração. */
    @Volatile
    var lastStats: LlamaResult? = null
        private set

    override suspend fun askStructured(system: String, user: String, schema: JsonObject, maxTokens: Int): LlmResponse {
        val file = modelFile()?.takeIf { it.isFile && it.length() > 0 }
            ?: throw LlmException(
                "O modelo do celular ainda não foi baixado. Baixe-o em Mais › Configurações, ou escolha outro modelo.",
                "llm_not_configured",
            )
        val grammar = try {
            JsonGrammar.fromSchema(schema)
        } catch (e: IllegalArgumentException) {
            throw LlmException(e.message ?: "Esquema não suportado pelo modelo do celular.", "llm_bad_request")
        }
        val prompt = chatMl(system + OpenAiCompatLlm.schemaInstruction(schema), user)
        val request = LlamaRequest(
            prompt = prompt,
            grammar = grammar,
            maxNewTokens = maxTokens.coerceIn(256, MAX_NEW_TOKENS),
            threads = threads,
        )

        idleJob?.cancel()
        val result = try {
            gate.withLock {
                awake.hold {
                    coroutineScope {
                        var finished = false
                        // Cancelar a coroutine (trocar de tela não cancela; parar a tarefa sim) interrompe o motor por dentro.
                        val watcher = launch {
                            try {
                                awaitCancellation()
                            } finally {
                                if (!finished) engine.cancel()
                            }
                        }
                        try {
                            withContext(dispatcher) {
                                engine.load(file.absolutePath)
                                engine.complete(request)
                            }
                        } finally {
                            finished = true
                            watcher.cancel()
                        }
                    }
                }
            }
        } finally {
            scheduleIdleRelease()
        }
        lastStats = result
        return toResponse(result, file)
    }

    private fun scheduleIdleRelease() {
        val s = scope ?: return
        idleJob?.cancel()
        idleJob = s.launch {
            delay(idleReleaseMs)
            gate.withLock { engine.close() }
        }
    }

    /** Solta o modelo da memória (ex.: ao apagá-lo ou trocar de provedor). Espera uma geração em andamento terminar. */
    suspend fun release() {
        engine.cancel()
        gate.withLock { engine.close() }
    }

    private fun toResponse(result: LlamaResult, file: File): LlmResponse {
        when (result.status) {
            LlamaStatus.STOP, LlamaStatus.MAX_TOKENS -> Unit
            LlamaStatus.CANCELLED -> throw LlmException("A geração foi cancelada.", "llm_cancelled")
            LlamaStatus.ERR_CONTEXT -> throw LlmException(
                "Faltou memória para rodar o modelo. Feche outros apps e tente de novo, ou peça menos músicas.",
                "llm_memory",
            )
            LlamaStatus.ERR_PROMPT_TOO_LONG -> throw LlmException(
                "O resumo do seu gosto ficou grande demais para o modelo do celular. Escolha um período menor.",
                "llm_bad_request",
            )
            LlamaStatus.ERR_GRAMMAR -> throw LlmException("O modelo do celular não aceitou o formato pedido.", "llm_bad_request")
            LlamaStatus.ERR_BUSY -> throw LlmException("O modelo do celular já está respondendo outra pergunta.", "llm_error")
            else -> throw LlmException("O modelo do celular falhou durante a geração (código ${result.status}). Tente de novo.", "llm_error")
        }
        val data = extractJson(result.text)
        if (data == null) {
            if (result.status == LlamaStatus.MAX_TOKENS) {
                throw LlmException("A resposta do modelo foi cortada. Peça menos músicas.", "truncated")
            }
            throw LlmException("O modelo do celular não devolveu a resposta no formato esperado. Tente de novo.", "bad_format")
        }
        return LlmResponse(
            data = data,
            model = "${file.nameWithoutExtension} (no celular)",
            usage = LlmUsage(result.promptTokens.toLong(), result.generatedTokens.toLong()),
        )
    }

    companion object {
        /** Teto de tokens gerados. O contexto nativo também limita; este valor evita pedidos absurdos. */
        const val MAX_NEW_TOKENS = 4096

        /** Quanto tempo o modelo fica na memória depois da última resposta. */
        const val DEFAULT_IDLE_RELEASE_MS = 60_000L

        /** Metade dos núcleos: nos celulares com núcleos grandes e pequenos, usar todos costuma ficar mais lento. */
        fun defaultThreads(): Int = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 6)

        /**
         * O formato de conversa da Qwen3 (ChatML). O bloco `<think></think>` vazio, já escrito, desliga o raciocínio:
         * o modelo começa direto pela resposta.
         */
        fun chatMl(system: String, user: String): String =
            "<|im_start|>system\n$system<|im_end|>\n<|im_start|>user\n$user<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n"
    }
}
