package app.tracker.ui

import android.content.Context
import android.net.ConnectivityManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.tracker.AppGraph
import app.tracker.core.ASSISTANT_NAME
import app.tracker.llm.ModelState
import app.tracker.llm.formatBytes

/**
 * O modelo que roda dentro do celular: estado, baixar, cancelar, remover. O arquivo é grande (2,5 GB), então nada é baixado
 * sem o toque do usuário, e em dados móveis ele precisa confirmar.
 */
@Composable
fun LocalModelSection(graph: AppGraph) {
    val context = LocalContext.current
    val store = graph.modelStore
    val state by store.state.collectAsState()
    var confirmMetered by remember { mutableStateOf(false) }
    var confirmRemove by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) graph.importModel(uri) }

    Text(
        "$ASSISTANT_NAME roda dentro do celular: sem internet, sem conta e sem custo. Usa o ${store.spec.title} " +
            "(${store.spec.license}), um modelo aberto de ${formatBytes(store.spec.sizeBytes)}.",
        style = MaterialTheme.typography.bodyMedium,
    )
    Muted(
        "É bem mais lenta que um servidor ou o Claude: uma playlist leva alguns minutos e gasta bateria. " +
            "Mantenha o app aberto enquanto ela pensa. Os resultados também são mais simples.",
        Modifier.padding(top = 4.dp, bottom = 8.dp),
    )

    when (val s = state) {
        is ModelState.Ready -> {
            Text(
                "Modelo pronto (${formatBytes(s.sizeBytes)})." + if (s.custom) " Arquivo escolhido por você." else "",
                style = MaterialTheme.typography.bodyLarge,
            )
            if (s.custom) Muted("Funciona bem com modelos da família Qwen3; outros podem responder mal.", Modifier.padding(top = 4.dp))
            TextButton(onClick = { confirmRemove = true }) { Text("Remover modelo", color = MaterialTheme.colorScheme.error) }
        }
        is ModelState.Downloading -> {
            val fraction = if (s.totalBytes > 0) (s.doneBytes.toFloat() / s.totalBytes).coerceIn(0f, 1f) else 0f
            LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
            Text(
                "${formatBytes(s.doneBytes)} de ${formatBytes(s.totalBytes)} (${(fraction * 100).toInt()}%)" +
                    if (s.bytesPerSecond > 0) " · ${formatBytes(s.bytesPerSecond)}/s" else "",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 8.dp),
            )
            Muted("Se a conexão cair, toque em Baixar de novo: continua de onde parou. Mantenha o app aberto.")
            TextButton(onClick = { graph.cancelModelDownload() }) { Text("Cancelar") }
        }
        ModelState.Verifying -> {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("Conferindo se o arquivo chegou inteiro…", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp))
        }
        ModelState.Missing, is ModelState.Failed -> {
            if (s is ModelState.Failed) {
                Text(s.message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                Spacer(Modifier.height(8.dp))
            } else {
                Text("O modelo ainda não está no celular.", style = MaterialTheme.typography.bodyLarge)
                Spacer(Modifier.height(8.dp))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = { if (isMetered(context)) confirmMetered = true else graph.downloadModel() }) {
                    Text("Baixar (${formatBytes(store.spec.sizeBytes)})")
                }
                OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }) { Text("Usar um arquivo") }
            }
            Muted(
                "O download vem do Hugging Face (huggingface.co/Qwen), de graça e sem cadastro. " +
                    "Precisa de ${formatBytes(store.spec.sizeBytes)} livres; use Wi-Fi.",
                Modifier.padding(top = 8.dp),
            )
        }
    }

    if (confirmMetered) {
        AlertDialog(
            onDismissRequest = { confirmMetered = false },
            title = { Text("Baixar em dados móveis?") },
            text = { Text("O modelo tem ${formatBytes(store.spec.sizeBytes)}. Em dados móveis isso pode gastar boa parte do seu plano. Prefere esperar o Wi-Fi?") },
            confirmButton = { TextButton(onClick = { confirmMetered = false; graph.downloadModel() }) { Text("Baixar mesmo assim") } },
            dismissButton = { TextButton(onClick = { confirmMetered = false }) { Text("Esperar o Wi-Fi") } },
        )
    }
    if (confirmRemove) {
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text("Remover o modelo?") },
            text = { Text("Libera ${formatBytes((state as? ModelState.Ready)?.sizeBytes ?: store.spec.sizeBytes)} no celular. Você pode baixar de novo quando quiser.") },
            confirmButton = { TextButton(onClick = { confirmRemove = false; graph.removeModel() }) { Text("Remover", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { confirmRemove = false }) { Text("Cancelar") } },
        )
    }
}

/** A conexão atual cobra por uso (dados móveis, roaming, ponto de acesso)? Sem rede ativa, também trata como "sim" por segurança. */
private fun isMetered(context: Context): Boolean {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
    return cm.isActiveNetworkMetered
}
