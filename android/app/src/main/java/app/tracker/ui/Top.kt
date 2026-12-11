package app.tracker.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.tracker.AppGraph
import app.tracker.core.Range
import app.tracker.core.TopRange
import app.tracker.stats.RankItem
import app.tracker.stats.TopList

private enum class Kind(val label: String) { ARTISTS("Artistas"), TRACKS("Músicas"), ALBUMS("Álbuns") }

private enum class Source(val label: String) { HISTORY("Meu histórico"), SPOTIFY("Top do Spotify") }

private class TopData(val mine: List<RankItem>, val official: TopList?)

@Composable
fun TopScreen(graph: AppGraph) {
    var kindName by rememberSaveable { mutableStateOf(Kind.ARTISTS.name) }
    var sourceName by rememberSaveable { mutableStateOf(Source.HISTORY.name) }
    var rangeKey by rememberSaveable { mutableStateOf(Range.D90.key) }
    var topKey by rememberSaveable { mutableStateOf(TopRange.MEDIUM.key) }
    val kind = Kind.valueOf(kindName)
    val source = Source.valueOf(sourceName)
    val range = Range.of(rangeKey)
    val topRange = TopRange.of(topKey)
    val official = source == Source.SPOTIFY

    val data = loadAsync(graph, kind, source, range, topRange) {
        when {
            official && kind == Kind.ALBUMS -> TopData(emptyList(), null)
            official -> TopData(emptyList(), graph.stats.latestTop(if (kind == Kind.ARTISTS) "artists" else "tracks", topRange, 50))
            kind == Kind.ARTISTS -> TopData(graph.stats.topArtists(range, 50), null)
            kind == Kind.TRACKS -> TopData(graph.stats.topTracks(range, 50), null)
            else -> TopData(graph.stats.topAlbums(range, 50), null)
        }
    }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { ChoiceChips(Kind.entries, kind, { it.label }) { kindName = it.name } }
        item { ChoiceChips(Source.entries, source, { it.label }) { sourceName = it.name } }
        item {
            if (official) {
                ChoiceChips(TopRange.entries, topRange, { it.label }) { topKey = it.key }
            } else {
                RangeChips(range, { rangeKey = it.key })
            }
        }
        when {
            data == null -> item { Loading() }
            official && kind == Kind.ALBUMS -> item {
                EmptyState("O Spotify não publica top de álbuns", "Para ver seus álbuns mais ouvidos, escolha “Meu histórico”: o app calcula a partir do que você tocou.")
            }
            official && data.official?.items.isNullOrEmpty() -> item {
                EmptyState("Ainda sem top do Spotify", "O ranking oficial é baixado na primeira atualização depois de conectar. Toque em atualizar, na barra de cima.")
            }
            !official && data.mine.isEmpty() -> item {
                EmptyState("Nada neste período", "Quando houver reproduções coletadas ou importadas, o ranking aparece aqui.")
            }
            official -> {
                item { Muted("Ranking oficial do Spotify, baixado ${relTime(data.official?.takenAt)}.") }
                items(data.official!!.items, key = { it.rank }) { RankRow(it.rank, it.name, it.subtitle, "", it.image, circle = kind == Kind.ARTISTS) }
            }
            else -> items(data.mine, key = { it.id }) { it.asRow(circle = kind == Kind.ARTISTS) }
        }
    }
}
