package app.tracker.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tracker.AppGraph
import app.tracker.stats.RecentPlay

@Composable
fun MoreScreen(onOpen: (Route) -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        ClickableRow("Histórico", "As últimas músicas que você ouviu", { onOpen(Route.HISTORY) }) { Icon(Icons.AutoMirrored.Filled.List, null) }
        HorizontalDivider()
        ClickableRow("Importar histórico completo", "Traga anos de escuta do arquivo que o Spotify envia por e-mail", { onOpen(Route.IMPORT) }) { Icon(Icons.Filled.Add, null) }
        HorizontalDivider()
        ClickableRow("Configurações", "Spotify e modelo de IA", { onOpen(Route.SETTINGS) }) { Icon(Icons.Filled.Settings, null) }
        HorizontalDivider()
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SectionTitle("Como seus dados são tratados")
            Text(
                "• Seu histórico, estatísticas e importações ficam num banco de dados dentro deste celular. Não existe servidor do app.\n" +
                    "• O app conversa com o Spotify (para coletar o que você ouve e criar playlists) e com o modelo de IA que você escolher: um servidor de modelo aberto ou o Claude (só quando você pede uma playlist ou análise).\n" +
                    "• Para a IA, é enviado um resumo do seu gosto (artistas e músicas mais ouvidos, horários), nunca seu histórico inteiro.\n" +
                    "• Suas chaves de IA e o acesso ao Spotify ficam cifrados no Keystore do Android e fora do backup.\n" +
                    "• Nenhuma playlist é criada sem você tocar em “Criar no Spotify” depois de ver a prévia.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
fun HistoryScreen(graph: AppGraph) {
    val plays = loadAsync(graph) { graph.stats.recent(100) }
    when {
        plays == null -> Loading()
        plays.isEmpty() -> Column(Modifier.padding(16.dp)) { EmptyState("Nenhuma reprodução ainda", "Assim que o app coletar ou você importar seu histórico, ele aparece aqui.") }
        else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
            items(plays, key = { it.playedAt + it.id }) { PlayRow(it) }
        }
    }
}

@Composable
private fun PlayRow(p: RecentPlay) {
    Row(Modifier.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Cover(p.image, 44)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(p.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                listOfNotNull(p.artists.ifEmpty { null }, p.album).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(relTime(p.playedAt), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
