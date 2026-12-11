package app.tracker.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.tracker.AppGraph
import app.tracker.importer.ImportSummary

// Tipos que os seletores de arquivo costumam atribuir a um .zip ou .json do Spotify.
private val FILE_TYPES = arrayOf("application/zip", "application/x-zip-compressed", "application/json", "application/octet-stream", "text/plain")

@Composable
fun ImportScreen(graph: AppGraph, connected: Boolean) {
    val context = LocalContext.current
    val ctl = graph.importing
    val state by ctl.state.collectAsState()
    val status = loadAsync(graph) { graph.importer.status() }
    var confirmClear by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) ctl.import(context, uri) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        AppCard {
            SectionTitle("Traga seu histórico completo")
            Text(
                "A coleta do app só enxerga as últimas músicas de cada vez. Para ter anos de histórico, peça ao Spotify o seu histórico completo:\n\n" +
                    "1. No site do Spotify, abra a conta › Privacidade da conta (spotify.com/account/privacy).\n" +
                    "2. Marque “Histórico de streaming estendido” (Extended streaming history) e peça os dados. " +
                    "Não escolha “Dados da conta”: esse cobre só 1 ano e não serve.\n" +
                    "3. O Spotify envia um e-mail com o link, em alguns dias. Baixe o .zip neste celular.\n" +
                    "4. Toque abaixo e escolha o .zip (ou um dos .json de dentro dele).",
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(12.dp))
            Button(onClick = { picker.launch(FILE_TYPES) }, enabled = !state.running, modifier = Modifier.fillMaxWidth()) { Text("Escolher arquivo (.zip ou .json)") }
            Muted("Repetir a importação é seguro: o que já existe é contado como duplicado.", Modifier.padding(top = 6.dp))
        }

        if (state.running) {
            AppCard {
                SectionTitle("Importando…")
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                Text("${state.fileName ?: "arquivo"}: ${formatInt(state.rowsRead)} registros lidos", style = MaterialTheme.typography.bodyMedium)
                Muted("Arquivos grandes levam alguns minutos. Pode trocar de tela; mantenha o app aberto.")
            }
        }
        state.error?.let { AppCard { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) } }
        state.summary?.let { ResultCard(it) }

        status?.let { s ->
            if (s.plays > 0) {
                AppCard {
                    SectionTitle("O que já está importado")
                    Text("${formatInt(s.plays)} reproduções, de ${formatDate(s.firstPlay)} a ${formatDate(s.lastPlay)}.", style = MaterialTheme.typography.bodyMedium)
                    s.lastImport?.let { Muted("Última importação ${relTime(it.at)}: ${formatInt(it.imported)} reproduções novas.", Modifier.padding(top = 4.dp)) }

                    Spacer(Modifier.height(12.dp))
                    val pending = s.pendingArtists + s.pendingAlbums
                    if (pending > 0) {
                        Text(
                            "O arquivo traz só nomes. Faltam identificar ${formatInt(s.pendingArtists)} artistas e ${formatInt(s.pendingAlbums)} álbuns no Spotify " +
                                "(é o que liberam capas, gêneros e a época das músicas). Os mais ouvidos vão primeiro.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Spacer(Modifier.height(8.dp))
                        if (state.identifying) {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            TextButton(onClick = { ctl.stopIdentify() }) { Text("Parar") }
                        } else if (connected) {
                            OutlinedButton(onClick = { ctl.identifyAll() }, modifier = Modifier.fillMaxWidth()) { Text("Identificar agora") }
                        } else {
                            Muted("Conecte-se ao Spotify (botão “Conectar”, no topo) para identificar.")
                        }
                    } else {
                        Text("Tudo identificado.", style = MaterialTheme.typography.bodyMedium)
                    }
                    if (s.unmatchedArtists + s.unmatchedAlbums > 0) {
                        Muted(
                            "${formatInt(s.unmatchedArtists)} artistas e ${formatInt(s.unmatchedAlbums)} álbuns não foram achados no Spotify " +
                                "(removidos do catálogo ou com nome diferente); o app tenta de novo daqui a duas semanas.",
                            Modifier.padding(top = 8.dp),
                        )
                    }
                    state.note?.let { Muted(it, Modifier.padding(top = 8.dp)) }
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = { confirmClear = true }) { Text("Remover histórico importado", color = MaterialTheme.colorScheme.error) }
                }
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Remover o histórico importado?") },
            text = { Text("Apaga do celular só as reproduções que vieram do arquivo. O que o app coletou direto do Spotify continua. Você pode importar o arquivo de novo depois.") },
            confirmButton = { TextButton(onClick = { confirmClear = false; ctl.clear() }) { Text("Remover") } },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancelar") } },
        )
    }
}

@Composable
private fun ResultCard(r: ImportSummary) {
    AppCard {
        SectionTitle("Resultado")
        Text(
            "${formatInt(r.imported)} reproduções importadas" + (if (r.firstPlay != null) " (${formatDate(r.firstPlay)} a ${formatDate(r.lastPlay)})" else "") + ".",
            style = MaterialTheme.typography.bodyLarge,
        )
        Spacer(Modifier.height(6.dp))
        val lines = buildList {
            add("${formatInt(r.rows)} registros lidos em ${r.files.size} arquivo(s)")
            if (r.duplicates > 0) add("${formatInt(r.duplicates)} já existiam (duplicados)")
            if (r.skipped.short > 0) add("${formatInt(r.skipped.short)} tocadas por menos de 30 s (não contam como reprodução)")
            if (r.skipped.episodes > 0) add("${formatInt(r.skipped.episodes)} podcasts e audiolivros (fora do escopo)")
            if (r.skipped.noTrack > 0) add("${formatInt(r.skipped.noTrack)} sem música identificável (arquivos locais)")
            if (r.skipped.invalid > 0) add("${formatInt(r.skipped.invalid)} registros inválidos")
        }
        lines.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}
