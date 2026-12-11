package app.tracker.llm

import app.tracker.core.Range
import app.tracker.core.TopRange
import app.tracker.core.normalizeTitle
import app.tracker.data.Database
import app.tracker.stats.Overview
import app.tracker.stats.Patterns
import app.tracker.stats.Stats

private val WEEKDAYS = listOf("domingo", "segunda", "terça", "quarta", "quinta", "sexta", "sábado")

private fun rangeLabel(r: Range) = when (r) {
    Range.D7 -> "últimos 7 dias"
    Range.D30 -> "últimos 30 dias"
    Range.D90 -> "últimos 90 dias"
    Range.Y1 -> "último ano"
    Range.ALL -> "todo o histórico"
}

class TasteProfile(
    val text: String,
    val hasData: Boolean,
    val hasSpotifyTop: Boolean,
    val overview: Overview,
    val knownArtists: List<String>,
)

/** Músicas que o usuário já conhece (histórico + top), por id e por "título|artista". */
class KnownTracks(val ids: Set<String>, val keys: Set<String>)

fun trackKey(title: String, artist: String) = "${normalizeTitle(title)}|${normalizeTitle(artist)}"

private fun pct(x: Double) = Math.round(x * 100)

private fun habitLines(p: Patterns): String {
    val total = p.byHour.sum()
    if (total == 0) return "- dados insuficientes"
    val peak = p.byHour.withIndex().sortedByDescending { it.value }.take(3).joinToString(", ") { "${it.index}h" }
    val night = (p.byHour.drop(22).sum() + p.byHour.take(5).sum()).toDouble() / total
    val weekend = (p.byWeekday[0] + p.byWeekday[6]).toDouble() / total
    val topDay = WEEKDAYS[p.byWeekday.indexOf(p.byWeekday.max())]
    val decadeTotal = p.byDecade.sumOf { it.plays }
    val decades = if (decadeTotal > 0) p.byDecade.joinToString(", ") { "${it.decade}s ${pct(it.plays.toDouble() / decadeTotal)}%" } else ""
    return listOfNotNull(
        "- Horários de pico: $peak; ${pct(night)}% das reproduções entre 22h e 5h",
        "- Dia mais ativo: $topDay; ${pct(weekend)}% das reproduções nos fins de semana",
        decades.takeIf { it.isNotEmpty() }?.let { "- Décadas de lançamento das músicas: $it" },
    ).joinToString("\n")
}

/**
 * Resume o gosto do usuário em texto compacto para o prompt, a partir do que já está no banco
 * (nenhuma requisição ao Spotify).
 */
class TasteBuilder(private val db: Database, private val stats: Stats) {

    fun build(range: Range = Range.D90): TasteProfile {
        val overview = stats.overview(range)
        val sections = mutableListOf<String>()

        val spotifyRanges = TopRange.entries
        val topArtists = spotifyRanges.associateWith { stats.latestTop("artists", it, 15).items }
        val hasSpotifyTop = topArtists.values.any { it.isNotEmpty() }

        if (hasSpotifyTop) {
            sections += "## Artistas favoritos (ranking oficial do Spotify; entre parênteses, os gêneros)\n" +
                spotifyRanges.filter { topArtists.getValue(it).isNotEmpty() }.joinToString("\n") { r ->
                    "- ${r.promptLabel}: " + topArtists.getValue(r).joinToString("; ") { a -> if (a.subtitle.isNotEmpty()) "${a.name} (${a.subtitle})" else a.name }
                }
            val tracks = stats.latestTop("tracks", TopRange.MEDIUM, 25).items
            if (tracks.isNotEmpty()) {
                sections += "## Músicas favoritas (ranking oficial, últimos 6 meses)\n" + tracks.joinToString("; ") { "${it.name} — ${it.subtitle}" }
            }
            val genres = stats.spotifyGenres(TopRange.MEDIUM, 40)
                .sortedWith(compareByDescending<app.tracker.stats.SpotifyGenre> { it.artists }.thenByDescending { it.score })
                .take(12)
            if (genres.isNotEmpty()) {
                sections += "## Gêneros dominantes no top de artistas\n" +
                    genres.joinToString("; ") { "${it.genre} (${it.artists} artista${if (it.artists > 1) "s" else ""})" }
            }
        }

        if (overview.plays > 0) {
            val ta = stats.topArtists(range, 15)
            val tt = stats.topTracks(range, 15)
            val tg = stats.genres(range, 12)
            sections += "## Histórico coletado pelo app (${rangeLabel(range)})\n" +
                "- ${overview.plays} reproduções, ${overview.artists} artistas distintos, ${overview.tracks} músicas distintas, ${Math.round(overview.minutes / 60.0)} horas de escuta\n" +
                "- Artistas mais tocados: " + ta.joinToString("; ") { "${it.name} (${it.plays}x)" } + "\n" +
                "- Músicas mais tocadas: " + tt.joinToString("; ") { "${it.name} — ${it.subtitle} (${it.plays}x)" } +
                (if (tg.isNotEmpty()) "\n- Gêneros mais tocados: " + tg.joinToString("; ") { "${it.genre} (${it.plays})" } else "")
            sections += "## Hábitos de escuta\n" + habitLines(stats.patterns(range))
        }

        val known = LinkedHashSet<String>()
        topArtists.values.flatten().forEach { known += it.name }
        stats.topArtists(Range.ALL, 40).forEach { known += it.name }

        return TasteProfile(sections.joinToString("\n\n"), sections.isNotEmpty(), hasSpotifyTop, overview, known.take(70))
    }

    fun knownTracks(): KnownTracks {
        val ids = HashSet<String>()
        val keys = HashSet<String>()
        fun add(id: String?, name: String?, artist: String?) {
            if (!id.isNullOrEmpty()) ids += id
            if (!name.isNullOrEmpty()) keys += trackKey(name, artist.orEmpty())
        }
        db.query(
            """SELECT DISTINCT p.track_id, p.track_name, pa.artist_name
                 FROM plays p JOIN play_artists pa ON pa.played_at = p.played_at AND pa.track_id = p.track_id AND pa.position = 0""",
        ) { Triple(it.getString(0), it.getString(1), it.getString(2)) }.forEach { (id, name, artist) -> add(id, name, artist) }
        db.query("SELECT DISTINCT item_id, name, subtitle FROM top_snapshots WHERE type = 'tracks'") {
            Triple(it.getString(0), it.getString(1), it.getString(2))
        }.forEach { (id, name, subtitle) -> add(id, name, subtitle?.substringBefore(", ")) }
        return KnownTracks(ids, keys)
    }
}
