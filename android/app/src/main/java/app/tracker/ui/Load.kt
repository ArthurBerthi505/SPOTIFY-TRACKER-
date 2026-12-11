package app.tracker.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import app.tracker.AppGraph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Executa uma consulta ao banco fora da thread principal e devolve o resultado (null enquanto carrega pela primeira vez).
 * Refaz a consulta quando os dados mudam (coleta, importação) ou quando alguma das [keys] muda.
 * Enquanto recalcula, o valor anterior continua na tela: sem piscar.
 */
@Composable
fun <T> loadAsync(graph: AppGraph, vararg keys: Any?, block: () -> T): T? {
    val version by graph.dataVersion.collectAsState()
    val state = produceState<T?>(null, version, *keys) {
        value = withContext(Dispatchers.IO) { block() }
    }
    return state.value
}
