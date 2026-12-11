package app.tracker.spotify

import app.tracker.core.AppJson
import app.tracker.core.get
import app.tracker.core.list
import app.tracker.core.mapPool
import app.tracker.core.nowIso
import app.tracker.core.pickImage
import app.tracker.core.str
import app.tracker.core.long
import app.tracker.data.Database
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement

data class SyncSummary(
    val newPlays: Int = 0,
    val snapshot: Boolean = false,
    val artistsResolved: Int = 0,
    val albumsResolved: Int = 0,
    val artistsFetched: Int = 0,
    val errors: List<String> = emptyList(),
)

data class SyncStatus(val running: Boolean, val lastSyncAt: String?, val lastSyncError: String?, val totalPlays: Int)

/** Guarda um artista (com os gêneros nas duas formas: JSON para exibir e tabela para consultar). */
fun saveArtist(db: Database, id: String, name: String, genres: List<String>, image: String?) {
    db.transaction {
        // Sem "ON CONFLICT DO UPDATE" (SQLite 3.24+): o app roda em Androids antigos, cujo SQLite é anterior a isso.
        db.exec("INSERT OR IGNORE INTO artists (id, name, genres, image_url, fetched_at) VALUES (?, ?, '[]', NULL, 0)", id, name)
        db.exec(
            "UPDATE artists SET name = ?, genres = ?, image_url = COALESCE(?, image_url), fetched_at = ? WHERE id = ?",
            name, AppJson.encodeToString(ListSerializer(String.serializer()), genres), image, System.currentTimeMillis(), id,
        )
        db.exec("DELETE FROM artist_genres WHERE artist_id = ?", id)
        genres.distinct().forEach { db.exec("INSERT OR IGNORE INTO artist_genres (artist_id, genre) VALUES (?, ?)", id, it) }
    }
}

private fun saveArtist(db: Database, a: JsonElement?) {
    val id = a["id"].str() ?: return
    saveArtist(db, id, a["name"].str() ?: id, a["genres"].list().mapNotNull { it.str() }, pickImage(a["images"]))
}

class SyncManager(
    private val db: Database,
    private val spotify: SpotifyClient,
    private val enricher: Enricher,
    private val auth: SpotifyAuth,
) {
    private val lock = Mutex()
    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running

    @Volatile private var lastSummary: SyncSummary? = null

    /**
     * Guarda as últimas 50 músicas tocadas. O Spotify só devolve essas 50, por isso a coleta precisa rodar
     * periodicamente: o que passar disso entre duas coletas se perde. A chave (played_at, track_id) torna a
     * operação idempotente.
     */
    suspend fun syncRecentlyPlayed(): Int {
        val data = spotify.get("/me/player/recently-played", mapOf("limit" to 50))
        var added = 0
        db.transaction {
            for (item in data["items"].list()) {
                val track = item["track"]
                val trackId = track["id"].str() ?: continue // arquivos locais não têm id
                val playedAt = item["played_at"].str() ?: continue
                val year = track["album"]["release_date"].str()?.take(4)?.toIntOrNull()
                val changed = db.exec(
                    """INSERT OR IGNORE INTO plays
                         (played_at, track_id, track_name, album_id, album_name, album_image, release_year, duration_ms)
                       VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
                    playedAt, trackId, track["name"].str() ?: "", track["album"]["id"].str(), track["album"]["name"].str(),
                    pickImage(track["album"]["images"]), year, track["duration_ms"].long(),
                )
                if (changed > 0) added++
                track["artists"].list().forEachIndexed { i, a ->
                    a["id"].str()?.let { artistId ->
                        db.exec(
                            "INSERT OR IGNORE INTO play_artists (played_at, track_id, artist_id, artist_name, position) VALUES (?, ?, ?, ?, ?)",
                            playedAt, trackId, artistId, a["name"].str() ?: "", i,
                        )
                    }
                }
            }
        }
        return added
    }

    /**
     * Fotografa o top oficial do Spotify (artistas e músicas × 3 janelas de tempo). Uma vez por dia basta: o
     * ranking muda devagar. Aproveita para guardar os gêneros dos artistas do top, que já vêm na resposta.
     */
    suspend fun snapshotTop(force: Boolean = false): Boolean {
        val today = LocalDate.now(ZoneOffset.UTC).toString()
        if (!force && db.getKv("top_snapshot_date") == today) return false

        class Result(val type: String, val range: String, val items: List<JsonElement>)
        val results = buildList {
            for (type in listOf("artists", "tracks")) {
                for (range in TIME_RANGES) {
                    val data = spotify.get("/me/top/$type", mapOf("time_range" to range, "limit" to 50))
                    add(Result(type, range, data["items"].list()))
                }
            }
        }

        val takenAt = nowIso()
        db.transaction {
            for (r in results) {
                r.items.forEachIndexed { i, it ->
                    val isArtists = r.type == "artists"
                    val subtitle = if (isArtists) it["genres"].list().mapNotNull { g -> g.str() }.take(3).joinToString(", ")
                    else it["artists"].list().mapNotNull { a -> a["name"].str() }.joinToString(", ")
                    val image = if (isArtists) pickImage(it["images"]) else pickImage(it["album"]["images"])
                    db.exec(
                        "INSERT OR IGNORE INTO top_snapshots (taken_at, type, time_range, rank, item_id, name, subtitle, image_url) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                        takenAt, r.type, r.range, i + 1, it["id"].str() ?: "", it["name"].str() ?: "", subtitle, image,
                    )
                    if (isArtists) saveArtist(db, it)
                }
            }
        }
        db.setKv("top_snapshot_date", today)
        return true
    }

    /** Busca gênero e foto dos artistas que ainda não temos (ou que estão velhos). */
    suspend fun fillArtistGenres(max: Int = GENRE_FETCH_PER_SYNC): Int {
        val stale = db.query(
            """SELECT pa.artist_id, MIN(pa.artist_name)
                 FROM play_artists pa LEFT JOIN artists a ON a.id = pa.artist_id
                WHERE (a.id IS NULL OR a.fetched_at < ?) AND pa.artist_id NOT LIKE 'imp:%' -- 'imp:' = ainda sem ID do Spotify
                GROUP BY pa.artist_id
                LIMIT $max""",
            System.currentTimeMillis() - ARTIST_TTL_MS,
        ) { it.getString(0) to it.getString(1) }

        var fetched = 0
        stale.mapPool(GENRE_FETCH_CONCURRENCY) { (id, name) ->
            try {
                saveArtist(db, spotify.get("/artists/$id"))
                synchronized(this) { fetched++ }
            } catch (e: SpotifyException) {
                // Artista removido do catálogo: registra vazio para não tentar de novo todo dia.
                if (e.status == 404) saveArtist(db, id, name, emptyList(), null) else throw e
            }
        }
        return fetched
    }

    /** Roda uma coleta completa. Chamadas simultâneas esperam a que já está em andamento e recebem o mesmo resultado. */
    suspend fun runSync(force: Boolean = false): SyncSummary {
        if (lock.isLocked) {
            lock.withLock { }
            return lastSummary ?: SyncSummary()
        }
        return lock.withLock {
            _running.value = true
            try {
                doSync(force).also { lastSummary = it }
            } finally {
                _running.value = false
            }
        }
    }

    private suspend fun doSync(force: Boolean): SyncSummary {
        var summary = SyncSummary()
        val errors = mutableListOf<String>()

        // Um passo que falha não derruba os outros; só o login caído interrompe tudo.
        suspend fun step(label: String, block: suspend () -> Unit) {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: NotAuthenticatedException) {
                throw e
            } catch (e: Exception) {
                errors += "$label: ${e.message}"
            }
        }

        step("músicas recentes") { summary = summary.copy(newPlays = syncRecentlyPlayed()) }
        step("top do Spotify") { summary = summary.copy(snapshot = snapshotTop(force)) }
        // Antes dos gêneros: quem ganhou ID real agora já tem o gênero buscado na mesma rodada.
        step("artistas do histórico importado") { summary = summary.copy(artistsResolved = enricher.resolveImportedArtists()) }
        step("álbuns do histórico importado") { summary = summary.copy(albumsResolved = enricher.resolveImportedAlbums()) }
        step("gêneros dos artistas") { summary = summary.copy(artistsFetched = fillArtistGenres()) }

        db.setKv("last_sync_at", nowIso())
        db.setKv("last_sync_error", errors.joinToString(" | "))
        return summary.copy(errors = errors)
    }

    fun status(): SyncStatus = SyncStatus(
        running = _running.value,
        lastSyncAt = db.getKv("last_sync_at"),
        lastSyncError = db.getKv("last_sync_error")?.takeIf { it.isNotBlank() },
        totalPlays = db.count("SELECT COUNT(*) FROM plays"),
    )

    val isConnected: Boolean get() = auth.status().connected

    private companion object {
        val TIME_RANGES = listOf("short_term", "medium_term", "long_term")
        const val ARTIST_TTL_MS = 30 * 86_400_000L
        const val GENRE_FETCH_PER_SYNC = 40 // limite por rodada, para não estourar o rate limit do modo Development
        const val GENRE_FETCH_CONCURRENCY = 3
    }
}
