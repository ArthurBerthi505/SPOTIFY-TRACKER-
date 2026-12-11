package app.tracker.importer

import app.tracker.core.AppJson
import app.tracker.core.get
import app.tracker.core.int
import app.tracker.core.isoMillis
import app.tracker.core.nameKey
import app.tracker.core.nowIso
import app.tracker.core.parseIsoOrNull
import app.tracker.core.str
import app.tracker.data.Database
import app.tracker.data.lng
import app.tracker.data.str
import java.io.BufferedInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.time.Instant
import java.time.ZoneOffset
import java.util.zip.ZipInputStream
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.DecodeSequenceMode
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeToSequence
import kotlinx.serialization.json.put

/**
 * Importa o "Extended streaming history" que o Spotify entrega por e-mail (pedido em "Baixar seus dados").
 * É um .zip com arquivos Streaming_History_Audio_*.json; cada registro é uma reprodução e traz só NOMES
 * (faixa, artista do álbum, álbum) mais o URI da faixa. Não traz IDs de artista/álbum, capa, ano nem duração.
 *
 * Por isso as linhas importadas entram com IDs provisórios ('imp:a:...' / 'imp:b:...') quando o artista ou álbum
 * ainda não é conhecido; spotify/Enrich.kt troca pelos IDs reais aos poucos (mais ouvidos primeiro).
 *
 * Atenção: os nomes das chaves JSON abaixo vêm do formato conhecido do export; a página pública do Spotify
 * não os lista (remete a um "Read Me First" que acompanha o arquivo). Se algum dia mudarem, o importador
 * recusa o arquivo dizendo quais chaves encontrou, em vez de importar lixo.
 */
class ImportException(message: String, val code: String) : Exception(message)

enum class SkipReason { INVALID, EPISODES, NO_TRACK, SHORT }

data class ImportRow(
    val playedAt: String,
    val trackId: String,
    val trackName: String,
    val artist: String,
    val album: String?,
    val msPlayed: Long,
)

sealed interface Normalized {
    data class Ok(val row: ImportRow) : Normalized
    data class Skip(val reason: SkipReason) : Normalized
}

data class Skipped(val short: Int = 0, val episodes: Int = 0, val noTrack: Int = 0, val invalid: Int = 0)
data class FileResult(val name: String, val rows: Int, val imported: Int, val duplicates: Int)

data class ImportSummary(
    val rows: Int,
    val imported: Int,
    val duplicates: Int,
    val skipped: Skipped,
    val firstPlay: String?,
    val lastPlay: String?,
    val files: List<FileResult>,
)

data class LastImport(val at: String, val imported: Int, val firstPlay: String?, val lastPlay: String?)

data class ImportStatus(
    val plays: Int,
    val firstPlay: String?,
    val lastPlay: String?,
    val artists: Int,
    val pendingArtists: Int,
    val unmatchedArtists: Int,
    val pendingAlbums: Int,
    val unmatchedAlbums: Int,
    val lastImport: LastImport?,
)

private const val MIN_PLAY_MS = 30_000L // o Spotify só conta como reprodução a partir de 30 s
private const val NEAR_MS = 30_000L // folga ao comparar horários com o que a coleta normal já guardou
private const val MAX_ENTRY_BYTES = 400L * 1024 * 1024 // proteção contra zip bomba: nenhum arquivo interno passa disso
private const val PROGRESS_EVERY = 5_000
private val TRACK_URI = Regex("^spotify:track:([A-Za-z0-9]{22})$")
private val AUDIO_FILE = Regex("""(?:^|/)Streaming_History_Audio_[^/]*\.json$""", RegexOption.IGNORE_CASE)
private val ACCOUNT_DATA_FILE = Regex("""(?:^|/)StreamingHistory[^/]*\.json$""", RegexOption.IGNORE_CASE) // "Dados da conta": não serve

private fun JsonElement?.text(): String? = str()?.trim()?.takeIf { it.isNotEmpty() }

/** Transforma um registro do export numa reprodução, ou diz por que ele fica de fora. */
fun normalizeRow(raw: JsonElement?, nowMs: Long = System.currentTimeMillis()): Normalized {
    if (raw !is JsonObject) return Normalized.Skip(SkipReason.INVALID)
    val msPlayed = (raw["ms_played"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.toDoubleOrNull()
    val ts = raw["ts"].str()
    if (ts == null || msPlayed == null || msPlayed.isNaN() || msPlayed.isInfinite() || msPlayed < 0) return Normalized.Skip(SkipReason.INVALID)

    val whenMs = parseIsoOrNull(ts) ?: return Normalized.Skip(SkipReason.INVALID)
    val year = Instant.ofEpochMilli(whenMs).atZone(ZoneOffset.UTC).year
    if (year < 2008 || whenMs > nowMs + 86_400_000L) return Normalized.Skip(SkipReason.INVALID)

    val match = TRACK_URI.matchEntire(raw["spotify_track_uri"].str().orEmpty())
    if (match == null) {
        val isEpisode = listOf("spotify_episode_uri", "episode_name", "audiobook_uri", "audiobook_title").any { !raw[it].str().isNullOrEmpty() }
        return Normalized.Skip(if (isEpisode) SkipReason.EPISODES else SkipReason.NO_TRACK) // arquivo local / registro sem faixa
    }
    if (msPlayed < MIN_PLAY_MS) return Normalized.Skip(SkipReason.SHORT)
    val trackName = raw["master_metadata_track_name"].text() ?: return Normalized.Skip(SkipReason.INVALID)

    return Normalized.Ok(
        ImportRow(
            playedAt = isoMillis(whenMs),
            trackId = match.groupValues[1],
            trackName = trackName,
            artist = raw["master_metadata_album_artist_name"].text() ?: "Artista desconhecido",
            album = raw["master_metadata_album_album_name"].text(),
            msPlayed = Math.round(msPlayed),
        ),
    )
}

/** Recusa o arquivo (com explicação) se os registros não têm cara do histórico estendido. */
private fun assertRecognizable(sample: JsonObject, name: String) {
    val looksExtended = "ts" in sample && ("spotify_track_uri" in sample || "spotify_episode_uri" in sample || "master_metadata_track_name" in sample)
    if (looksExtended) return
    if ("endTime" in sample && "trackName" in sample) {
        throw ImportException(
            "Este é o histórico simples de “Dados da conta” (cobre só 1 ano e não traz o identificador das músicas). " +
                "Peça o “Histórico de streaming estendido” ao Spotify.",
            "wrong_export",
        )
    }
    throw ImportException(
        "Não reconheci o formato de “$name”. Esperava registros com “ts” e “spotify_track_uri”; encontrei: " +
            "${sample.keys.take(12).joinToString(", ").ifEmpty { "(vazio)" }}.",
        "unrecognized_format",
    )
}

/** Limita o tamanho lido de cada arquivo do zip e nunca fecha o zip por baixo. */
private class EntryStream(input: InputStream, private val name: String) : FilterInputStream(input) {
    private var count = 0L

    private fun bump(n: Int) {
        count += n
        if (count > MAX_ENTRY_BYTES) throw ImportException("O arquivo “$name” dentro do zip é grande demais.", "too_big")
    }

    override fun read(): Int = super.read().also { if (it >= 0) bump(1) }
    override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) bump(it) }
    override fun close() = Unit
}

/** Descarta o marcador de ordem de bytes (BOM) do início de um arquivo UTF-8, se houver. */
private fun withoutBom(input: InputStream): InputStream {
    val stream = if (input.markSupported()) input else BufferedInputStream(input)
    stream.mark(3)
    val head = ByteArray(3)
    var n = 0
    while (n < 3) {
        val r = stream.read(head, n, 3 - n)
        if (r < 0) break
        n += r
    }
    val bom = n == 3 && head[0] == 0xEF.toByte() && head[1] == 0xBB.toByte() && head[2] == 0xBF.toByte()
    if (!bom) stream.reset()
    return stream
}

private class Tally {
    var rows = 0
    var imported = 0
    var duplicates = 0
    var short = 0
    var episodes = 0
    var noTrack = 0
    var invalid = 0
    var firstPlay: String? = null
    var lastPlay: String? = null

    fun skip(reason: SkipReason) {
        when (reason) {
            SkipReason.SHORT -> short++
            SkipReason.EPISODES -> episodes++
            SkipReason.NO_TRACK -> noTrack++
            SkipReason.INVALID -> invalid++
        }
    }

    fun played(at: String) {
        if (firstPlay == null || at < firstPlay!!) firstPlay = at
        if (lastPlay == null || at > lastPlay!!) lastPlay = at
    }
}

private class Meta(
    val artistId: String,
    val artistName: String,
    val albumId: String?,
    val albumName: String?,
    val albumImage: String?,
    val albumYear: Int?,
)

private class AlbumInfo(val id: String, val image: String?, val year: Int?)

/** O que já sabemos (IDs reais vindos da API), para ligar as linhas importadas a eles em vez de criar duplicatas. */
private class Known(
    val artists: Map<String, String>, // nameKey(artista) -> id real
    val albums: Map<String, AlbumInfo>, // "artista|álbum" -> álbum real
    val apiFirst: String?, // período coberto pela coleta normal: fora dele não há com o que duplicar
    val apiLast: String?,
) {
    val tracks = HashMap<String, Meta>()
}

class HistoryImporter(private val db: Database) {

    private fun loadKnown(): Known {
        val artists = HashMap<String, String>()
        fun remember(id: String, name: String) {
            val key = nameKey(name)
            if (key.isNotEmpty() && key !in artists) artists[key] = id
        }
        db.query("SELECT artist_id, MIN(artist_name) FROM play_artists WHERE artist_id NOT LIKE 'imp:%' GROUP BY artist_id") { it.getString(0) to it.getString(1) }
            .forEach { (id, name) -> remember(id, name) }
        db.query("SELECT id, name FROM artists WHERE id NOT LIKE 'imp:%'") { it.getString(0) to it.getString(1) }
            .forEach { (id, name) -> remember(id, name) }

        val albums = HashMap<String, AlbumInfo>()
        db.query(
            """SELECT p.album_id, p.album_name, MAX(p.album_image), MAX(p.release_year), pa.artist_name
                 FROM plays p JOIN play_artists pa ON pa.played_at = p.played_at AND pa.track_id = p.track_id AND pa.position = 0
                WHERE p.album_id IS NOT NULL AND p.album_id NOT LIKE 'imp:%' AND p.album_name IS NOT NULL
                GROUP BY p.album_id""",
        ) { arrayOf(it.getString(0), it.getString(1), it.str(2), it.lng(3)?.toString(), it.getString(4)) }
            .forEach { r -> albums["${nameKey(r[4])}|${nameKey(r[1])}"] = AlbumInfo(r[0]!!, r[2], r[3]?.toIntOrNull()) }

        val span = db.one("SELECT MIN(played_at), MAX(played_at) FROM plays WHERE source = 'api'") { it.str(0) to it.str(1) }
        return Known(artists, albums, span?.first, span?.second)
    }

    private class Prior(val albumId: String?, val albumName: String?, val albumImage: String?, val year: Int?, val artistId: String?, val artistName: String?)

    /** Decide artista/álbum de uma faixa: o que já sabemos dela > o que sabemos pelo nome > ID provisório. */
    private fun resolveMeta(r: ImportRow, known: Known): Meta {
        known.tracks[r.trackId]?.let { return it }

        val prior = db.one(
            """SELECT p.album_id, p.album_name, p.album_image, p.release_year, pa.artist_id, pa.artist_name
                 FROM plays p
                 LEFT JOIN play_artists pa ON pa.played_at = p.played_at AND pa.track_id = p.track_id AND pa.position = 0
                WHERE p.track_id = ?
                ORDER BY (p.source = 'api') DESC
                LIMIT 1""",
            r.trackId,
        ) { Prior(it.str(0), it.str(1), it.str(2), it.lng(3)?.toInt(), it.str(4), it.str(5)) }

        val artistName = prior?.artistName ?: r.artist
        val artistId = prior?.artistId ?: known.artists[nameKey(r.artist)] ?: "imp:a:${nameKey(r.artist).take(120)}"

        var albumId: String? = null
        var albumName: String? = r.album
        var image: String? = null
        var year: Int? = null
        if (prior?.albumId != null) {
            albumId = prior.albumId
            albumName = prior.albumName ?: r.album
            image = prior.albumImage
            year = prior.year
        } else if (r.album != null) {
            val key = "${nameKey(artistName)}|${nameKey(r.album)}"
            val hit = known.albums[key]
            albumId = hit?.id ?: "imp:b:${key.take(200)}"
            image = hit?.image
            year = hit?.year
        }
        return Meta(artistId, artistName, albumId, albumName, image, year).also { known.tracks[r.trackId] = it }
    }

    private inner class Session(val known: Known) : AutoCloseable {
        val insPlay = db.prepare(
            """INSERT OR IGNORE INTO plays
                 (played_at, track_id, track_name, album_id, album_name, album_image, release_year, duration_ms, source)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'import')""",
        )
        val insPlayArtist = db.prepare(
            "INSERT OR IGNORE INTO play_artists (played_at, track_id, artist_id, artist_name, position) VALUES (?, ?, ?, ?, 0)",
        )

        override fun close() {
            insPlay.close()
            insPlayArtist.close()
        }
    }

    private fun processRow(raw: JsonElement, s: Session, part: Tally) {
        part.rows++
        val normalized = normalizeRow(raw)
        if (normalized is Normalized.Skip) {
            part.skip(normalized.reason)
            return
        }
        val r = (normalized as Normalized.Ok).row
        // Horário muito próximo de uma reprodução JÁ coletada pela API = é a mesma reprodução. A janela cobre os dois
        // jeitos possíveis de o Spotify carimbar a hora (fim ou início da faixa), com 30 s de folga.
        val at = parseIsoOrNull(r.playedAt)!!
        val lo = isoMillis(at - r.msPlayed - NEAR_MS)
        val hi = isoMillis(at + NEAR_MS)
        val k = s.known
        val overlapsApi = k.apiFirst != null && k.apiLast != null && hi >= k.apiFirst && lo <= k.apiLast
        if (overlapsApi &&
            db.one("SELECT 1 FROM plays WHERE track_id = ? AND played_at BETWEEN ? AND ? AND source = 'api' LIMIT 1", r.trackId, lo, hi) { 1 } != null
        ) {
            part.duplicates++
            return
        }

        val meta = resolveMeta(r, k)
        val changed = s.insPlay.run(r.playedAt, r.trackId, r.trackName, meta.albumId, meta.albumName, meta.albumImage, meta.albumYear, r.msPlayed)
        if (changed == 0) {
            part.duplicates++ // mesma faixa no mesmo instante: já importada antes
            return
        }
        s.insPlayArtist.run(r.playedAt, r.trackId, meta.artistId, meta.artistName)
        part.imported++
        part.played(r.playedAt)
    }

    /** Um arquivo JSON por transação: ou entra inteiro, ou nada (um arquivo corrompido não deixa importação pela metade). */
    private fun importFile(name: String, raw: InputStream, s: Session, total: Tally, onProgress: (Int) -> Unit): FileResult {
        val part = Tally()
        val d = db.raw
        d.beginTransaction()
        try {
            var recognized = false
            val rows = AppJson.decodeToSequence(withoutBom(raw), JsonElement.serializer(), DecodeSequenceMode.ARRAY_WRAPPED)
            for (el in rows) {
                if (!recognized && el is JsonObject) {
                    assertRecognizable(el, name)
                    recognized = true
                }
                processRow(el, s, part)
                if (part.rows % PROGRESS_EVERY == 0) onProgress(total.rows + part.rows)
            }
            d.setTransactionSuccessful()
        } catch (e: SerializationException) {
            throw ImportException("“$name” não é um JSON válido ou não tem a lista de reproduções esperada.", "bad_json")
        } finally {
            d.endTransaction()
        }
        total.rows += part.rows
        total.imported += part.imported
        total.duplicates += part.duplicates
        total.short += part.short
        total.episodes += part.episodes
        total.noTrack += part.noTrack
        total.invalid += part.invalid
        part.firstPlay?.let { total.played(it) }
        part.lastPlay?.let { total.played(it) }
        onProgress(total.rows)
        return FileResult(name, part.rows, part.imported, part.duplicates)
    }

    /**
     * Importa o .zip do Spotify ou um .json solto. É seguro repetir: o que já existe é contado como duplicado.
     * Roda na thread de quem chamar (use Dispatchers.IO); [onProgress] recebe quantos registros já foram lidos.
     */
    fun import(input: InputStream, uploadName: String = "arquivo.json", onProgress: (Int) -> Unit = {}): ImportSummary {
        val buffered = BufferedInputStream(input, 64 * 1024)
        buffered.mark(8)
        val head = ByteArray(4)
        val n = buffered.read(head)
        buffered.reset()
        val isZip = n == 4 && head[0] == 0x50.toByte() && head[1] == 0x4B.toByte() && head[2] == 0x03.toByte() && head[3] == 0x04.toByte()

        val total = Tally()
        val files = ArrayList<FileResult>()
        fun readEverything() = Session(loadKnown()).use { session ->
            if (isZip) {
                var sawAudio = false
                var sawAccountData = false
                try {
                    ZipInputStream(buffered).use { zip ->
                        while (true) {
                            val entry = zip.nextEntry ?: break
                            val path = entry.name
                            if (entry.isDirectory || path.contains("__MACOSX/")) continue
                            if (ACCOUNT_DATA_FILE.containsMatchIn(path)) sawAccountData = true
                            if (!AUDIO_FILE.containsMatchIn(path)) continue
                            sawAudio = true
                            files += importFile(path.substringAfterLast('/'), EntryStream(zip, path), session, total, onProgress)
                        }
                    }
                } catch (e: java.io.IOException) {
                    // ZipException (inválido) ou EOFException (truncado): o download do zip provavelmente não terminou.
                    throw ImportException("Não consegui abrir o .zip: o arquivo parece corrompido ou incompleto.", "bad_zip")
                }
                if (!sawAudio) {
                    throw ImportException(
                        if (sawAccountData) {
                            "Este zip é o histórico simples de “Dados da conta” (1 ano, sem identificador das músicas). Peça o “Histórico de streaming estendido” ao Spotify."
                        } else {
                            "Não encontrei arquivos Streaming_History_Audio_*.json dentro do zip. É o “Histórico de streaming estendido”?"
                        },
                        if (sawAccountData) "wrong_export" else "no_files",
                    )
                }
            } else {
                files += importFile(uploadName, buffered, session, total, onProgress)
            }
        }

        try {
            readEverything()
        } catch (e: ImportException) {
            // Cada arquivo é uma transação: os que já terminaram antes do erro ficaram guardados. Diz isso em vez de
            // parecer que nada entrou (reenviar é seguro, o que já existe conta como duplicado).
            if (total.imported == 0) throw e
            throw ImportException(
                "${e.message} Os ${total.imported} registros dos arquivos anteriores já foram guardados; pode enviar o arquivo de novo, o que já entrou não duplica.",
                e.code,
            )
        } finally {
            // Roda também quando o zip falha no meio: o que entrou precisa invalidar as análises e constar como importação.
            if (total.imported > 0) recordImport(total)
        }
        return ImportSummary(
            rows = total.rows,
            imported = total.imported,
            duplicates = total.duplicates,
            skipped = Skipped(total.short, total.episodes, total.noTrack, total.invalid),
            firstPlay = total.firstPlay,
            lastPlay = total.lastPlay,
            files = files,
        )
    }

    private fun recordImport(total: Tally) {
        db.exec("DELETE FROM kv WHERE key LIKE 'analysis:%'") // as análises guardadas não incluem o que acabou de entrar
        db.setKv(
            "last_import",
            buildJsonObject {
                put("at", nowIso())
                put("imported", total.imported)
                put("firstPlay", total.firstPlay)
                put("lastPlay", total.lastPlay)
            }.toString(),
        )
    }

    fun status(): ImportStatus {
        val row = db.one("SELECT COUNT(*), MIN(played_at), MAX(played_at) FROM plays WHERE source = 'import'") { Triple(it.getInt(0), it.str(1), it.str(2)) }!!
        // "pendente" = ainda vai ser tentado; "não encontrado" = já foi tentado e o Spotify não devolveu correspondência
        // (a marca fica em `artists` / `enrich_skip`). Separar evita a tela dizer "faltam N" para sempre.
        fun artistsBy(marked: Boolean) = db.count(
            """SELECT COUNT(DISTINCT pa.artist_id) FROM play_artists pa LEFT JOIN artists a ON a.id = pa.artist_id
                WHERE pa.artist_id LIKE 'imp:a:%' AND a.id IS ${if (marked) "NOT NULL" else "NULL"}""",
        )
        fun albumsBy(marked: Boolean) = db.count(
            """SELECT COUNT(DISTINCT p.album_id) FROM plays p LEFT JOIN enrich_skip s ON s.id = p.album_id
                WHERE p.album_id LIKE 'imp:b:%' AND s.id IS ${if (marked) "NOT NULL" else "NULL"}""",
        )
        val artists = db.count(
            """SELECT COUNT(DISTINCT pa.artist_id) FROM play_artists pa
                 JOIN plays p ON p.played_at = pa.played_at AND p.track_id = pa.track_id WHERE p.source = 'import'""",
        )
        val last = runCatching { AppJson.parseToJsonElement(db.getKv("last_import") ?: "null") }.getOrNull()
        val lastImport = last?.takeIf { it is JsonObject }?.let {
            LastImport(it["at"].str().orEmpty(), it["imported"].int() ?: 0, it["firstPlay"].str(), it["lastPlay"].str())
        }
        return ImportStatus(
            plays = row.first,
            firstPlay = row.second,
            lastPlay = row.third,
            artists = artists,
            pendingArtists = artistsBy(false),
            unmatchedArtists = artistsBy(true),
            pendingAlbums = albumsBy(false),
            unmatchedAlbums = albumsBy(true),
            lastImport = lastImport,
        )
    }

    /** Remove só o que foi importado; o que a coleta normal guardou fica intacto. */
    fun clear(): Int = db.transaction {
        val removed = db.exec("DELETE FROM plays WHERE source = 'import'") // play_artists sai junto (ON DELETE CASCADE)
        db.exec("DELETE FROM artist_genres WHERE artist_id LIKE 'imp:%'")
        db.exec("DELETE FROM artists WHERE id LIKE 'imp:%'")
        db.exec("DELETE FROM enrich_skip WHERE id LIKE 'imp:%'")
        db.exec("DELETE FROM kv WHERE key = 'last_import' OR key LIKE 'analysis:%'")
        removed
    }
}
