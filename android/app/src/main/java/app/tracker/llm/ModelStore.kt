package app.tracker.llm

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/** Um modelo que o app sabe baixar. O tamanho e o SHA-256 são os publicados pela fonte; o arquivo só vale se baterem. */
data class ModelSpec(
    val title: String,
    val fileName: String,
    val url: String,
    val sizeBytes: Long,
    val sha256: String,
    val license: String,
)

/** Qwen3-4B quantizado em Q4_K_M, da própria Qwen (Hugging Face, sem cadastro nem aceite de termos), licença Apache 2.0. */
val QWEN3_4B = ModelSpec(
    title = "Qwen3 4B",
    fileName = "Qwen3-4B-Q4_K_M.gguf",
    url = "https://huggingface.co/Qwen/Qwen3-4B-GGUF/resolve/main/Qwen3-4B-Q4_K_M.gguf",
    sizeBytes = 2_497_280_256L,
    sha256 = "7485fe6f11af29433bc51cab58009521f205840f5b4ae3a32fa7f92e8534fdf5",
    license = "Apache 2.0",
)

sealed interface ModelState {
    /** Nada baixado. */
    data object Missing : ModelState

    data class Downloading(val doneBytes: Long, val totalBytes: Long, val bytesPerSecond: Long) : ModelState

    data object Verifying : ModelState

    /** Pronto para usar. [custom] é um arquivo escolhido pelo usuário, que o app não conferiu contra o SHA-256 publicado. */
    data class Ready(val sizeBytes: Long, val custom: Boolean) : ModelState

    data class Failed(val message: String) : ModelState
}

/**
 * Guarda o modelo no armazenamento do app (some junto com ele, sem permissão extra) e o baixa quando o usuário pede.
 *  - A baixa retoma de onde parou (arquivo `.part` + cabeçalho Range): 2,5 GB não recomeçam do zero por uma queda de rede.
 *  - O arquivo só ganha o nome final depois de conferir tamanho e SHA-256; um arquivo corrompido nunca chega ao motor.
 */
class ModelStore(
    private val dir: File,
    private val http: OkHttpClient,
    val spec: ModelSpec = QWEN3_4B,
    private val freeSpace: (File) -> Long = { it.usableSpace },
    private val minImportBytes: Long = MIN_IMPORT_BYTES,
) {
    val file: File get() = File(dir, spec.fileName)
    private val part: File get() = File(dir, spec.fileName + ".part")
    private val marker: File get() = File(dir, spec.fileName + ".custom")

    private val _state = MutableStateFlow(initialState())
    val state: StateFlow<ModelState> = _state.asStateFlow()

    /** O modelo está no lugar e pronto para o [LocalLlm]? */
    fun isReady(): Boolean = file.isFile && file.length() > 0

    /** O arquivo pronto, ou nulo. */
    fun readyFile(): File? = file.takeIf { isReady() }

    private fun initialState(): ModelState =
        if (isReady()) ModelState.Ready(file.length(), marker.exists()) else ModelState.Missing

    /** Baixa (ou continua baixando) o modelo. Cancele a coroutine para parar; o que já foi baixado fica para retomar. */
    suspend fun download() {
        if (isReady()) {
            _state.value = ModelState.Ready(file.length(), marker.exists())
            return
        }
        withContext(Dispatchers.IO) {
            try {
                dir.mkdirs()
                val have = if (part.exists()) part.length() else 0L
                val needed = spec.sizeBytes - have
                if (freeSpace(dir) < needed + SPACE_MARGIN) {
                    throw IOException("Sem espaço: faltam ${formatBytes(needed + SPACE_MARGIN - freeSpace(dir))} livres no aparelho.")
                }
                fetchInto(part)
                _state.value = ModelState.Verifying
                verify(part)
                marker.delete()
                if (file.exists()) file.delete()
                if (!part.renameTo(file)) throw IOException("Não consegui salvar o modelo no armazenamento do app.")
                _state.value = ModelState.Ready(file.length(), false)
            } catch (e: CancellationException) {
                _state.value = ModelState.Missing
                throw e
            } catch (e: Exception) {
                _state.value = ModelState.Failed(describe(e))
            }
        }
    }

    private suspend fun fetchInto(target: File) {
        var done = if (target.exists()) target.length() else 0L
        if (done > spec.sizeBytes) {
            target.delete()
            done = 0
        }
        if (done == spec.sizeBytes) return
        val request = Request.Builder().url(spec.url).header("Range", "bytes=$done-").build()
        http.newCall(request).execute().use { response ->
            when {
                response.code == 416 -> {
                    // O servidor diz que o pedaço que temos não cabe: recomeça do zero.
                    target.delete()
                    throw IOException("O arquivo parcial estava inconsistente. Toque em Baixar de novo.")
                }
                !response.isSuccessful -> throw IOException("O servidor respondeu ${response.code}.")
            }
            // 200 (e não 206) = o servidor ignorou o Range e mandou o arquivo inteiro: descarta o parcial.
            val resumed = response.code == 206
            if (!resumed) done = 0
            val body = response.body ?: throw IOException("Resposta vazia do servidor.")
            RandomAccessFile(target, "rw").use { out ->
                if (resumed) out.seek(done) else out.setLength(0)
                val buf = ByteArray(BUFFER)
                val input = body.byteStream()
                var lastTick = System.nanoTime()
                var lastDone = done
                var speed = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    val now = System.nanoTime()
                    if (now - lastTick >= TICK_NANOS) {
                        speed = ((done - lastDone) * 1_000_000_000L) / (now - lastTick)
                        lastTick = now
                        lastDone = done
                        _state.value = ModelState.Downloading(done, spec.sizeBytes, speed)
                    }
                }
                if (done != spec.sizeBytes) throw IOException("A conexão caiu antes do fim (${formatBytes(done)} de ${formatBytes(spec.sizeBytes)}). Toque em Baixar para continuar.")
            }
        }
    }

    private suspend fun verify(target: File) {
        if (target.length() != spec.sizeBytes) {
            target.delete()
            throw IOException("O arquivo baixado tem o tamanho errado. Toque em Baixar de novo.")
        }
        val md = MessageDigest.getInstance("SHA-256")
        target.inputStream().use { input ->
            val buf = ByteArray(BUFFER)
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        val actual = md.digest().joinToString("") { "%02x".format(it) }
        if (!actual.equals(spec.sha256, ignoreCase = true)) {
            target.delete()
            throw IOException("O arquivo baixado não confere com o original (corrompido). Ele foi apagado: toque em Baixar de novo.")
        }
    }

    /**
     * Usa um arquivo .gguf que o usuário já tem (ex.: copiado do computador). Só confere que é um GGUF; não dá para saber
     * se é o modelo certo, então fica marcado como "arquivo próprio".
     */
    suspend fun importFrom(input: InputStream) {
        withContext(Dispatchers.IO) {
            try {
                dir.mkdirs()
                val tmp = File(dir, spec.fileName + ".import")
                tmp.outputStream().use { out ->
                    val buf = ByteArray(BUFFER)
                    var first = true
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        if (first) {
                            first = false
                            if (n < 4 || String(buf, 0, 4, Charsets.ISO_8859_1) != "GGUF") {
                                throw IOException("Este arquivo não é um modelo GGUF.")
                            }
                        }
                        out.write(buf, 0, n)
                    }
                }
                if (tmp.length() < minImportBytes) {
                    tmp.delete()
                    throw IOException("Este arquivo é pequeno demais para ser o modelo.")
                }
                if (file.exists()) file.delete()
                part.delete()
                if (!tmp.renameTo(file)) throw IOException("Não consegui salvar o modelo no armazenamento do app.")
                marker.writeText("custom")
                _state.value = ModelState.Ready(file.length(), true)
            } catch (e: CancellationException) {
                File(dir, spec.fileName + ".import").delete()
                _state.value = initialState()
                throw e
            } catch (e: Exception) {
                File(dir, spec.fileName + ".import").delete()
                _state.value = ModelState.Failed(describe(e))
            }
        }
    }

    /** Apaga o modelo e o que sobrou de uma baixa interrompida. */
    fun remove() {
        file.delete()
        part.delete()
        marker.delete()
        File(dir, spec.fileName + ".import").delete()
        _state.value = ModelState.Missing
    }

    /** Volta ao estado estável (útil depois de um erro ou de cancelar). */
    fun refresh() {
        _state.value = initialState()
    }

    private fun describe(e: Exception): String = when (e) {
        is java.net.UnknownHostException, is java.net.SocketTimeoutException, is java.net.ConnectException ->
            "Sem conexão com o servidor do modelo. Verifique a internet e toque em Baixar para continuar de onde parou."
        else -> e.message ?: "Não consegui baixar o modelo."
    }

    companion object {
        private const val BUFFER = 256 * 1024
        private const val TICK_NANOS = 500_000_000L
        private const val SPACE_MARGIN = 200L * 1024 * 1024
        private const val MIN_IMPORT_BYTES = 50L * 1024 * 1024
    }
}

/** Cliente HTTP da baixa do modelo: sem limite de tempo total (são 2,5 GB), só de silêncio (30 s sem receber nada = cai). */
fun modelDownloadHttp(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
    .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
    .callTimeout(0, java.util.concurrent.TimeUnit.SECONDS)
    .build()

/** "2,3 GB", "850 MB": tamanho legível. */
fun formatBytes(bytes: Long): String = when {
    bytes >= 1_000_000_000L -> String.format(java.util.Locale("pt", "BR"), "%.1f GB", bytes / 1e9)
    bytes >= 1_000_000L -> String.format(java.util.Locale("pt", "BR"), "%.0f MB", bytes / 1e6)
    else -> String.format(java.util.Locale("pt", "BR"), "%.0f KB", bytes / 1e3)
}
