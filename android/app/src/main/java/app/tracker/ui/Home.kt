package app.tracker.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.tracker.AppGraph
import app.tracker.core.Range
import app.tracker.stats.Granularity
import app.tracker.stats.Overview
import app.tracker.stats.Patterns
import app.tracker.stats.RankItem
import java.time.LocalDate

private class HomeData(val overview: Overview, val patterns: Patterns, val artists: List<RankItem>, val tracks: List<RankItem>)

@Composable
fun HomeScreen(graph: AppGraph, onImport: () -> Unit) {
    var rangeKey by rememberSaveable { mutableStateOf(Range.D30.key) }
    val range = Range.of(rangeKey)
    val data = loadAsync(graph, range) {
        HomeData(graph.stats.overview(range), graph.stats.patterns(range), graph.stats.topArtists(range, 5), graph.stats.topTracks(range, 5))
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        RangeChips(range, { rangeKey = it.key })
        when {
            data == null -> Loading()
            data.overview.plays == 0 -> EmptyState(
                title = "Nada neste período ainda",
                body = "O app guarda o que você ouve a partir do momento em que conecta (o Spotify só informa as últimas 50 músicas de cada vez, " +
                    "então ele consulta de tempos em tempos). Para trazer o seu passado inteiro, importe o histórico completo que o Spotify envia por e-mail.",
                action = { Button(onClick = onImport) { Text("Importar histórico completo") } },
            )
            else -> {
                val o = data.overview
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    StatTile("reproduções", formatInt(o.plays), Modifier.weight(1f))
                    StatTile("de escuta", formatDuration(o.minutes), Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    StatTile("músicas diferentes", formatInt(o.tracks), Modifier.weight(1f))
                    StatTile("artistas diferentes", formatInt(o.artists), Modifier.weight(1f))
                }

                val series = fillSeries(data.patterns, range, LocalDate.now())
                val monthly = data.patterns.granularity == Granularity.MONTH
                AppCard {
                    SectionTitle(if (monthly) "Reproduções por mês" else "Reproduções por dia")
                    BarChart(
                        values = series.map { it.plays },
                        labels = series.map { if (monthly) monthLong(it.key) else dayLong(it.key) },
                        axis = listOf(series.first(), series[series.size / 2], series.last()).map { if (monthly) monthShort(it.key) else dayShort(it.key) },
                        unit = "reproduções",
                    )
                }

                AppCard {
                    SectionTitle("Artistas mais ouvidos")
                    data.artists.forEach { it.asRow(circle = true, showMinutes = false) }
                }
                AppCard {
                    SectionTitle("Músicas mais ouvidas")
                    data.tracks.forEach { it.asRow(showMinutes = false) }
                }
                Muted("Coletando desde ${formatDate(o.trackingSince)}. Última reprodução registrada: ${relTime(o.lastPlay)}.")
            }
        }
    }
}
