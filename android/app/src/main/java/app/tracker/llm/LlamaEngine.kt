package app.tracker.llm

/** Códigos de status de uma geração. Mantenha igual a tracker_llm.cpp. */
object LlamaStatus {
    const val STOP = 0
    const val MAX_TOKENS = 1
    const val CANCELLED = 2
    const val ERR_TOKENIZE = -10
    const val ERR_CONTEXT = -11
    const val ERR_DECODE = -12
    const val ERR_PROMPT_TOO_LONG = -13
    const val ERR_GRAMMAR = -14
    const val ERR_BUSY = -15

    // Erros ao carregar o modelo (nativeLoad devolve estes no lugar do ponteiro).
    const val LOAD_ERR_CPU = -1
    const val LOAD_ERR_FILE = -2
}

/** Um pedido de geração. Os valores de amostragem são os recomendados pela Qwen para o modo sem raciocínio. */
data class LlamaRequest(
    val prompt: String,
    val grammar: String?,
    val maxNewTokens: Int,
    val threads: Int,
    val seed: Int = 1234,
    val temperature: Float = 0.7f,
    val topK: Int = 20,
    val topP: Float = 0.8f,
)

data class LlamaResult(
    val status: Int,
    val text: String,
    val promptTokens: Int,
    val generatedTokens: Int,
    val promptMicros: Long,
    val generationMicros: Long,
) {
    val promptTokensPerSecond: Double get() = if (promptMicros > 0) promptTokens * 1_000_000.0 / promptMicros else 0.0
    val generationTokensPerSecond: Double get() = if (generationMicros > 0) generatedTokens * 1_000_000.0 / generationMicros else 0.0
}

/**
 * O motor que roda o modelo. A interface existe para os testes do computador trocarem o código nativo (que só roda
 * no aparelho) por um falso. Fora [cancel], nada aqui é seguro para várias threads: o [LocalLlm] garante uma por vez.
 */
interface LlamaEngine {
    /** Carrega o modelo deste arquivo (ou troca o que estava carregado). Lança [LlmException] se não conseguir. */
    fun load(path: String)

    /** O caminho do modelo carregado agora, ou nulo. */
    fun loadedPath(): String?

    /** Gera texto. Bloqueia até terminar; pode ser interrompido por [cancel] de outra thread. */
    fun complete(request: LlamaRequest): LlamaResult

    /** Pede para a geração em andamento parar o quanto antes. Pode ser chamado de qualquer thread. */
    fun cancel()

    /** Descarrega o modelo e devolve a memória. Só chame com nenhuma geração em andamento. */
    fun close()

    /** Texto curto sobre o modelo e a CPU (para a tela de diagnóstico e os testes). */
    fun describe(): String
}

/**
 * A ponte para o código C++ (tracker_llm.cpp). Texto vai e volta como bytes UTF-8, nunca como String do JNI, que usa
 * "UTF-8 modificado" e quebra com emojis. A classe e as funções são públicas de propósito: funções `internal` do Kotlin
 * têm o nome alterado e o JNI não as acharia.
 */
object NativeLlama {
    @Volatile
    private var loaded = false

    fun ensureLoaded() {
        if (loaded) return
        synchronized(this) {
            if (!loaded) {
                System.loadLibrary("tracker_llm")
                loaded = true
            }
        }
    }

    external fun nativeLoad(path: ByteArray, repack: Boolean): Long
    external fun nativeCancel(handle: Long)
    external fun nativeFree(handle: Long)
    external fun nativeDescribe(handle: Long): ByteArray
    external fun nativeSystemInfo(): ByteArray
    external fun nativeComplete(
        handle: Long,
        prompt: ByteArray,
        grammar: ByteArray?,
        maxNew: Int,
        threads: Int,
        seed: Int,
        temp: Float,
        topK: Int,
        topP: Float,
        stats: LongArray,
    ): ByteArray?
}

/** O que [NativeLlama.nativeLoad] devolveu é um código de erro (e não um ponteiro)? Códigos ficam entre -99 e 0. */
internal fun isLoadError(result: Long): Boolean = result in -99L..0L

/**
 * O [LlamaEngine] de verdade, sobre [NativeLlama]. [repack] liga a reorganização dos pesos (veja tracker_llm.cpp).
 * Medido num Dimensity 8300 com o Qwen3-4B Q4_K_M: ligado, o prompt é lido a 29 tok/s em vez de 16, mas o app passa de
 * 2,5 GB para 4,1 GB de memória, e a geração (8,3 tok/s) não muda. O padrão é desligado, para não expulsar outros apps.
 */
class NativeLlamaEngine(private val repack: Boolean = false) : LlamaEngine {
    @Volatile
    private var handle = 0L
    private var path: String? = null

    override fun load(path: String) {
        if (handle != 0L && this.path == path) return
        close()
        try {
            NativeLlama.ensureLoaded()
        } catch (e: UnsatisfiedLinkError) {
            throw LlmException("A parte nativa do modelo do celular não pôde ser carregada neste aparelho.", "llm_model")
        }
        val result = NativeLlama.nativeLoad(path.toByteArray(Charsets.UTF_8), repack)
        when {
            result == LlamaStatus.LOAD_ERR_CPU.toLong() -> throw LlmException(
                "Este aparelho não tem as instruções de processador (dotprod) que o modelo do celular exige. " +
                    "Use um servidor de modelo aberto ou o Claude.",
                "llm_model",
            )
            // Os ponteiros do Android são "etiquetados" e aparecem como Long NEGATIVO: só a faixa dos códigos é erro.
            isLoadError(result) -> throw LlmException(
                "Não consegui abrir o arquivo do modelo. Ele pode estar corrompido: remova e baixe de novo.",
                "llm_model",
            )
        }
        handle = result
        this.path = path
    }

    override fun loadedPath(): String? = if (handle != 0L) path else null

    override fun complete(request: LlamaRequest): LlamaResult {
        val h = handle
        if (h == 0L) throw LlmException("O modelo do celular não está carregado.", "llm_model")
        val stats = LongArray(5)
        val out = NativeLlama.nativeComplete(
            h,
            request.prompt.toByteArray(Charsets.UTF_8),
            request.grammar?.toByteArray(Charsets.UTF_8),
            request.maxNewTokens,
            request.threads,
            request.seed,
            request.temperature,
            request.topK,
            request.topP,
            stats,
        )
        return LlamaResult(
            status = stats[0].toInt(),
            text = out?.toString(Charsets.UTF_8).orEmpty(),
            promptTokens = stats[1].toInt(),
            generatedTokens = stats[2].toInt(),
            promptMicros = stats[3],
            generationMicros = stats[4],
        )
    }

    override fun cancel() {
        val h = handle
        if (h != 0L) NativeLlama.nativeCancel(h)
    }

    override fun close() {
        val h = handle
        handle = 0L
        path = null
        if (h != 0L) NativeLlama.nativeFree(h)
    }

    override fun describe(): String {
        NativeLlama.ensureLoaded()
        val info = NativeLlama.nativeSystemInfo().toString(Charsets.UTF_8).trim()
        val h = handle
        val model = if (h != 0L) NativeLlama.nativeDescribe(h).toString(Charsets.UTF_8).replace('\n', '|') else "(sem modelo)"
        return "$model :: $info"
    }
}
