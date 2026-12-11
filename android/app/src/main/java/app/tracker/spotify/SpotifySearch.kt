package app.tracker.spotify

import app.tracker.core.get
import app.tracker.core.list
import app.tracker.core.mapPool
import app.tracker.core.normalizeTitle
import app.tracker.core.pickImage
import app.tracker.core.primaryArtist
import app.tracker.core.str
import app.tracker.core.long
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Uma faixa confirmada no Spotify. */
data class FoundTrack(
    val id: String,
    val uri: String,
    val title: String,
    val artistList: List<String>,
    val album: String,
    val image: String?,
    val durationMs: Long?,
) {
    val artists: String get() = artistList.joinToString(", ")
}

data class Candidate(val title: String, val artist: String)

// Versões que quase nunca são o que a pessoa quer numa playlist (a menos que peça).
private val ALT_VERSION = Regex("""\b(live|ao vivo|remix|karaoke|karaokê|instrumental|acoustic|acústic[oa]|cover|tribute|8d|sped up|slowed|nightcore)\b""", RegexOption.IGNORE_CASE)

/**
 * Escolhe, entre os resultados da busca, a faixa que corresponde ao que o Claude sugeriu.
 * É a barreira contra músicas inventadas: exige o mesmo artista E um título parecido.
 */
fun pickBest(items: List<JsonElement>, title: String, artist: String): JsonElement? {
    val wantedTitle = normalizeTitle(title)
    val wantedArtist = normalizeTitle(primaryArtist(artist))
    if (wantedTitle.isEmpty() || wantedArtist.isEmpty()) return null

    var best: JsonElement? = null
    var bestScore = 0.0
    for (item in items) {
        val names = item["artists"].list().mapNotNull { normalizeTitle(it["name"].str()).takeIf { n -> n.length >= 2 } }
        if (names.none { it == wantedArtist || it.contains(wantedArtist) || wantedArtist.contains(it) }) continue

        val name = item["name"].str().orEmpty()
        val got = normalizeTitle(name)
        var score = when {
            got == wantedTitle -> 3.0
            got.startsWith(wantedTitle) || wantedTitle.startsWith(got) -> 2.0
            minOf(got.length, wantedTitle.length) >= 4 && (got.contains(wantedTitle) || wantedTitle.contains(got)) -> 1.0
            else -> 0.0
        }
        if (score == 0.0) continue
        if (ALT_VERSION.containsMatchIn(name) && !ALT_VERSION.containsMatchIn(title)) score -= 1.5
        if (score > bestScore) {
            best = item
            bestScore = score
        }
    }
    return best
}

private fun clean(s: String) = s.replace(Regex("""["']"""), " ").replace(Regex("""\s+"""), " ").trim()

class SpotifySearch(private val spotify: SpotifyClient) {

    private suspend fun search(q: String): List<JsonElement> {
        // O Spotify reduziu o limite do /search para 10 (padrão 5) em fev/2026.
        val data = spotify.get("/search", mapOf("q" to q, "type" to "track", "limit" to 5))
        return data["tracks"]["items"].list()
    }

    private fun toTrack(item: JsonElement) = FoundTrack(
        id = item["id"].str().orEmpty(),
        uri = item["uri"].str().orEmpty(),
        title = item["name"].str().orEmpty(),
        artistList = item["artists"].list().mapNotNull { it["name"].str() },
        album = item["album"]["name"].str().orEmpty(),
        image = pickImage(item["album"]["images"]),
        durationMs = item["duration_ms"].long(),
    )

    /** Procura uma faixa no Spotify; null se não existir (ou não for confiável). */
    suspend fun findTrack(title: String, artist: String): FoundTrack? {
        val main = clean(primaryArtist(artist))
        var item = pickBest(search("track:\"${clean(title)}\" artist:\"$main\""), title, artist)
        if (item == null) item = pickBest(search("${clean(title)} $main"), title, artist)
        return item?.let(::toTrack)
    }

    /** Resolve vários candidatos com poucas chamadas simultâneas (o rate limit do Spotify é apertado). */
    suspend fun resolveTracks(candidates: List<Candidate>, concurrency: Int = 4): List<FoundTrack?> =
        candidates.mapPool(concurrency) { c ->
            try {
                findTrack(c.title, c.artist)
            } catch (e: SpotifyException) {
                // Uma busca ruim não derruba a playlist inteira; limite estourado e login caído sim.
                if (e.status == 400 || e.status == 404) null else throw e
            }
        }

    private var savedAt = 0L
    private var savedIds: Set<String> = emptySet()

    /** IDs das músicas salvas na biblioteca (até 1000 mais recentes), com cache de 10 min. */
    suspend fun savedTrackIds(maxPages: Int = 20): Set<String> {
        if (System.currentTimeMillis() - savedAt < 10 * 60_000L) return savedIds
        val ids = HashSet<String>()
        var path = "/me/tracks"
        var query: Map<String, Any?> = mapOf("limit" to 50)
        for (page in 0 until maxPages) {
            val data = spotify.get(path, query)
            data["items"].list().forEach { it["track"]["id"].str()?.let(ids::add) }
            path = data["next"].str() ?: break
            query = emptyMap()
        }
        savedAt = System.currentTimeMillis()
        savedIds = ids
        return ids
    }
}

private val TRACK_URI = Regex("^spotify:track:[A-Za-z0-9]{22}$")

data class CreatedPlaylist(val id: String, val name: String, val url: String?, val count: Int, val isPublic: Boolean)

/** Cria uma playlist na conta do usuário e adiciona as faixas (em lotes de 100). */
class PlaylistCreator(private val spotify: SpotifyClient) {
    suspend fun create(name: String, description: String, uris: List<String>, isPublic: Boolean): CreatedPlaylist {
        val title = name.trim().take(100)
        require(title.isNotEmpty()) { "Dê um nome à playlist." }
        require(uris.isNotEmpty()) { "A playlist precisa de ao menos uma faixa." }
        require(uris.size <= 100 && uris.all { TRACK_URI.matches(it) }) { "Lista de faixas inválida." }
        val unique = uris.distinct()

        // POST /me/playlists e POST /playlists/{id}/items: os caminhos vigentes após fev/2026.
        val body: JsonObject = buildJsonObject {
            put("name", title)
            put("description", description.take(300))
            put("public", isPublic)
        }
        val playlist = spotify.post("/me/playlists", body)
        val id = playlist["id"].str() ?: error("O Spotify não devolveu o id da playlist.")
        unique.chunked(100).forEach { chunk ->
            spotify.post("/playlists/$id/items", buildJsonObject { put("uris", buildJsonArray { chunk.forEach { add(JsonPrimitive(it)) } }) })
        }
        return CreatedPlaylist(id, playlist["name"].str() ?: title, playlist["external_urls"]["spotify"].str(), unique.size, isPublic)
    }
}
