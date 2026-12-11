package app.tracker.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import app.tracker.AppGraph
import app.tracker.core.Range
import app.tracker.importer.ImportException
import app.tracker.importer.ImportStatus
import app.tracker.importer.ImportSummary
import app.tracker.llm.AnalysisResult
import app.tracker.llm.LlmException
import app.tracker.llm.PlaylistMode
import app.tracker.llm.PlaylistPreview
import app.tracker.spotify.AuthException
import app.tracker.spotify.CreatedPlaylist
import app.tracker.spotify.NotAuthenticatedException
import app.tracker.spotify.SpotifyException
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Um erro pronto para mostrar. [code] deixa a tela oferecer a saída certa (ex.: abrir as Configurações). */
data class UiError(val message: String, val code: String? = null) {
    val needsSettings: Boolean get() = code in setOf("llm_not_configured", "llm_forbidden", "llm_model")
}

fun describeError(e: Throwable): UiError = when (e) {
    is LlmException -> UiError(e.message ?: "Erro no assistente.", e.code)
    is NotAuthenticatedException -> UiError(e.message ?: "Conecte-se ao Spotify.", "spotify")
    is SpotifyException -> UiError(e.message ?: "Erro do Spotify.", "spotify_api")
    is AuthException -> UiError(e.message ?: "Erro de login.", "auth")
    is IOException -> UiError("Sem conexão. Verifique a internet e tente de novo.", "io")
    else -> UiError(e.message ?: "Algo deu errado.")
}

/**
 * Estado e operações do assistente (playlists e análise). Vive no [AppGraph], não na tela:
 * a geração leva dezenas de segundos e continua se você trocar de aba ou girar o aparelho.
 */
class AssistantController(private val graph: AppGraph) {
    private val _busy = MutableStateFlow<String?>(null)
    val busy: StateFlow<String?> = _busy.asStateFlow()

    private val _preview = MutableStateFlow<PlaylistPreview?>(null)
    val preview: StateFlow<PlaylistPreview?> = _preview.asStateFlow()

    private val _created = MutableStateFlow<CreatedPlaylist?>(null)
    val created: StateFlow<CreatedPlaylist?> = _created.asStateFlow()

    private val _analysis = MutableStateFlow<AnalysisResult?>(null)
    val analysis: StateFlow<AnalysisResult?> = _analysis.asStateFlow()

    private val _error = MutableStateFlow<UiError?>(null)
    val error: StateFlow<UiError?> = _error.asStateFlow()

    private fun run(label: String, block: suspend () -> Unit) {
        if (_busy.value != null) return
        _busy.value = label
        _error.value = null
        graph.appScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: NotAuthenticatedException) {
                graph.refreshAuth()
                _error.value = describeError(e)
            } catch (e: Exception) {
                _error.value = describeError(e)
            } finally {
                _busy.value = null
            }
        }
    }

    fun generate(mode: PlaylistMode, prompt: String, size: Int, excludeKnown: Boolean) = run("Montando a playlist…") {
        _created.value = null
        _preview.value = null
        _preview.value = graph.generator.preview(mode, prompt, size, excludeKnown)
    }

    /** Cria a playlist no Spotify. Só roda quando você confirma na tela, depois de ver a prévia. */
    fun create(name: String, description: String, uris: List<String>, isPublic: Boolean) = run("Criando no Spotify…") {
        _created.value = graph.playlistCreator.create(name, description, uris, isPublic)
        _preview.value = null
    }

    fun analyze(range: Range, refresh: Boolean) = run("Analisando seu perfil…") {
        _analysis.value = graph.analyzer.analyze(range, refresh)
    }

    /** Mostra a última análise guardada para o período (sem gastar nada), ou nada se não houver. */
    fun showCachedAnalysis(range: Range) {
        graph.appScope.launch {
            val cached = withContext(Dispatchers.IO) { graph.analyzer.cached(range) }
            if (_busy.value == null) _analysis.value = cached
        }
    }

    fun discardPreview() {
        _preview.value = null
        _created.value = null
    }

    fun clearError() {
        _error.value = null
    }
}

/** Estado e operações da importação do histórico completo (também fora da tela). */
class ImportController(private val graph: AppGraph) {
    data class State(
        val running: Boolean = false,
        val fileName: String? = null,
        val rowsRead: Int = 0,
        val summary: ImportSummary? = null,
        val error: String? = null,
        val identifying: Boolean = false,
        val note: String? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var identifyJob: Job? = null

    fun import(context: Context, uri: Uri) {
        if (_state.value.running) return
        val resolver = context.applicationContext.contentResolver
        _state.value = State(running = true)
        graph.appScope.launch(Dispatchers.IO) {
            try {
                val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                } ?: "arquivo"
                _state.update { it.copy(fileName = name) }
                val input = resolver.openInputStream(uri) ?: throw IOException("Não consegui abrir o arquivo.")
                val summary = input.use { graph.importer.import(it, name) { rows -> _state.update { s -> s.copy(rowsRead = rows) } } }
                _state.update { it.copy(running = false, summary = summary, rowsRead = summary.rows) }
                graph.dataChanged()
                if (summary.imported > 0 && graph.sync.isConnected) identifyAll()
            } catch (e: CancellationException) {
                throw e
            } catch (e: ImportException) {
                _state.update { it.copy(running = false, error = e.message) }
            } catch (e: IOException) {
                _state.update { it.copy(running = false, error = "Não consegui ler o arquivo: ${e.message ?: "erro de leitura"}") }
            } catch (e: Exception) {
                _state.update { it.copy(running = false, error = e.message ?: "A importação falhou.") }
            }
        }
    }

    private fun pending(): Int {
        val s: ImportStatus = graph.importer.status()
        return s.pendingArtists + s.pendingAlbums
    }

    /**
     * Identifica, em lotes, os artistas e álbuns do histórico importado (o export traz só nomes). Cada lote é limitado
     * para respeitar o limite do Spotify; repete enquanto houver progresso e para sozinho se travar.
     */
    fun identifyAll() {
        if (identifyJob?.isActive == true) return
        identifyJob = graph.appScope.launch {
            _state.update { it.copy(identifying = true, note = null) }
            var note: String? = null
            try {
                var rounds = 0
                while (isActive && rounds++ < 500) {
                    val before = withContext(Dispatchers.IO) { pending() }
                    if (before == 0) break
                    val summary = graph.runSyncReporting(force = false, quiet = true)
                    if (summary == null) {
                        note = "Não consegui continuar agora (sem conexão ou sem login no Spotify). Tente de novo mais tarde."
                        break
                    }
                    val after = withContext(Dispatchers.IO) { pending() }
                    graph.dataChanged()
                    if (after >= before) {
                        note = summary.errors.firstOrNull() ?: "O Spotify não respondeu a este lote; o app tenta de novo na próxima atualização."
                        break
                    }
                }
            } finally {
                _state.update { it.copy(identifying = false, note = note) }
            }
        }
    }

    fun stopIdentify() {
        identifyJob?.cancel()
    }

    /** Remove só o que foi importado; o que o app coletou fica. */
    fun clear() {
        stopIdentify()
        graph.appScope.launch(Dispatchers.IO) {
            val removed = graph.importer.clear()
            _state.value = State()
            graph.dataChanged()
            graph.notify("Removidas $removed reproduções importadas")
        }
    }
}
