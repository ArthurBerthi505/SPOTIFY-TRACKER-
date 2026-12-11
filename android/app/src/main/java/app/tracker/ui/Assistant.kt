package app.tracker.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tracker.AppGraph
import app.tracker.core.ASSISTANT_NAME
import app.tracker.core.Range
import app.tracker.llm.AnalysisResult
import app.tracker.llm.MAX_PLAYLIST_SIZE
import app.tracker.llm.MAX_PROMPT_CHARS
import app.tracker.llm.MIN_PLAYLIST_SIZE
import app.tracker.llm.PlaylistMode
import app.tracker.llm.PlaylistPreview
import app.tracker.spotify.CreatedPlaylist

private enum class Tab(val label: String) { THEME("Por tema"), DISCOVER("Descobrir"), ANALYSIS("Análise") }

private val ANALYSIS_RANGES = listOf(Range.D30, Range.D90, Range.Y1, Range.ALL)

@Composable
fun AssistantScreen(graph: AppGraph, connected: Boolean, onConnect: () -> Unit, onSettings: () -> Unit) {
    val ctl = graph.assistant
    val busy by ctl.busy.collectAsState()
    val preview by ctl.preview.collectAsState()
    val created by ctl.created.collectAsState()
    val analysis by ctl.analysis.collectAsState()
    val error by ctl.error.collectAsState()
    val config by graph.configVersion.collectAsState()
    val ready = remember(config) { graph.llmReady() }

    var tabName by rememberSaveable { mutableStateOf(Tab.THEME.name) }
    val tab = Tab.valueOf(tabName)

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        ChoiceChips(Tab.entries, tab, { it.label }) { tabName = it.name }

        if (!ready) {
            AppCard {
                SectionTitle("$ASSISTANT_NAME ainda não tem um modelo")
                Text(
                    "Escolha um modelo aberto e grátis (Ollama no seu PC, Groq ou OpenRouter) ou use o Claude com a sua chave. " +
                        "Leva um minuto em Configurações. Nada é enviado antes de você pedir algo.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                Button(onClick = onSettings) { Text("Abrir Configurações") }
            }
        }

        if (tab != Tab.ANALYSIS && !connected) {
            EmptyState(
                "Conecte ao Spotify para montar playlists",
                "O assistente confere cada música no Spotify e cria a playlist na sua conta, então precisa do login.",
                action = { Button(onClick = onConnect) { Text("Conectar") } },
            )
        } else when (tab) {
            Tab.THEME, Tab.DISCOVER -> PlaylistTab(graph, tab == Tab.DISCOVER, enabled = ready && busy == null, busy = busy, preview = preview, created = created)
            Tab.ANALYSIS -> AnalysisTab(graph, enabled = ready && busy == null, busy = busy, analysis = analysis)
        }

        error?.let { e ->
            AppCard {
                Text(e.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                if (e.needsSettings) {
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = onSettings) { Text("Abrir Configurações") }
                }
                if (e.code == "spotify") {
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = onConnect) { Text("Conectar ao Spotify") }
                }
            }
        }
    }
}

@Composable
private fun BusyBar(label: String?) {
    if (label == null) return
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        Muted("$label Pode levar de alguns segundos a alguns minutos, conforme o modelo; dá para trocar de aba.")
    }
}

@Composable
private fun PlaylistTab(graph: AppGraph, discover: Boolean, enabled: Boolean, busy: String?, preview: PlaylistPreview?, created: CreatedPlaylist?) {
    var prompt by rememberSaveable(discover) { mutableStateOf("") }
    var size by rememberSaveable { mutableStateOf(25f) }
    var excludeKnown by rememberSaveable { mutableStateOf(true) }

    AppCard {
        SectionTitle(if (discover) "Descobrir músicas novas" else "Playlist por tema")
        Text(
            if (discover) {
                "A $ASSISTANT_NAME olha o seu gosto e sugere músicas que você provavelmente ainda não conhece. Cada sugestão é conferida no Spotify antes de entrar."
            } else {
                "Descreva o clima, a ocasião ou o estilo. A $ASSISTANT_NAME monta a lista usando o seu gosto como guia, e cada música é conferida no Spotify."
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            value = prompt,
            onValueChange = { prompt = it.take(MAX_PROMPT_CHARS) },
            label = { Text(if (discover) "Direcionamento (opcional)" else "Tema da playlist") },
            placeholder = { Text(if (discover) "ex.: mais instrumental, nada muito agitado" else "ex.: estrada à noite, rock nostálgico dos anos 2000") },
            minLines = 2,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        Text("Quantas faixas: ${size.toInt()}", style = MaterialTheme.typography.bodyMedium)
        Slider(
            value = size,
            onValueChange = { size = it },
            valueRange = MIN_PLAYLIST_SIZE.toFloat()..MAX_PLAYLIST_SIZE.toFloat(),
            steps = MAX_PLAYLIST_SIZE - MIN_PLAYLIST_SIZE - 1,
        )
        if (discover) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = excludeKnown, onCheckedChange = { excludeKnown = it })
                Spacer(Modifier.width(12.dp))
                Text("Esconder o que eu já ouvi ou salvei", style = MaterialTheme.typography.bodyMedium)
            }
            Spacer(Modifier.height(8.dp))
        }
        val ready = enabled && (discover || prompt.trim().length >= 3)
        Button(
            onClick = {
                graph.assistant.generate(if (discover) PlaylistMode.DISCOVER else PlaylistMode.THEME, prompt.trim(), size.toInt(), if (discover) excludeKnown else false)
            },
            enabled = ready,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(if (discover) "Descobrir" else "Gerar prévia") }
        Muted("Nada é criado no Spotify até você confirmar, depois de ver a prévia.", Modifier.padding(top = 6.dp))
    }

    BusyBar(busy)
    created?.let { CreatedCard(it, graph) }
    preview?.let { PreviewCard(it, graph, enabled) }
}

@Composable
private fun PreviewCard(p: PlaylistPreview, graph: AppGraph, enabled: Boolean) {
    var name by remember(p) { mutableStateOf(p.name) }
    var description by remember(p) { mutableStateOf(p.description) }
    var isPublic by remember(p) { mutableStateOf(false) }
    val removed = remember(p) { mutableStateListOf<String>() }
    var confirm by remember(p) { mutableStateOf(false) }
    val kept = p.tracks.filter { it.track.id !in removed }

    AppCard {
        SectionTitle("Prévia da playlist")
        OutlinedTextField(value = name, onValueChange = { name = it.take(100) }, label = { Text("Nome") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(value = description, onValueChange = { description = it.take(300) }, label = { Text("Descrição") }, minLines = 2, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(8.dp))
        Muted(
            buildString {
                append("${kept.size} faixas confirmadas no Spotify")
                append(" (de ${p.stats.suggested} sugeridas")
                if (p.stats.skippedKnown > 0) append(", ${p.stats.skippedKnown} que você já conhece ficaram de fora")
                if (p.stats.unresolved > 0) append(", ${p.stats.unresolved} não encontradas")
                append(").")
            },
        )
        Spacer(Modifier.height(8.dp))
        kept.forEachIndexed { i, t ->
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Cover(t.track.image, 44)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("${i + 1}. ${t.track.title}", style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(t.track.artists, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (t.why.isNotBlank()) Text(t.why, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, maxLines = 2)
                }
                IconButton(onClick = { removed += t.track.id }) { Icon(Icons.Filled.Close, contentDescription = "Tirar da playlist") }
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = isPublic, onCheckedChange = { isPublic = it })
            Spacer(Modifier.width(12.dp))
            Text(if (isPublic) "Pública (qualquer pessoa pode ver)" else "Privada (só você vê)", style = MaterialTheme.typography.bodyMedium)
        }
        Spacer(Modifier.height(12.dp))
        Button(onClick = { confirm = true }, enabled = enabled && kept.isNotEmpty() && name.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("Criar no Spotify") }
        TextButton(onClick = { graph.assistant.discardPreview() }, modifier = Modifier.fillMaxWidth()) { Text("Descartar prévia") }
    }

    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Criar a playlist?") },
            text = {
                Text(
                    "Vou criar “${name.trim()}” na sua conta do Spotify, com ${kept.size} faixas, como playlist ${if (isPublic) "pública" else "privada"}.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirm = false
                    graph.assistant.create(name.trim(), description.trim(), kept.map { it.track.uri }, isPublic)
                }) { Text("Criar") }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancelar") } },
        )
    }
}

@Composable
private fun CreatedCard(c: CreatedPlaylist, graph: AppGraph) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    AppCard {
        SectionTitle("Playlist criada")
        Text("“${c.name}” está na sua conta, com ${c.count} faixas (${if (c.isPublic) "pública" else "privada"}).", style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(12.dp))
        c.url?.let { url ->
            Button(
                onClick = {
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    } catch (e: ActivityNotFoundException) {
                        clipboard.setText(AnnotatedString(url))
                        graph.notify("Sem navegador: o link da playlist foi copiado")
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Abrir no Spotify") }
        }
        TextButton(onClick = { graph.assistant.discardPreview() }, modifier = Modifier.fillMaxWidth()) { Text("Fazer outra") }
    }
}

@Composable
private fun AnalysisTab(graph: AppGraph, enabled: Boolean, busy: String?, analysis: AnalysisResult?) {
    var rangeKey by rememberSaveable { mutableStateOf(Range.D90.key) }
    val range = Range.of(rangeKey, Range.D90)
    LaunchedEffect(range) { graph.assistant.showCachedAnalysis(range) }
    val shown = analysis?.takeIf { it.range == range }

    AppCard {
        SectionTitle("Análise do seu perfil")
        Text(
            "A $ASSISTANT_NAME lê o resumo do que você ouve (artistas, gêneros, horários, épocas) e escreve um retrato do seu gosto. Funciona com os dados que já estão no celular.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))
        RangeChips(range, { rangeKey = it.key }, ANALYSIS_RANGES)
        Spacer(Modifier.height(12.dp))
        Button(onClick = { graph.assistant.analyze(range, refresh = shown != null) }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
            Text(if (shown != null) "Analisar de novo" else "Analisar meu perfil")
        }
    }
    BusyBar(busy)

    shown?.let { r ->
        val a = r.analysis
        AppCard {
            Text(a.headline, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(8.dp))
            Text(a.personality, style = MaterialTheme.typography.bodyLarge)
        }
        a.sections.forEach { s ->
            AppCard {
                SectionTitle(s.title)
                Text(s.body, style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (a.highlights.isNotEmpty()) {
            AppCard {
                SectionTitle("Curiosidades")
                a.highlights.forEach { Text("• $it", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(bottom = 6.dp)) }
            }
        }
        if (a.blindSpots.isNotEmpty()) {
            AppCard {
                SectionTitle("O que talvez esteja faltando")
                a.blindSpots.forEach { Text("• $it", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(bottom = 6.dp)) }
            }
        }
        Muted("Gerada ${relTime(r.createdAt)} com ${r.model}${if (r.cached) " (guardada no celular)" else ""}. Tokens: ${formatInt(r.usage.inputTokens)} de entrada, ${formatInt(r.usage.outputTokens)} de saída.")
    }
}
