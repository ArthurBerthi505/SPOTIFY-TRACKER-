package app.tracker

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.tracker.core.Range
import app.tracker.core.TopRange
import app.tracker.core.isoMillis
import app.tracker.data.Database
import app.tracker.data.MemorySecrets
import app.tracker.data.MemorySettings
import app.tracker.data.SecretKeys
import app.tracker.importer.HistoryImporter
import app.tracker.spotify.Enricher
import app.tracker.spotify.NotAuthenticatedException
import app.tracker.spotify.SpotifyAuth
import app.tracker.spotify.SpotifyClient
import app.tracker.spotify.SyncManager
import app.tracker.stats.Granularity
import app.tracker.stats.Stats
import java.io.ByteArrayInputStream
import java.util.TimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

private fun trackJson(id: String, name: String, albumId: String, album: String, vararg artists: Pair<String, String>) =
    """{"id":"$id","name":"$name","duration_ms":200000,"album":{"id":"$albumId","name":"$album","release_date":"2019-05-01",""" +
        """"images":[{"url":"http://img/$albumId.png","width":300,"height":300}]},""" +
        """"artists":[${artists.joinToString(",") { """{"id":"${it.first}","name":"${it.second}"}""" }}]}"""

private fun artistJson(id: String, name: String, vararg genres: String) =
    """{"id":"$id","name":"$name","genres":[${genres.joinToString(",") { "\"$it\"" }}],"images":[{"url":"http://img/$id.png","width":320,"height":320}]}"""

private val EMPTY_ITEMS = """{"items":[]}"""

/** Tudo montado como no app, com um Spotify falso no lugar da rede. */
private class Env {
    val db: Database = TestEnv.memoryDb()
    val secrets = MemorySecrets()
    val settings = MemorySettings(clientId = "cid")
    val fake = FakeSpotify()
    private val http = fake.client()
    val auth = SpotifyAuth(db, secrets, settings, http)
    val spotify = SpotifyClient(auth, http, sleep = {})
    val enricher = Enricher(db, spotify)
    val sync = SyncManager(db, spotify, enricher, auth)
    val stats = Stats(db)

    fun login() {
        secrets.put(SecretKeys.SPOTIFY_ACCESS, "tok")
        secrets.put(SecretKeys.SPOTIFY_REFRESH, "refresh")
        secrets.put(SecretKeys.SPOTIFY_EXPIRES, (System.currentTimeMillis() + 3_600_000).toString())
    }

    fun close() = db.close()
}

@RunWith(AndroidJUnit4::class)
class SyncTest {
    private lateinit var env: Env

    @Before
    fun setUp() {
        env = Env().also { it.login() }
    }

    @After
    fun tearDown() = env.close()

    private fun routesForSync() {
        env.fake.on("GET /v1/me/player/recently-played") {
            200 to """{"items":[
              {"played_at":"2026-12-10T09:00:00.000Z","track":${trackJson("TRK1", "Song A", "AL1", "Album One", "AR1" to "Artist One")}},
              {"played_at":"2026-12-10T09:05:00.000Z","track":${trackJson("TRK2", "Song B", "AL1", "Album One", "AR1" to "Artist One", "AR2" to "Artist Two")}},
              {"played_at":"2026-12-10T09:10:00.000Z","track":${trackJson("TRK1", "Song A", "AL1", "Album One", "AR1" to "Artist One")}},
              {"played_at":"2026-12-10T09:15:00.000Z","track":{"id":null,"name":"Arquivo local","artists":[],"album":{}}},
              {"played_at":"2026-12-10T09:20:00.000Z","track":${trackJson("TRK3", "Song C", "AL2", "Album Two", "AR3" to "Artist Three")}}
            ]}"""
        }
        env.fake.on("GET /v1/me/top/artists") {
            200 to """{"items":[${artistJson("AR1", "Artist One", "indie rock", "dream pop")},${artistJson("AR2", "Artist Two", "shoegaze")}]}"""
        }
        env.fake.on("GET /v1/me/top/tracks") {
            200 to """{"items":[${trackJson("TRK1", "Song A", "AL1", "Album One", "AR1" to "Artist One")},${trackJson("TRK2", "Song B", "AL1", "Album One", "AR1" to "Artist One")}]}"""
        }
        env.fake.on("GET /v1/artists/.*") { req ->
            val id = req.url.pathSegments.last()
            200 to artistJson(id, "Artist " + id.removePrefix("AR"), "indie rock")
        }
    }

    @Test
    fun coleta_guardaTudo_incluindoGenerosETopDoSpotify() = runBlocking {
        routesForSync()

        val s = env.sync.runSync()

        assertEquals(emptyList<String>(), s.errors)
        assertEquals("o arquivo local, sem id, não conta", 4, s.newPlays)
        assertTrue(s.snapshot)
        assertEquals("só o artista que não veio no top é buscado", 1, s.artistsFetched)
        assertEquals(4, env.db.count("SELECT COUNT(*) FROM plays"))
        assertEquals(5, env.db.count("SELECT COUNT(*) FROM play_artists"))
        assertEquals(setOf("AR1", "AR2", "AR3"), env.db.query("SELECT id FROM artists") { it.getString(0) }.toSet())
        assertEquals(4, env.db.count("SELECT COUNT(*) FROM artist_genres")) // AR1 ×2, AR2, AR3
        assertEquals(12, env.db.count("SELECT COUNT(*) FROM top_snapshots")) // 2 tipos × 3 janelas × 2 itens
        assertNotNull(env.sync.status().lastSyncAt)
        assertNull(env.sync.status().lastSyncError)

        // O painel lê só do banco local.
        val top = env.stats.topArtists(Range.ALL)
        assertEquals("AR1", top.first().id)
        assertEquals(3, top.first().plays)
        assertEquals("indie rock, dream pop", top.first().subtitle)
        assertEquals(listOf("indie rock" to 4, "dream pop" to 3, "shoegaze" to 1), env.stats.genres(Range.ALL).map { it.genre to it.plays })
        assertEquals(2, env.stats.latestTop("artists", TopRange.MEDIUM).items.size)
        assertEquals(setOf("dream pop", "indie rock", "shoegaze"), env.stats.spotifyGenres(TopRange.MEDIUM).map { it.genre }.toSet())
    }

    @Test
    fun coletarDeNovo_naoDuplicaENaoRefazOTopDoDia() = runBlocking {
        routesForSync()
        env.sync.runSync()

        val again = env.sync.runSync()

        assertEquals(0, again.newPlays)
        assertFalse("o top muda devagar: uma foto por dia", again.snapshot)
        assertEquals(2, env.fake.count("GET /v1/me/player/recently-played"))
        assertEquals(6, env.fake.count("GET /v1/me/top/.*"))
        assertEquals(1, env.fake.count("GET /v1/artists/.*"))
        assertEquals(4, env.db.count("SELECT COUNT(*) FROM plays"))
    }

    @Test
    fun umPassoQueFalha_naoDerrubaOsOutros_eOErroFicaRegistrado() = runBlocking {
        // A primeira rota registrada que casa vence: a que falha entra antes da padrão.
        env.fake.on("GET /v1/me/top/artists") { 500 to """{"error":{"message":"boom"}}""" }
        routesForSync()

        val s = env.sync.runSync()

        assertEquals("as músicas recentes entraram mesmo assim", 4, s.newPlays)
        assertFalse(s.snapshot)
        assertTrue(s.errors.toString(), s.errors.any { it.startsWith("top do Spotify") })
        assertTrue(env.sync.status().lastSyncError!!.contains("top do Spotify"))
    }

    @Test
    fun semLogin_pedeLogin() = runBlocking {
        env.secrets.remove(SecretKeys.SPOTIFY_REFRESH)
        assertFalse(env.sync.isConnected)
        try {
            env.sync.runSync()
            fail("devia ter lançado")
        } catch (e: NotAuthenticatedException) {
            // esperado
        }
    }

    @Test
    fun coletasSimultaneas_compartilhamUmaSoExecucao() = runBlocking {
        env.fake.on("GET /v1/me/player/recently-played") { Thread.sleep(300); 200 to EMPTY_ITEMS }
        env.fake.on("GET /v1/me/top/.*") { 200 to EMPTY_ITEMS }

        val first = async(Dispatchers.Default) { env.sync.runSync() }
        while (!env.sync.running.value) delay(5)
        val second = async(Dispatchers.Default) { env.sync.runSync() }
        first.await()
        second.await()

        assertEquals(1, env.fake.count("GET /v1/me/player/recently-played"))
    }

    // --- Histórico importado: ligar nomes aos IDs reais do Spotify ---

    private fun importThreePlays() {
        fun row(day: Int, n: Int) =
            """{"ts":"2020-01-0${day}T10:00:00Z","ms_played":200000,"spotify_track_uri":"spotify:track:${trackId(n)}","master_metadata_track_name":"Faixa $n",""" +
                """"master_metadata_album_artist_name":"Artist One","master_metadata_album_album_name":"Album One"}"""
        val json = "[" + (1..3).joinToString(",") { row(it, it) } + "]"
        assertEquals(3, HistoryImporter(env.db).import(ByteArrayInputStream(json.toByteArray()), "h.json").imported)
    }

    @Test
    fun importado_ganhaIdsReaisCapaAnoEGeneros_comUmaRequisicaoPorArtista() = runBlocking {
        env.fake.on("GET /v1/me/player/recently-played") { 200 to EMPTY_ITEMS }
        env.fake.on("GET /v1/me/top/.*") { 200 to EMPTY_ITEMS }
        env.fake.on("GET /v1/tracks/.*") { req -> 200 to trackJson(req.url.pathSegments.last(), "Faixa", "AL1", "Album One", "AR1" to "Artist One") }
        env.fake.on("GET /v1/artists/.*") { req -> 200 to artistJson(req.url.pathSegments.last(), "Artist One", "indie rock") }
        importThreePlays()
        assertEquals(1, HistoryImporter(env.db).status().pendingArtists)
        assertEquals(1, HistoryImporter(env.db).status().pendingAlbums)

        val s = env.sync.runSync()

        assertEquals(1, s.artistsResolved)
        assertEquals(1, env.fake.count("GET /v1/tracks/.*"))
        val st = HistoryImporter(env.db).status()
        assertEquals(0, st.pendingArtists)
        assertEquals(0, st.pendingAlbums)
        assertEquals(listOf("AR1"), env.db.query("SELECT DISTINCT artist_id FROM play_artists") { it.getString(0) })
        assertEquals(listOf("AL1"), env.db.query("SELECT DISTINCT album_id FROM plays") { it.getString(0) })
        assertEquals(3, env.db.count("SELECT COUNT(*) FROM plays WHERE album_image = 'http://img/AL1.png' AND release_year = 2019"))
        assertEquals("gêneros buscados na mesma rodada", 1, s.artistsFetched)
        val top = env.stats.topArtists(Range.ALL).first()
        assertEquals("AR1", top.id)
        assertEquals("indie rock", top.subtitle)
    }

    @Test
    fun importado_naoEncontrado_ficaMarcadoENaoGastaRequisicaoDeNovo() = runBlocking {
        env.fake.on("GET /v1/me/player/recently-played") { 200 to EMPTY_ITEMS }
        env.fake.on("GET /v1/me/top/.*") { 200 to EMPTY_ITEMS }
        env.fake.on("GET /v1/tracks/.*") { 404 to """{"error":{"status":404,"message":"Non existing id"}}""" }
        importThreePlays()

        val s = env.sync.runSync()

        assertEquals(emptyList<String>(), s.errors)
        assertEquals(0, s.artistsResolved)
        val st = HistoryImporter(env.db).status()
        assertEquals("já tentado: sai da fila de pendentes", 0, st.pendingArtists)
        assertEquals(1, st.unmatchedArtists)
        assertEquals(1, st.unmatchedAlbums)

        val calls = env.fake.count("GET /v1/tracks/.*")
        env.sync.runSync()
        assertEquals("não repete antes de passar um tempo", calls, env.fake.count("GET /v1/tracks/.*"))
    }
}

@RunWith(AndroidJUnit4::class)
class StatsTest {
    private lateinit var db: Database
    private lateinit var stats: Stats
    private val now = System.currentTimeMillis()
    private val day = 86_400_000L

    @Before
    fun setUp() {
        db = TestEnv.memoryDb()
        stats = Stats(db)
    }

    @After
    fun tearDown() = db.close()

    private fun play(msAgo: Long, track: String, name: String, album: String, artistId: String, artistName: String, year: Int?, vararg extraArtists: Pair<String, String>): String {
        val at = isoMillis(now - msAgo)
        db.exec(
            "INSERT INTO plays (played_at, track_id, track_name, album_id, album_name, album_image, release_year, duration_ms) VALUES (?, ?, ?, ?, ?, ?, ?, 180000)",
            at, track, name, "al-$album", album, "http://img/$album.png", year,
        )
        db.exec("INSERT INTO play_artists (played_at, track_id, artist_id, artist_name, position) VALUES (?, ?, ?, ?, 0)", at, track, artistId, artistName)
        extraArtists.forEachIndexed { i, (id, n) ->
            db.exec("INSERT INTO play_artists (played_at, track_id, artist_id, artist_name, position) VALUES (?, ?, ?, ?, ?)", at, track, id, n, i + 1)
        }
        return at
    }

    private fun seed() {
        play(2 * day, "tA", "Faixa A", "Disco A", "arA", "Artista A", 2019)
        play(3 * day, "tA", "Faixa A", "Disco A", "arA", "Artista A", 2019, "arX" to "Convidado")
        play(4 * day, "tA", "Faixa A", "Disco A", "arA", "Artista A", 2019)
        play(40 * day, "tB", "Faixa B", "Disco B", "arB", "Artista B", 1994)
        play(41 * day, "tB", "Faixa B", "Disco B", "arB", "Artista B", 1994)
        play(400 * day, "tC", "Faixa C", "Disco C", "arC", "Artista C", null)
        db.exec("INSERT INTO artist_genres (artist_id, genre) VALUES ('arA', 'rock'), ('arB', 'jazz'), ('arB', 'bossa nova')")
    }

    @Test
    fun rankingsRespeitamOPeriodo() {
        seed()
        assertEquals(listOf("arA", "arX"), stats.topArtists(Range.D30).map { it.id }.take(2).sorted())
        assertEquals(setOf("arA", "arX", "arB"), stats.topArtists(Range.D90).map { it.id }.toSet())
        assertEquals(setOf("arA", "arX", "arB"), stats.topArtists(Range.Y1).map { it.id }.toSet())
        assertEquals(setOf("arA", "arX", "arB", "arC"), stats.topArtists(Range.ALL).map { it.id }.toSet())
        assertEquals(listOf("tA"), stats.topTracks(Range.D30).map { it.id })
        assertEquals(3, stats.topTracks(Range.D30).first().plays)
        assertEquals("Artista A, Convidado", stats.topTracks(Range.D30).first().subtitle)
        assertEquals(listOf("al-Disco A"), stats.topAlbums(Range.D30).map { it.id })
        assertEquals("Artista A", stats.topAlbums(Range.D30).first().subtitle)
        assertEquals(1, stats.topArtists(Range.ALL).first().rank)
    }

    @Test
    fun visaoGeral() {
        seed()
        val o = stats.overview(Range.ALL)
        assertEquals(6, o.plays)
        assertEquals(3, o.tracks)
        assertEquals(3, o.albums)
        assertEquals(4, o.artists)
        assertEquals(18L, o.minutes) // 6 × 3 min
        assertEquals(3, stats.overview(Range.D30).plays)
        assertNotNull(o.trackingSince)
    }

    @Test
    fun generosVemDaTabelaEContamCadaReproducaoUmaVez() {
        seed()
        assertEquals(listOf("rock" to 3), stats.genres(Range.D30).map { it.genre to it.plays })
        assertEquals(setOf("rock", "jazz", "bossa nova"), stats.genres(Range.ALL).map { it.genre }.toSet())
    }

    @Test
    fun padroes_diaParaPeriodoCurto_mesParaLongo_eDecadas() {
        seed()
        val curto = stats.patterns(Range.D30)
        assertEquals(Granularity.DAY, curto.granularity)
        assertEquals(3, curto.series.size)
        assertEquals(3, curto.series.sumOf { it.plays })
        assertEquals(listOf(3), curto.byDecade.filter { it.decade == 2010 }.map { it.plays })

        val longo = stats.patterns(Range.ALL)
        assertEquals(Granularity.MONTH, longo.granularity)
        assertEquals(6, longo.series.sumOf { it.plays })
        assertEquals("a reprodução sem ano fica fora das décadas", 5, longo.byDecade.sumOf { it.plays })
        assertEquals(listOf(1990, 2010), longo.byDecade.map { it.decade })
        assertEquals(6, longo.byHour.sum())
        assertEquals(6, longo.byWeekday.sum())
    }

    @Test
    fun horaDoDia_usaOFusoDoAparelho() {
        val at = play(2 * day, "tH", "Hora", "Disco H", "arH", "Artista H", 2020)
        val epoch = app.tracker.core.parseIsoOrNull(at)!!
        // Mesma regra do app: o deslocamento atual do fuso, em minutos, aplicado ao horário UTC.
        val offsetMin = TimeZone.getDefault().getOffset(now) / 60_000
        val localMinutes = Math.floorMod(Math.floorDiv(epoch, 60_000L) + offsetMin, 24 * 60L)
        val expectedHour = (localMinutes / 60).toInt()
        assertEquals(1, stats.patterns(Range.D30).byHour[expectedHour])
    }

    @Test
    fun recentes_maisNovoPrimeiro_comTodosOsArtistas() {
        seed()
        val recent = stats.recent(2)
        assertEquals(2, recent.size)
        assertEquals("Faixa A", recent[0].name)
        assertEquals("Artista A, Convidado", recent[1].artists)
        assertTrue(recent[0].playedAt > recent[1].playedAt)
    }

    @Test
    fun bancoVazio_naoQuebra() {
        assertEquals(0, stats.overview(Range.ALL).plays)
        assertEquals(emptyList<Any>(), stats.topArtists(Range.ALL))
        assertEquals(24, stats.patterns(Range.ALL).byHour.size)
        assertEquals(emptyList<Any>(), stats.recent())
        assertNull(stats.latestTop("artists", TopRange.SHORT).takenAt)
    }
}
