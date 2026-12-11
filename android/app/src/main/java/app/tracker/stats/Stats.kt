package app.tracker.stats

import app.tracker.core.AppJson
import app.tracker.core.Range
import app.tracker.core.TopRange
import app.tracker.core.list
import app.tracker.core.localOffsetModifier
import app.tracker.core.round1
import app.tracker.core.sinceFromRange
import app.tracker.core.str
import app.tracker.data.Database
import app.tracker.data.dbl
import app.tracker.data.str

data class Overview(
    val plays: Int,
    val tracks: Int,
    val albums: Int,
    val artists: Int,
    val minutes: Long,
    val firstPlay: String?,
    val lastPlay: String?,
    val trackingSince: String?,
)

data class RankItem(
    val rank: Int,
    val id: String,
    val name: String,
    val image: String?,
    val subtitle: String,
    val plays: Int,
    val minutes: Double,
)

data class GenreCount(val genre: String, val plays: Int)
data class SpotifyGenre(val genre: String, val score: Int, val artists: Int)
data class TopItem(val rank: Int, val id: String, val name: String, val subtitle: String, val image: String?)
data class TopList(val takenAt: String?, val items: List<TopItem>)
data class SeriesPoint(val key: String, val plays: Int)
data class DecadeCount(val decade: Int, val plays: Int)
data class RecentPlay(val playedAt: String, val id: String, val name: String, val album: String?, val image: String?, val artists: String)

enum class Granularity { DAY, MONTH }

data class Patterns(
    val byHour: List<Int>,
    val byWeekday: List<Int>, // 0 = domingo
    val granularity: Granularity,
    val series: List<SeriesPoint>,
    val byDecade: List<DecadeCount>,
)

/** Tudo é lido do banco local: o painel não gasta requisições do Spotify. */
class Stats(private val db: Database) {

    fun overview(range: Range): Overview {
        val since = sinceFromRange(range)
        val row = db.one(
            """SELECT COUNT(*), COUNT(DISTINCT track_id), COUNT(DISTINCT album_id),
                      COALESCE(SUM(duration_ms), 0) / 60000.0, MIN(played_at), MAX(played_at)
                 FROM plays WHERE played_at >= ?""",
            since,
        ) { listOf(it.getInt(0), it.getInt(1), it.getInt(2), it.getDouble(3), it.str(4), it.str(5)) }!!
        val artists = db.count(
            """SELECT COUNT(DISTINCT pa.artist_id) FROM play_artists pa
                 JOIN plays p ON p.played_at = pa.played_at AND p.track_id = pa.track_id
                WHERE p.played_at >= ?""",
            since,
        )
        val tracking = db.one("SELECT MIN(played_at) FROM plays") { it.str(0) }
        return Overview(
            plays = row[0] as Int,
            tracks = row[1] as Int,
            albums = row[2] as Int,
            artists = artists,
            minutes = Math.round(row[3] as Double),
            firstPlay = row[4] as String?,
            lastPlay = row[5] as String?,
            trackingSince = tracking,
        )
    }

    fun topArtists(range: Range, limit: Int = 20): List<RankItem> =
        db.query(
            """SELECT pa.artist_id, pa.artist_name, a.image_url, a.genres, COUNT(*) AS plays, SUM(p.duration_ms) / 60000.0 AS minutes
                 FROM play_artists pa
                 JOIN plays p ON p.played_at = pa.played_at AND p.track_id = pa.track_id
                 LEFT JOIN artists a ON a.id = pa.artist_id
                WHERE p.played_at >= ?
                GROUP BY pa.artist_id
                ORDER BY plays DESC, minutes DESC, pa.artist_name
                LIMIT ${limit.coerceIn(1, 200)}""",
            sinceFromRange(range),
        ) { c ->
            val genres = runCatching { AppJson.parseToJsonElement(c.str(3) ?: "[]").list().mapNotNull { it.str() } }.getOrDefault(emptyList())
            RankItem(0, c.getString(0), c.getString(1), c.str(2), genres.take(3).joinToString(", "), c.getInt(4), round1(c.dbl(5)))
        }.mapIndexed { i, r -> r.copy(rank = i + 1) }

    fun topTracks(range: Range, limit: Int = 20): List<RankItem> =
        db.query(
            """SELECT track_id, track_name, MAX(album_image), COUNT(*) AS plays, SUM(duration_ms) / 60000.0 AS minutes
                 FROM plays WHERE played_at >= ?
                GROUP BY track_id
                ORDER BY plays DESC, minutes DESC, track_name
                LIMIT ${limit.coerceIn(1, 200)}""",
            sinceFromRange(range),
        ) { c -> RankItem(0, c.getString(0), c.getString(1), c.str(2), "", c.getInt(3), round1(c.dbl(4))) }
            .mapIndexed { i, r -> r.copy(rank = i + 1, subtitle = artistsOfTrack(r.id)) }

    private fun artistsOfTrack(trackId: String): String =
        db.one(
            """SELECT group_concat(artist_name, ', ')
                 FROM (SELECT artist_name FROM play_artists WHERE track_id = ? GROUP BY artist_id ORDER BY MIN(position))""",
            trackId,
        ) { it.str(0) }.orEmpty()

    fun topAlbums(range: Range, limit: Int = 20): List<RankItem> =
        db.query(
            """SELECT album_id, album_name, MAX(album_image), COUNT(*) AS plays, SUM(duration_ms) / 60000.0 AS minutes
                 FROM plays WHERE played_at >= ? AND album_id IS NOT NULL
                GROUP BY album_id
                ORDER BY plays DESC, minutes DESC, album_name
                LIMIT ${limit.coerceIn(1, 200)}""",
            sinceFromRange(range),
        ) { c -> RankItem(0, c.getString(0), c.str(1) ?: "(sem nome)", c.str(2), "", c.getInt(3), round1(c.dbl(4))) }
            .mapIndexed { i, r -> r.copy(rank = i + 1, subtitle = primaryArtistOfAlbum(r.id)) }

    private fun primaryArtistOfAlbum(albumId: String): String =
        db.one(
            """SELECT pa.artist_name FROM play_artists pa
                 JOIN plays p ON p.played_at = pa.played_at AND p.track_id = pa.track_id
                WHERE p.album_id = ? AND pa.position = 0 LIMIT 1""",
            albumId,
        ) { it.str(0) }.orEmpty()

    /** Gêneros do que você realmente ouviu (via histórico coletado). */
    fun genres(range: Range, limit: Int = 15): List<GenreCount> =
        db.query(
            """SELECT ag.genre, COUNT(DISTINCT pa.played_at || '|' || pa.track_id) AS plays
                 FROM play_artists pa
                 JOIN plays p ON p.played_at = pa.played_at AND p.track_id = pa.track_id
                 JOIN artist_genres ag ON ag.artist_id = pa.artist_id
                WHERE p.played_at >= ?
                GROUP BY ag.genre
                ORDER BY plays DESC, ag.genre
                LIMIT ${limit.coerceIn(1, 100)}""",
            sinceFromRange(range),
        ) { GenreCount(it.getString(0), it.getInt(1)) }

    /** Último snapshot do top oficial do Spotify. */
    fun latestTop(type: String, timeRange: TopRange, limit: Int = 50): TopList {
        val takenAt = db.one("SELECT MAX(taken_at) FROM top_snapshots WHERE type = ? AND time_range = ?", type, timeRange.key) { it.str(0) }
            ?: return TopList(null, emptyList())
        val items = db.query(
            """SELECT rank, item_id, name, subtitle, image_url FROM top_snapshots
                WHERE taken_at = ? AND type = ? AND time_range = ?
                ORDER BY rank LIMIT ${limit.coerceIn(1, 50)}""",
            takenAt, type, timeRange.key,
        ) { TopItem(it.getInt(0), it.getString(1), it.getString(2), it.str(3).orEmpty(), it.str(4)) }
        return TopList(takenAt, items)
    }

    /** Gêneros do top de artistas do Spotify, ponderados pela posição (1º vale mais). */
    fun spotifyGenres(timeRange: TopRange, limit: Int = 15): List<SpotifyGenre> {
        val takenAt = db.one("SELECT MAX(taken_at) FROM top_snapshots WHERE type = 'artists' AND time_range = ?", timeRange.key) { it.str(0) }
            ?: return emptyList()
        return db.query(
            """SELECT ag.genre, SUM(51 - t.rank) AS score, COUNT(*) AS artists
                 FROM top_snapshots t
                 JOIN artist_genres ag ON ag.artist_id = t.item_id
                WHERE t.taken_at = ? AND t.type = 'artists' AND t.time_range = ?
                GROUP BY ag.genre
                ORDER BY score DESC, ag.genre
                LIMIT ${limit.coerceIn(1, 100)}""",
            takenAt, timeRange.key,
        ) { SpotifyGenre(it.getString(0), it.getInt(1), it.getInt(2)) }
    }

    /** Quando, e de que época, você escuta. */
    fun patterns(range: Range): Patterns {
        val since = sinceFromRange(range)
        val off = localOffsetModifier()

        val byHour = MutableList(24) { 0 }
        db.query(
            "SELECT CAST(strftime('%H', datetime(played_at, ?)) AS INTEGER), COUNT(*) FROM plays WHERE played_at >= ? GROUP BY 1",
            off, since,
        ) { it.getInt(0) to it.getInt(1) }.forEach { (h, n) -> if (h in 0..23) byHour[h] = n }

        val byWeekday = MutableList(7) { 0 }
        db.query(
            "SELECT CAST(strftime('%w', datetime(played_at, ?)) AS INTEGER), COUNT(*) FROM plays WHERE played_at >= ? GROUP BY 1",
            off, since,
        ) { it.getInt(0) to it.getInt(1) }.forEach { (d, n) -> if (d in 0..6) byWeekday[d] = n }

        // Períodos curtos: um ponto por dia. Longos (1 ano e "tudo", que pode ter anos de histórico importado):
        // um por mês; diário viraria ruído ilegível, e cortar o passado faria o gráfico contradizer o período.
        val monthly = range == Range.Y1 || range == Range.ALL
        val series = db.query(
            """SELECT ${if (monthly) "strftime('%Y-%m', datetime(played_at, ?))" else "date(datetime(played_at, ?))"} AS k, COUNT(*)
                 FROM plays WHERE played_at >= ? GROUP BY k ORDER BY k""",
            off, since,
        ) { SeriesPoint(it.getString(0), it.getInt(1)) }

        val byDecade = db.query(
            """SELECT (release_year / 10) * 10 AS decade, COUNT(*) FROM plays
                WHERE played_at >= ? AND release_year IS NOT NULL GROUP BY decade ORDER BY decade""",
            since,
        ) { DecadeCount(it.getInt(0), it.getInt(1)) }

        return Patterns(byHour, byWeekday, if (monthly) Granularity.MONTH else Granularity.DAY, series, byDecade)
    }

    fun recent(limit: Int = 50): List<RecentPlay> =
        db.query(
            """SELECT p.played_at, p.track_id, p.track_name, p.album_name, p.album_image,
                      (SELECT group_concat(artist_name, ', ')
                         FROM (SELECT artist_name FROM play_artists pa
                                WHERE pa.played_at = p.played_at AND pa.track_id = p.track_id ORDER BY position))
                 FROM plays p ORDER BY p.played_at DESC LIMIT ${limit.coerceIn(1, 500)}""",
        ) { RecentPlay(it.getString(0), it.getString(1), it.getString(2), it.str(3), it.str(4), it.str(5).orEmpty()) }
}
