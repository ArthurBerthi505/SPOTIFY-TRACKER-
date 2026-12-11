package app.tracker.spotify

import app.tracker.core.AppJson
import app.tracker.core.get
import app.tracker.core.list
import app.tracker.core.str
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

private class StaticToken : TokenSource {
    override suspend fun accessToken(invalid: String?) = "tok"
}

private class CatalogTrack(val id: String, val name: String, val artist: String)

class SpotifySearchTest {
    private val catalog = listOf(
        CatalogTrack("A".repeat(22), "Song A", "Artist1"),
        CatalogTrack("L".repeat(22), "Song A - Live", "Artist1"), // chamariz: versão ao vivo
        CatalogTrack("B".repeat(22), "Song B", "Artist2"),
        CatalogTrack("C".repeat(22), "Song C", "Artist3"),
    )

    private lateinit var server: MockWebServer
    private lateinit var spotify: SpotifyClient
    private lateinit var search: SpotifySearch

    /** Consultas de busca recebidas, na ordem de chegada. */
    private val queries = CopyOnWriteArrayList<String>()
    private val posts = CopyOnWriteArrayList<Pair<String, String>>()

    /** Cada teste pode trocar o comportamento da rota de busca. */
    private var onSearch: (q: String) -> MockResponse? = { null }

    private fun tracksJson(items: List<CatalogTrack>) = buildString {
        append("""{"tracks":{"items":[""")
        append(
            items.joinToString(",") {
                """{"id":"${it.id}","uri":"spotify:track:${it.id}","name":"${it.name}","duration_ms":200000,""" +
                    """"artists":[{"id":"ar-${it.artist}","name":"${it.artist}"}],""" +
                    """"album":{"id":"al-${it.id}","name":"Album","images":[{"url":"http://img/${it.id}.png","width":300,"height":300}]}}"""
            },
        )
        append("]}}")
    }

    private fun ok(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl!!
                return when {
                    url.encodedPath == "/v1/search" -> {
                        val q = url.queryParameter("q")!!
                        queries += q
                        onSearch(q) ?: ok(
                            tracksJson(catalog.filter { q.lowercase().contains(it.name.split(" - ")[0].lowercase()) && q.lowercase().contains(it.artist.lowercase()) }),
                        )
                    }
                    url.encodedPath == "/v1/me/tracks" -> {
                        if (url.queryParameter("offset") == null) {
                            ok("""{"items":[{"track":{"id":"S1"}},{"track":{"id":"S2"}}],"next":"${server.url("/v1/me/tracks?offset=50&limit=50")}"}""")
                        } else {
                            ok("""{"items":[{"track":{"id":"S3"}},{"track":null}],"next":null}""")
                        }
                    }
                    request.method == "POST" && url.encodedPath == "/v1/me/playlists" -> {
                        posts += url.encodedPath to request.body.readUtf8()
                        ok("""{"id":"pl1","name":"Noite de teste","external_urls":{"spotify":"https://open.spotify.com/playlist/pl1"}}""").setResponseCode(201)
                    }
                    request.method == "POST" && url.encodedPath == "/v1/playlists/pl1/items" -> {
                        posts += url.encodedPath to request.body.readUtf8()
                        ok("""{"snapshot_id":"x"}""").setResponseCode(201)
                    }
                    else -> MockResponse().setResponseCode(418).setBody("""{"error":{"message":"inesperado ${request.method} ${url.encodedPath}"}}""")
                }
            }
        }
        server.start()
        spotify = SpotifyClient(StaticToken(), OkHttpClient(), server.url("/v1").toString().trimEnd('/'), sleep = {})
        search = SpotifySearch(spotify)
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    // --- findTrack ---

    @Test
    fun findTrack_confirmaNoSpotify_eFicaComAVersaoDeEstudio() = runTest {
        val t = search.findTrack("Song A", "Artist1")!!
        assertEquals("A".repeat(22), t.id)
        assertEquals("spotify:track:" + "A".repeat(22), t.uri)
        assertEquals("Song A", t.title)
        assertEquals(listOf("Artist1"), t.artistList)
        assertEquals("Album", t.album)
        assertEquals(200_000L, t.durationMs)
        assertNotNull(t.image)
        assertEquals("a primeira consulta, exata, já resolve", 1, queries.size)
        assertEquals("""track:"Song A" artist:"Artist1"""", queries.first())
    }

    @Test
    fun findTrack_musicaInventada_devolveNulo_depoisDeTentarAsDuasBuscas() = runTest {
        assertNull(search.findTrack("Canção Inexistente", "Artista Inventado"))
        assertEquals(2, queries.size)
    }

    @Test
    fun findTrack_seABuscaExataNaoAcha_tentaTextoLivre() = runTest {
        onSearch = { q -> if (q.startsWith("track:")) ok("""{"tracks":{"items":[]}}""") else null }
        val t = search.findTrack("Song B", "Artist2")
        assertEquals("B".repeat(22), t?.id)
        assertEquals(2, queries.size)
        assertEquals("Song B Artist2", queries.last())
    }

    @Test
    fun findTrack_tiraAspasDoTituloAntesDeMontarABusca() = runTest {
        search.findTrack("Song \"A\"", "Artist1")
        // As únicas aspas da consulta são as que a própria busca coloca em volta de cada campo.
        assertEquals("""track:"Song A" artist:"Artist1"""", queries.first())
    }

    // --- resolveTracks (o que o Claude sugeriu → o que existe no Spotify) ---

    @Test
    fun resolveTracks_mantemAOrdemEDevolveCadaFaixaEncontrada() = runTest {
        // A resposta do primeiro item demora mais: ela chega DEPOIS das outras, e mesmo assim tem de ficar na posição 0.
        onSearch = { q ->
            if (q.contains("Song A")) {
                ok(tracksJson(listOf(catalog[0]))).setBodyDelay(300, TimeUnit.MILLISECONDS)
            } else {
                null
            }
        }

        val out = search.resolveTracks(
            listOf(
                Candidate("Song A", "Artist1"),
                Candidate("Canção Inexistente", "Artista Inventado"),
                Candidate("Song B", "Artist2"),
                Candidate("Song C", "Artist3"),
                Candidate("Song B", "Artist2"),
            ),
            concurrency = 3,
        )

        assertEquals(5, out.size)
        assertEquals("A".repeat(22), out[0]?.id)
        assertNull(out[1])
        assertEquals("B".repeat(22), out[2]?.id)
        assertEquals("C".repeat(22), out[3]?.id)
        assertEquals("B".repeat(22), out[4]?.id)
    }

    @Test
    fun resolveTracks_umaBuscaRuim400_naoDerrubaAPlaylist() = runTest {
        onSearch = { q -> if (q.contains("Song B")) MockResponse().setResponseCode(400).setBody("""{"error":{"message":"bad query"}}""") else null }
        val out = search.resolveTracks(listOf(Candidate("Song A", "Artist1"), Candidate("Song B", "Artist2")))
        assertEquals("A".repeat(22), out[0]?.id)
        assertNull(out[1])
    }

    @Test
    fun resolveTracks_erroDeAutorizacaoPropaga() = runTest {
        onSearch = { MockResponse().setResponseCode(403).setBody("""{"error":{"message":"Forbidden"}}""") }
        try {
            search.resolveTracks(listOf(Candidate("Song A", "Artist1")))
            fail("devia ter lançado")
        } catch (e: SpotifyException) {
            assertEquals(403, e.status)
        }
    }

    // --- biblioteca ---

    @Test
    fun savedTrackIds_segueAPaginacaoEGuardaEmCache() = runTest {
        assertEquals(setOf("S1", "S2", "S3"), search.savedTrackIds())
        val after = server.requestCount
        assertEquals("2 páginas", 2, after)
        assertEquals(setOf("S1", "S2", "S3"), search.savedTrackIds())
        assertEquals("a segunda leitura vem do cache de 10 min", after, server.requestCount)
    }

    // --- criação da playlist ---

    private fun uri(c: Char) = "spotify:track:" + c.toString().repeat(22)

    @Test
    fun create_criaPrivadaEAdicionaAsFaixasSemRepetir() = runTest {
        val r = PlaylistCreator(spotify).create("  Noite de teste  ", "Uma playlist.", listOf(uri('A'), uri('B'), uri('A')), isPublic = false)

        assertEquals("pl1", r.id)
        assertEquals(2, r.count)
        assertEquals("https://open.spotify.com/playlist/pl1", r.url)
        assertEquals(false, r.isPublic)

        val (createPath, createBody) = posts[0]
        assertEquals("/v1/me/playlists", createPath)
        val created = AppJson.parseToJsonElement(createBody)
        assertEquals("Noite de teste", created["name"].str())
        assertEquals("Uma playlist.", created["description"].str())
        assertEquals("false", created["public"].toString())

        val (addPath, addBody) = posts[1]
        assertEquals("/v1/playlists/pl1/items", addPath)
        assertEquals(listOf(uri('A'), uri('B')), AppJson.parseToJsonElement(addBody)["uris"].list().map { it.str() })
    }

    @Test
    fun create_recusaEntradasInvalidasSemChamarOSpotify() = runTest {
        val creator = PlaylistCreator(spotify)
        suspend fun expectRejected(name: String, uris: List<String>) {
            try {
                creator.create(name, "", uris, false)
                fail("devia recusar name='$name' uris=${uris.size}")
            } catch (e: IllegalArgumentException) {
                // esperado
            }
        }
        expectRejected("   ", listOf(uri('A')))
        expectRejected("Nome", emptyList())
        expectRejected("Nome", listOf("spotify:track:curto"))
        expectRejected("Nome", listOf("spotify:album:" + "A".repeat(22)))
        expectRejected("Nome", List(101) { uri('A') })
        assertEquals("nada foi criado na conta", 0, server.requestCount)
    }

    @Test
    fun create_cortaNomeEDescricaoNosLimites() = runTest {
        PlaylistCreator(spotify).create("N".repeat(150), "D".repeat(500), listOf(uri('A')), isPublic = true)
        val created = AppJson.parseToJsonElement(posts[0].second)
        assertEquals(100, created["name"].str()!!.length)
        assertEquals(300, created["description"].str()!!.length)
        assertEquals("true", created["public"].toString())
    }
}
