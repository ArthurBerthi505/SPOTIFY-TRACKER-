package app.tracker.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import app.tracker.stats.GenreCount
import app.tracker.stats.Patterns
import app.tracker.stats.SpotifyGenre

private class HabitsData(val genres: List<GenreCount>, val official: List<SpotifyGenre>, val patterns: Patterns, val plays: Int)

private val WEEKDAYS_LONG = listOf("domingo", "segunda", "terça", "quarta", "quinta", "sexta", "sábado")
private val WEEKDAYS_SHORT = listOf("dom", "seg", "ter", "qua", "qui", "sex", "sáb")

@Composable
fun HabitsScreen(graph: AppGraph) {
    var rangeKey by rememberSaveable { mutableStateOf(Range.D90.key) }
    val range = Range.of(rangeKey)
    val data = loadAsync(graph, range) {
        HabitsData(
            graph.stats.genres(range, 12),
            graph.stats.spotifyGenres(TopRange.MEDIUM, 10),
            graph.stats.patterns(range),
            graph.stats.overview(range).plays,
        )
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        RangeChips(range, { rangeKey = it.key })
        if (data == null) {
            Loading()
            return@Column
        }
        if (data.plays == 0 && data.official.isEmpty()) {
            EmptyState("Sem dados ainda", "Os hábitos aparecem quando houver reproduções coletadas ou importadas.")
            return@Column
        }

        if (data.official.isNotEmpty()) {
            AppCard {
                SectionTitle("Gêneros do seu top do Spotify")
                HBarList(data.official.map { it.genre to it.artists }) { "$it artista" + if (it > 1) "s" else "" }
                Muted("Contagem de artistas do seu top de 6 meses em cada gênero.", Modifier.padding(top = 8.dp))
            }
        }
        if (data.plays > 0) {
            AppCard {
                SectionTitle("Gêneros que você mais tocou")
                if (data.genres.isEmpty()) {
                    Muted("Os gêneros chegam aos poucos: a cada atualização o app busca os de alguns artistas.")
                } else {
                    HBarList(data.genres.map { it.genre to it.plays })
                }
            }
            val p = data.patterns
            AppCard {
                SectionTitle("Em que horas você escuta")
                BarChart(
                    values = p.byHour,
                    labels = p.byHour.indices.map { "${it}h às ${(it + 1) % 24}h" },
                    axis = listOf("0h", "6h", "12h", "18h", "23h"),
                    unit = "reproduções",
                )
                Muted("Horário do seu celular.", Modifier.padding(top = 8.dp))
            }
            AppCard {
                SectionTitle("Em que dia da semana")
                BarChart(values = p.byWeekday, labels = WEEKDAYS_LONG, axis = WEEKDAYS_SHORT, unit = "reproduções")
            }
            if (p.byDecade.isNotEmpty()) {
                AppCard {
                    SectionTitle("De que época são as músicas")
                    BarChart(
                        values = p.byDecade.map { it.plays },
                        labels = p.byDecade.map { "${it.decade}s" },
                        axis = listOf(p.byDecade.first(), p.byDecade.last()).map { "${it.decade}s" }.distinct(),
                        unit = "reproduções",
                    )
                    Muted("Pela data de lançamento do álbum. Músicas importadas só entram aqui depois de identificadas.", Modifier.padding(top = 8.dp))
                }
            }
        }
    }
}
