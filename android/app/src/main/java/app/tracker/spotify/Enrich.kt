package app.tracker.spotify

import app.tracker.core.get
import app.tracker.core.int
import app.tracker.core.list
import app.tracker.core.mapPool
import app.tracker.core.nameKey
import app.tracker.core.pickImage
import app.tracker.core.str
import app.tracker.data.Database
import kotlinx.serialization.json.JsonElement

/**
 * Troca os IDs provisórios das reproduções importadas ('imp:a:...' artista, 'imp:b:...' álbum) pelos IDs reais.
 *
 * O histórico estendido só traz nomes. Para cada artista pendente (os MAIS OUVIDOS primeiro) pegamos a faixa
 * dele que mais tocou e consultamos GET /tracks/{id}: a resposta traz os IDs reais de artista e álbum, a capa
 * e a data de lançamento. Uma requisição por artista, não por faixa. Com o ID real, os gêneros vêm pelo
 * caminho de sempre (fillArtistGenres) e o artista se junta ao que a coleta normal já conhecia.
 */
class Enricher(private val db: Database, private val spotify: SpotifyClient) {

    /** Faixa removida do catálogo (404) ou id inválido (400) não é erro da rodada: o item só fica sem identificar. */
    private suspend fun fetchTrack(trackId: String?): JsonElement? {
        if (trackId == null) return null
        return try {
            spotify.get("/tracks/$trackId")
        } catch (e: SpotifyException) {
            if (e.status == 404 || e.status == 400) null else throw e
        }
    }

    /** O álbum inteiro migra junto (todas as faixas dele), para o ranking de álbuns não se dividir em dois. */
    private fun migrateAlbum(syntheticId: String, album: JsonElement?) {
        val id = album["id"].str() ?: return
        val year = album["release_date"].str()?.take(4)?.toIntOrNull()
        db.exec(
            "UPDATE plays SET album_id = ?, album_image = COALESCE(?, album_image), release_year = COALESCE(release_year, ?) WHERE album_id = ?",
            id, pickImage(album["images"]), year, syntheticId,
        )
    }

    private fun applyMatch(syntheticId: String, realId: String, track: JsonElement?) {
        db.transaction {
            db.exec("UPDATE OR IGNORE play_artists SET artist_id = ? WHERE artist_id = ?", realId, syntheticId)
            db.exec("DELETE FROM play_artists WHERE artist_id = ?", syntheticId) // sobras que já existiam com o ID real

            val trackId = track["id"].str()
            val synthAlbum = trackId?.let {
                db.one("SELECT album_id FROM plays WHERE track_id = ? AND album_id LIKE 'imp:b:%' LIMIT 1", it) { c -> c.getString(0) }
            }
            if (synthAlbum != null && track["album"]["id"].str() != null) migrateAlbum(synthAlbum, track["album"])
        }
    }

    /** @return quantos artistas ganharam ID real nesta rodada */
    suspend fun resolveImportedArtists(max: Int = ENRICH_PER_SYNC): Int {
        val pending = db.query(
            """SELECT pa.artist_id, MIN(pa.artist_name), COUNT(*) AS plays
                 FROM play_artists pa LEFT JOIN artists a ON a.id = pa.artist_id
                WHERE pa.artist_id LIKE 'imp:a:%' AND (a.id IS NULL OR a.fetched_at < ?)
                GROUP BY pa.artist_id
                ORDER BY plays DESC, pa.artist_id
                LIMIT $max""",
            System.currentTimeMillis() - RETRY_MS,
        ) { it.getString(0) to it.getString(1) }

        var resolved = 0
        pending.mapPool(CONCURRENCY) { (id, name) ->
            val trackId = db.one(
                "SELECT track_id FROM play_artists WHERE artist_id = ? GROUP BY track_id ORDER BY COUNT(*) DESC, track_id LIMIT 1",
                id,
            ) { it.getString(0) }
            val track = fetchTrack(trackId)

            // O export traz o artista DO ÁLBUM; a faixa pode listá-lo entre os artistas ou só no álbum.
            val wanted = nameKey(name)
            val candidates = track["artists"].list() + track["album"]["artists"].list()
            val hit = candidates.firstOrNull { it["id"].str() != null && nameKey(it["name"].str()) == wanted }

            if (hit != null) {
                applyMatch(id, hit["id"].str()!!, track)
                synchronized(this) { resolved++ }
            } else {
                // Sem match: segue provisório e não gasta requisição de novo por um tempo.
                db.exec("INSERT OR REPLACE INTO artists (id, name, genres, image_url, fetched_at) VALUES (?, ?, '[]', NULL, ?)", id, name, System.currentTimeMillis())
            }
        }
        return resolved
    }

    /**
     * Os álbuns que sobraram com ID provisório (o passo dos artistas só resolve o álbum da faixa que consultou).
     * Dá capa e ano aos demais: sem isso, "Músicas mais ouvidas" fica sem capa e o gráfico de décadas, incompleto.
     * @return quantos álbuns ganharam ID real nesta rodada
     */
    suspend fun resolveImportedAlbums(max: Int = ALBUMS_PER_SYNC): Int {
        val pending = db.query(
            """SELECT p.album_id, COUNT(*) AS plays
                 FROM plays p LEFT JOIN enrich_skip s ON s.id = p.album_id
                WHERE p.album_id LIKE 'imp:b:%' AND (s.id IS NULL OR s.tried_at < ?)
                GROUP BY p.album_id
                ORDER BY plays DESC, p.album_id
                LIMIT $max""",
            System.currentTimeMillis() - RETRY_MS,
        ) { it.getString(0) }

        var resolved = 0
        pending.mapPool(CONCURRENCY) { id ->
            val trackId = db.one(
                "SELECT track_id FROM plays WHERE album_id = ? GROUP BY track_id ORDER BY COUNT(*) DESC, track_id LIMIT 1",
                id,
            ) { it.getString(0) }
            val track = fetchTrack(trackId)
            if (track["album"]["id"].str() != null) {
                db.transaction { migrateAlbum(id, track["album"]) }
                synchronized(this) { resolved++ }
            } else {
                db.exec("INSERT OR REPLACE INTO enrich_skip (id, tried_at) VALUES (?, ?)", id, System.currentTimeMillis())
            }
        }
        return resolved
    }

    companion object {
        const val ENRICH_PER_SYNC = 40 // o Spotify não publica o rate limit do modo Development: vamos devagar
        const val ALBUMS_PER_SYNC = 30
        const val CONCURRENCY = 2
        const val RETRY_MS = 14 * 86_400_000L // o que não deu match é tentado de novo só depois de um tempo
    }
}
