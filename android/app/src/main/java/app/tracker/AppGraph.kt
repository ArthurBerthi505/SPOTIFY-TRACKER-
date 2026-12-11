package app.tracker

import android.content.Context
import android.net.Uri
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import app.tracker.core.SYNC_INTERVAL_MIN
import app.tracker.data.Database
import app.tracker.data.KeystoreSecrets
import app.tracker.data.PrefsSettings
import app.tracker.data.Secrets
import app.tracker.data.Settings
import app.tracker.data.TrackerDb
import app.tracker.importer.HistoryImporter
import app.tracker.llm.ClaudeLlm
import app.tracker.llm.LocalLlm
import app.tracker.llm.ModelStore
import app.tracker.llm.OpenAiCompatLlm
import app.tracker.llm.WakeLockGuard
import app.tracker.llm.modelDownloadHttp
import app.tracker.llm.SwitchingLlm
import app.tracker.llm.isLlmReady
import app.tracker.llm.Llm
import app.tracker.llm.PlaylistGenerator
import app.tracker.llm.ProfileAnalyzer
import app.tracker.llm.TasteBuilder
import app.tracker.spotify.AuthStatus
import app.tracker.spotify.Enricher
import app.tracker.spotify.NotAuthenticatedException
import app.tracker.spotify.PlaylistCreator
import app.tracker.spotify.SpotifyAuth
import app.tracker.spotify.SpotifyClient
import app.tracker.spotify.SpotifySearch
import app.tracker.spotify.SyncManager
import app.tracker.spotify.SyncSummary
import app.tracker.stats.Stats
import app.tracker.ui.AssistantController
import app.tracker.ui.ImportController
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/**
 * Tudo o que o app usa, montado uma vez. Sem framework de injeção: são poucas peças e este arquivo mostra como se ligam.
 * Operações longas (coleta, importação, geração de playlist) rodam em [appScope], não na tela: girar o aparelho ou
 * trocar de aba não as interrompe.
 */
class AppGraph(context: Context) {
    private val appContext = context.applicationContext

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val secrets: Secrets = KeystoreSecrets(appContext)
    val settings: Settings = PrefsSettings(appContext)
    val db = Database(TrackerDb(appContext, TrackerDb.FILE_NAME))

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    val auth = SpotifyAuth(db, secrets, settings, http)
    val spotify = SpotifyClient(auth, http)
    val enricher = Enricher(db, spotify)
    val sync = SyncManager(db, spotify, enricher, auth)
    val stats = Stats(db)
    val search = SpotifySearch(spotify)
    val playlistCreator = PlaylistCreator(spotify)
    val importer = HistoryImporter(db)

    /** O modelo aberto que roda dentro do celular: onde o arquivo mora, e o download dele (só quando o usuário pede). */
    val modelStore = ModelStore(File(appContext.filesDir, "models"), modelDownloadHttp())
    val localLlm = LocalLlm(modelFile = { modelStore.readyFile() }, awake = WakeLockGuard(appContext), scope = appScope)

    val llm: Llm = SwitchingLlm(settings, ClaudeLlm(secrets, settings), OpenAiCompatLlm(secrets, settings), localLlm)

    /** O assistente já tem o que precisa para responder (modelo aberto configurado, modelo no celular baixado, ou chave do Claude)? */
    fun llmReady(): Boolean = isLlmReady(settings, secrets, modelStore::isReady)

    private var modelJob: Job? = null

    /** Baixa o modelo do celular em segundo plano (continua se você trocar de tela). Retoma de onde parou. */
    fun downloadModel() {
        if (modelJob?.isActive == true) return
        modelJob = appScope.launch {
            try {
                modelStore.download()
            } finally {
                configChanged()
            }
        }
    }

    fun cancelModelDownload() {
        modelJob?.cancel()
    }

    /** Apaga o modelo do celular (e o que sobrou de uma baixa pela metade). */
    fun removeModel() {
        val running = modelJob
        appScope.launch {
            running?.cancelAndJoin()
            localLlm.release()
            withContext(Dispatchers.IO) { modelStore.remove() }
            configChanged()
        }
    }

    /** Usa um arquivo .gguf que o usuário escolheu, no lugar de baixar. */
    fun importModel(uri: Uri) {
        if (modelJob?.isActive == true) return
        modelJob = appScope.launch {
            try {
                localLlm.release()
                val input = withContext(Dispatchers.IO) { appContext.contentResolver.openInputStream(uri) }
                if (input == null) notify("Não consegui abrir o arquivo.") else input.use { modelStore.importFrom(it) }
            } finally {
                configChanged()
            }
        }
    }
    val taste = TasteBuilder(db, stats)
    val generator = PlaylistGenerator(taste, llm, search)
    val analyzer = ProfileAnalyzer(db, taste, llm)

    private val _authStatus = MutableStateFlow(auth.status())

    /** Situação do login com o Spotify; as telas reagem a ela. */
    val authStatus: StateFlow<AuthStatus> = _authStatus.asStateFlow()

    private val _dataVersion = MutableStateFlow(0)

    /** Sobe quando os dados mudam (coleta, importação, remoção): as telas recarregam suas consultas. */
    val dataVersion: StateFlow<Int> = _dataVersion.asStateFlow()

    private val _configVersion = MutableStateFlow(0)

    /** Sobe quando uma configuração (Client ID, chave, modelo) muda: as telas que a mostram releem. */
    val configVersion: StateFlow<Int> = _configVersion.asStateFlow()

    fun configChanged() {
        _configVersion.value++
    }

    val assistant: AssistantController by lazy { AssistantController(this) }
    val importing: ImportController by lazy { ImportController(this) }

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)

    /** Avisos curtos para a barra de mensagens. */
    val messages: SharedFlow<String> = _messages

    private val _loginError = MutableStateFlow<String?>(null)
    val loginError: StateFlow<String?> = _loginError.asStateFlow()

    fun notify(text: String) {
        _messages.tryEmit(text)
    }

    fun dataChanged() {
        _dataVersion.value++
    }

    fun refreshAuth() {
        _authStatus.value = auth.status()
    }

    fun clearLoginError() {
        _loginError.value = null
    }

    /** Recebe o endereço de retorno do login (spotifytracker://callback?code=...&state=...). */
    fun handleRedirect(uri: Uri) {
        val code = uri.getQueryParameter("code")
        val state = uri.getQueryParameter("state")
        val error = uri.getQueryParameter("error")
        appScope.launch {
            try {
                auth.handleCallback(code, state, error)
                _loginError.value = null
                refreshAuth()
                scheduleBackgroundSync()
                syncInBackground(force = true)
            } catch (e: Exception) {
                _loginError.value = e.message ?: "Não foi possível concluir o login."
                refreshAuth()
            }
        }
    }

    fun logout() {
        auth.logout()
        WorkManager.getInstance(appContext).cancelUniqueWork(SYNC_WORK)
        refreshAuth()
        dataChanged()
    }

    /** Coleta agora (ou junto com o que já estiver rodando). Mostra um resumo curto ao terminar. */
    fun syncInBackground(force: Boolean = false, quiet: Boolean = false) {
        appScope.launch { runSyncReporting(force, quiet) }
    }

    suspend fun runSyncReporting(force: Boolean, quiet: Boolean = false): SyncSummary? {
        if (!sync.isConnected) return null
        return try {
            val summary = withContext(Dispatchers.IO) { sync.runSync(force) }
            dataChanged()
            if (!quiet) {
                notify(
                    when {
                        summary.errors.isNotEmpty() -> "Atualizado com avisos: ${summary.errors.first()}"
                        summary.newPlays > 0 -> "${summary.newPlays} reproduções novas"
                        else -> "Tudo em dia"
                    },
                )
            }
            summary
        } catch (e: NotAuthenticatedException) {
            refreshAuth()
            if (!quiet) notify(e.message ?: "Conecte-se ao Spotify de novo.")
            null
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!quiet) notify(e.message ?: "Não consegui atualizar agora.")
            null
        }
    }

    /** Coleta periódica em segundo plano (a janela de "tocadas recentemente" do Spotify guarda só as últimas 50). */
    fun scheduleBackgroundSync() {
        val request = PeriodicWorkRequestBuilder<SyncWorker>(SYNC_INTERVAL_MIN, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(appContext).enqueueUniquePeriodicWork(SYNC_WORK, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    companion object {
        const val SYNC_WORK = "spotify-sync"
    }
}
