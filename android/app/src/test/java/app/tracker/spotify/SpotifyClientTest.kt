package app.tracker.spotify

import app.tracker.core.AppJson
import app.tracker.core.get
import app.tracker.core.str
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** Entrega "tok1"; quando o Spotify recusa esse token (401), a próxima chamada recebe "tok2". */
private class FakeTokens : TokenSource {
    val asked = mutableListOf<String?>()
    private var generation = 1

    override suspend fun accessToken(invalid: String?): String {
        asked += invalid
        if (invalid != null) generation++
        return "tok$generation"
    }
}

class SpotifyClientTest {
    private lateinit var server: MockWebServer
    private lateinit var tokens: FakeTokens
    private val slept = mutableListOf<Long>()
    private lateinit var client: SpotifyClient

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        tokens = FakeTokens()
        client = SpotifyClient(tokens, OkHttpClient(), server.url("/v1").toString().trimEnd('/'), sleep = { slept += it })
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    private fun json(body: String, code: Int = 200) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    @Test
    fun get_enviaOTokenEOsParametrosEIgnoraNulos() = runTest {
        server.enqueue(json("""{"items":[{"id":"a"}]}"""))
        val data = client.get("/me/player/recently-played", mapOf("limit" to 50, "after" to null))
        assertEquals("a", data["items"][0]["id"].str())

        val req = server.takeRequest()
        assertEquals("GET", req.method)
        assertEquals("Bearer tok1", req.getHeader("Authorization"))
        assertEquals("/v1/me/player/recently-played?limit=50", req.path)
    }

    @Test
    fun respostaSemCorpo_viraNulo() = runTest {
        server.enqueue(MockResponse().setResponseCode(204))
        assertNull(client.get("/me/player/pause"))
    }

    @Test
    fun post_enviaJsonComOTipoCerto() = runTest {
        server.enqueue(json("""{"snapshot_id":"x"}""", 201))
        val body = buildJsonObject { put("uris", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("spotify:track:1")) }) }
        assertNotNull(client.post("/playlists/pl1/items", body))

        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/v1/playlists/pl1/items", req.path)
        assertTrue(req.getHeader("Content-Type")!!.startsWith("application/json"))
        assertEquals(body, AppJson.parseToJsonElement(req.body.readUtf8()))
    }

    @Test
    fun erro401_renovaOTokenUmaVezEPerguntaDeNovo() = runTest {
        server.enqueue(json("""{"error":{"status":401,"message":"The access token expired"}}""", 401))
        server.enqueue(json("""{"ok":true}"""))
        assertNotNull(client.get("/me"))

        assertEquals("Bearer tok1", server.takeRequest().getHeader("Authorization"))
        assertEquals("Bearer tok2", server.takeRequest().getHeader("Authorization"))
        assertEquals("a 2ª chamada informa o token recusado", listOf<String?>(null, "tok1"), tokens.asked)
    }

    @Test
    fun doisErros401_desistem() = runTest {
        server.enqueue(json("""{"error":{"message":"expired"}}""", 401))
        server.enqueue(json("""{"error":{"message":"still bad"}}""", 401))
        try {
            client.get("/me")
            fail("devia ter lançado")
        } catch (e: SpotifyException) {
            assertEquals(401, e.status)
            assertEquals("still bad", e.message)
        }
        assertEquals(2, server.requestCount)
    }

    @Test
    fun erro429_esperaORetryAfterEtenta() = runTest {
        server.enqueue(json("{}", 429).setHeader("Retry-After", "2"))
        server.enqueue(json("""{"ok":true}"""))
        assertNotNull(client.get("/search"))
        assertEquals("2 s + folga de 0,5 s", listOf(2_500L), slept)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun erro429_comEsperaLongaNaoFicaPresoEExplicaEmMinutos() = runTest {
        server.enqueue(json("{}", 429).setHeader("Retry-After", "120"))
        try {
            client.get("/search")
            fail("devia ter lançado")
        } catch (e: SpotifyException) {
            assertEquals(429, e.status)
            assertTrue(e.message!!, e.message!!.contains("2 min"))
        }
        assertTrue("não dorme esperando 2 minutos", slept.isEmpty())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun erro5xx_repeteComEsperaCrescente() = runTest {
        server.enqueue(json("{}", 503))
        server.enqueue(json("{}", 502))
        server.enqueue(json("""{"ok":true}"""))
        assertNotNull(client.get("/me"))
        assertEquals(listOf(500L, 1_000L), slept)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun erro5xx_persistente_desistaDepoisDeSeisTentativas() = runTest {
        repeat(6) { server.enqueue(json("""{"error":{"message":"boom"}}""", 500)) }
        try {
            client.get("/me")
            fail("devia ter lançado")
        } catch (e: SpotifyException) {
            assertEquals(500, e.status)
            assertEquals("boom", e.message)
        }
        assertEquals(6, server.requestCount)
        assertEquals(listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L), slept)
    }

    @Test
    fun erro404_naoRepeteEUsaAMensagemDoSpotify() = runTest {
        server.enqueue(json("""{"error":{"status":404,"message":"Non existing id"}}""", 404))
        try {
            client.get("/tracks/nada")
            fail("devia ter lançado")
        } catch (e: SpotifyException) {
            assertEquals(404, e.status)
            assertEquals("Non existing id", e.message)
            assertEquals("/tracks/nada", e.path)
        }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun erroSemCorpoJson_temMensagemPadrao() = runTest {
        server.enqueue(MockResponse().setResponseCode(403).setBody("<html>proibido</html>"))
        try {
            client.get("/me")
            fail("devia ter lançado")
        } catch (e: SpotifyException) {
            assertEquals(403, e.status)
            assertEquals("Erro 403 do Spotify", e.message)
        }
    }

    @Test
    fun semConexao_viraErroClaroDeRede() = runTest {
        server.shutdown()
        try {
            client.get("/me")
            fail("devia ter lançado")
        } catch (e: SpotifyException) {
            assertEquals(0, e.status)
            assertTrue(e.message!!, e.message!!.startsWith("Sem conexão"))
        }
    }
}
