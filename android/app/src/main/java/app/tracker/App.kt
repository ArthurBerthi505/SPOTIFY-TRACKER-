package app.tracker

import android.app.Application
import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

class App : Application() {
    val graph: AppGraph by lazy { AppGraph(this) }

    override fun onCreate() {
        super.onCreate()
        // Quem já está conectado continua sendo coletado mesmo depois de reiniciar o aparelho ou atualizar o app.
        if (graph.sync.isConnected) graph.scheduleBackgroundSync()
    }
}

val Context.graph: AppGraph get() = (applicationContext as App).graph

/** Tarefa periódica do WorkManager: traz o que você ouviu desde a última coleta. */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val graph = applicationContext.graph
        if (!graph.sync.isConnected) return Result.success()
        // Silencioso: sem aviso na tela. Falhas pontuais ficam registradas e a próxima rodada tenta de novo.
        graph.runSyncReporting(force = false, quiet = true)
        return Result.success()
    }
}
