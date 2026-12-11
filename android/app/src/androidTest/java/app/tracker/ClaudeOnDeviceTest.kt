package app.tracker

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.tracker.core.AppJson
import app.tracker.core.Range
import app.tracker.core.isoMillis
import app.tracker.core.str
import app.tracker.data.Database
import app.tracker.data.MemorySecrets
import app.tracker.data.MemorySettings
import app.tracker.data.SecretKeys
import app.tracker.core.PROVIDER_OPENAI
import app.tracker.llm.ClaudeLlm
import app.tracker.llm.Llm
import app.tracker.llm.LlmException
import app.tracker.llm.OpenAiCompatLlm
import app.tracker.llm.PlaylistGenerator
import app.tracker.llm.PlaylistMode
import app.tracker.llm.ProfileAnalyzer
import app.tracker.llm.TasteBuilder
import app.tracker.llm.schemaObject
import app.tracker.llm.schemaString
import app.tracker.spotify.SpotifyClient
import app.tracker.spotify.SpotifySearch
import app.tracker.spotify.TokenSource
import app.tracker.stats.Stats
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Um servidor HTTP mínimo em 127.0.0.1 que faz o papel da API da Anthropic e, nos testes do modelo aberto, de um
 * servidor Ollama. O que se prova aqui: o SDK oficial (Jackson, OkHttp, reflexão) e o cliente "OpenAI compatível"
 * funcionam de verdade no Android, não só na JVM do computador, inclusive por http:// (o manifesto libera tráfego sem
 * criptografia e o app só o aceita em código para endereços de rede local).
 */
private class LoopbackServer(private val respond: (requestBody: String) -> Pair<Int, String>) : AutoCloseable {
    private val server = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = server.localPort

    /** Cabeçalhos + corpo de cada requisição, em texto. */
    val requests = CopyOnWriteArrayList<String>()

    init {
        thread(isDaemon = true, name = "loopback-anthropic") {
            while (!server.isClosed) {
                try {
                    server.accept().use { handle(it) }
                } catch (_: Exception) {
                    // socket fechado ou cliente que desistiu: segue
                }
            }
        }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString()
            if (c != '\r'.code) sb.append(c.toChar())
        }
    }

    private fun readChunked(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val size = (readLine(input) ?: break).trim().substringBefore(';').toInt(16)
            if (size == 0) {
                readLine(input)
                break
            }
            val chunk = ByteArray(size)
            var n = 0
            while (n < size) {
                val r = input.read(chunk, n, size - n)
                if (r < 0) break
                n += r
            }
            out.write(chunk, 0, n)
            readLine(input)
        }
        return out.toByteArray()
    }

    private fun handle(s: Socket) {
        val input = BufferedInputStream(s.getInputStream())
        val headers = StringBuilder(readLine(input) ?: return).append('\n')
        var length = 0
        var chunked = false
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            headers.append(line).append('\n')
            val low = line.lowercase()
            if (low.startsWith("content-length:")) length = low.substringAfter(':').trim().toInt()
            if (low.startsWith("transfer-encoding:") && low.contains("chunked")) chunked = true
        }
        val body = if (chunked) {
            readChunked(input)
        } else {
            ByteArray(length).also { buf ->
                var n = 0
                while (n < length) {
                    val r = input.read(buf, n, length - n)
                    if (r < 0) break
                    n += r
                }
            }
        }
        val text = String(body, Charsets.UTF_8)
        requests += headers.toString() + "\n" + text
        val (code, payload) = respond(text)
        val bytes = payload.toByteArray(Charsets.UTF_8)
        s.getOutputStream().apply {
            write("HTTP/1.1 $code X\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
            write(bytes)
            flush()
        }
    }

    override fun close() = server.close()
}

private fun messageJson(text: String, stop: String = "end_turn", model: String = "claude-opus-5-5") = buildJsonObject {
    put("id", JsonPrimitive("msg_1"))
    put("type", JsonPrimitive("message"))
    put("role", JsonPrimitive("assistant"))
    put("model", JsonPrimitive(model))
    put("content", JsonArray(listOf(buildJsonObject { put("type", JsonPrimitive("text")); put("text", JsonPrimitive(text)) })))
    put("stop_reason", JsonPrimitive(stop))
    put("stop_sequence", JsonNull)
    put("usage", buildJsonObject { put("input_tokens", JsonPrimitive(1500)); put("output_tokens", JsonPrimitive(400)) })
}.toString()

/** Resposta no formato "chat completions" da OpenAI, como a de Ollama, Groq ou OpenRouter. */
private fun chatJson(text: String, finish: String = "stop") = buildJsonObject {
    put("id", JsonPrimitive("chatcmpl-1"))
    put("object", JsonPrimitive("chat.completion"))
    put("model", JsonPrimitive("qwen3:8b"))
    put(
        "choices",
        JsonArray(
            listOf(
                buildJsonObject {
                    put("index", JsonPrimitive(0))
                    put("finish_reason", JsonPrimitive(finish))
                    put("message", buildJsonObject { put("role", JsonPrimitive("assistant")); put("content", JsonPrimitive(text)) })
                },
            ),
        ),
    )
    put("usage", buildJsonObject { put("prompt_tokens", JsonPrimitive(700)); put("completion_tokens", JsonPrimitive(200)) })
}.toString()

private val PLAYLIST_REPLY ="""{"name":"Noite de teste","description":"Uma playlist de teste.","tracks":[
  {"title":"Song A","artist":"Artist1","why":"abre bem"},
  {"title":"Song B","artist":"Artist2","why":"segue o clima"},
  {"title":"Canção Inexistente","artist":"Artista Inventado","why":"alucinação"},
  {"title":"song a","artist":"ARTIST1","why":"duplicada"},
  {"title":"Song C","artist":"Artist3","why":"já conhecida"},
  {"title":"Song D","artist":"Artist4","why":"salva na biblioteca"}]}"""

private val ANALYSIS_REPLY = """{"headline":"Ouvinte de teste","personality":"Gosta de indie.","sections":[{"title":"Gêneros","body":"Muito indie rock."}],"highlights":["Pico às 19h"],"blind_spots":["Jazz"]}"""

private class StaticToken : TokenSource {
    override suspend fun accessToken(invalid: String?) = "tok"
}

@RunWith(AndroidJUnit4::class)
class ClaudeOnDeviceTest {
    private lateinit var server: LoopbackServer
    private lateinit var secrets: MemorySecrets
    private lateinit var settings: MemorySettings
    private lateinit var llm: ClaudeLlm
    private lateinit var db: Database

    private var reply: (String) -> Pair<Int, String> = { body ->
        when {
            body.contains("\"headline\"") -> 200 to messageJson(ANALYSIS_REPLY)
            else -> 200 to messageJson(PLAYLIST_REPLY)
        }
    }

    @Before
    fun setUp() {
        db = TestEnv.memoryDb()
        server = LoopbackServer { body -> reply(body) }
        secrets = MemorySecrets().also { it.put(SecretKeys.CLAUDE_KEY, "sk-ant-teste-aparelho") }
        settings = MemorySettings()
        llm = ClaudeLlm(secrets, settings) { key ->
            AnthropicOkHttpClient.builder().apiKey(key).baseUrl("http://127.0.0.1:${server.port}").maxRetries(0).build()
        }
    }

    @After
    fun tearDown() {
        server.close()
        db.close()
    }

    @Test
    fun sdkOficialFalaComAApiNoAndroid_eTraduzAResposta() = runBlocking {
        val schema = schemaObject("headline" to schemaString())
        val r = llm.askStructured("sistema", "usuário", schema)

        assertEquals("Ouvinte de teste", AppJson.parseToJsonElement(r.data.toString()).let { (it as kotlinx.serialization.json.JsonObject)["headline"].str() })
        assertEquals(1500L, r.usage.inputTokens)
        assertEquals(400L, r.usage.outputTokens)

        val sent = server.requests.single()
        assertTrue(sent, sent.lowercase().contains("sk-ant-teste-aparelho"))
        assertTrue(sent, sent.contains("\"adaptive\""))
        assertTrue(sent, sent.contains("\"json_schema\""))
        assertTrue(sent, sent.contains("claude-opus-5-5"))
    }

    @Test
    fun errosDaApiViramMensagensEmPortugues_noAndroid() = runBlocking {
        val cases = listOf(401 to "llm_not_configured", 403 to "llm_forbidden", 404 to "llm_model", 429 to "llm_rate_limit", 400 to "llm_bad_request", 500 to "llm_error")
        for ((status, code) in cases) {
            reply = { status to """{"type":"error","error":{"type":"x","message":"falha $status"}}""" }
            try {
                llm.askStructured("s", "u", schemaObject("headline" to schemaString()))
                fail("devia ter lançado para $status")
            } catch (e: LlmException) {
                assertEquals(code, e.code)
            }
        }
    }

    @Test
    fun semConexao_viraErroDeConexao() = runBlocking {
        server.close()
        try {
            llm.askStructured("s", "u", schemaObject("headline" to schemaString()))
            fail("devia ter lançado")
        } catch (e: LlmException) {
            assertEquals("llm_connection", e.code)
        }
    }

    // --- Fluxos completos: perfil real no banco, Claude no aparelho, Spotify falso ---

    private fun seedHistory() {
        val now = System.currentTimeMillis()
        fun play(hoursAgo: Int, n: Int, name: String, artistId: String, artist: String) {
            val at = isoMillis(now - hoursAgo * 3_600_000L)
            val id = trackId(n)
            db.exec("INSERT INTO plays (played_at, track_id, track_name, album_id, album_name, release_year, duration_ms) VALUES (?, ?, ?, 'al', 'Album', 2019, 200000)", at, id, name)
            db.exec("INSERT INTO play_artists (played_at, track_id, artist_id, artist_name, position) VALUES (?, ?, ?, ?, 0)", at, id, artistId, artist)
        }
        for (i in 1..3) play(i, 1, "Song A", "ar-Artist1", "Artist1")
        play(5, 3, "Song C", "ar-Artist3", "Artist3")
        db.exec("INSERT INTO artists (id, name, genres, fetched_at) VALUES ('ar-Artist1', 'Artist1', '[\"indie rock\"]', ?)", now)
        db.exec("INSERT INTO artist_genres (artist_id, genre) VALUES ('ar-Artist1', 'indie rock')")
    }

    private class Catalog(val n: Int, val name: String, val artist: String)

    private val catalog = listOf(Catalog(1, "Song A", "Artist1"), Catalog(2, "Song B", "Artist2"), Catalog(3, "Song C", "Artist3"), Catalog(4, "Song D", "Artist4"))

    private fun fakeSpotify() = FakeSpotify().also { f ->
        f.on("GET /v1/search") { req ->
            val q = req.url.queryParameter("q")!!.lowercase()
            val items = catalog.filter { q.contains(it.name.lowercase()) && q.contains(it.artist.lowercase()) }.joinToString(",") {
                """{"id":"${trackId(it.n)}","uri":"spotify:track:${trackId(it.n)}","name":"${it.name}","duration_ms":200000,"artists":[{"id":"ar-${it.artist}","name":"${it.artist}"}],"album":{"id":"al","name":"Album","images":[]}}"""
            }
            200 to """{"tracks":{"items":[$items]}}"""
        }
        f.on("GET /v1/me/tracks") { 200 to """{"items":[{"track":{"id":"${trackId(4)}"}}],"next":null}""" }
    }

    private fun generator(f: FakeSpotify, with: Llm = llm): PlaylistGenerator {
        val http = f.client()
        val spotify = SpotifyClient(StaticToken(), http, sleep = {})
        return PlaylistGenerator(TasteBuilder(db, Stats(db)), with, SpotifySearch(spotify))
    }

    /** O servidor de modelo aberto na mesma máquina de teste: http://127.0.0.1, sem chave (como o Ollama). */
    private fun openLlm() = OpenAiCompatLlm(
        MemorySecrets(),
        MemorySettings(llmProvider = PROVIDER_OPENAI, openAiBaseUrl = "http://127.0.0.1:${server.port}", openAiModel = "qwen3:8b"),
    )

    @Test
    fun servidorAbertoPorHttp_naoEBloqueadoPeloAndroid_eGeraAPrevia() = runBlocking {
        seedHistory()
        reply = { body ->
            // Modelos pequenos costumam cercar o JSON com markdown e conversa: a leitura tolerante tem de dar conta.
            val text = if (body.contains("\"headline\"")) ANALYSIS_REPLY else PLAYLIST_REPLY
            200 to chatJson("Claro! Aqui está:\n```json\n$text\n```")
        }

        val preview = generator(fakeSpotify(), openLlm()).preview(PlaylistMode.THEME, "jantar com amigos em dia de chuva", 5, excludeKnown = false)

        assertEquals("Noite de teste", preview.name)
        assertEquals(listOf("Song A", "Song B", "Song C", "Song D"), preview.tracks.map { it.track.title })
        assertEquals(listOf("Canção Inexistente"), preview.unresolved.map { it.title })
        assertEquals(700L, preview.usage.inputTokens)

        val sent = server.requests.single()
        assertTrue(sent, sent.startsWith("POST /v1/chat/completions"))
        assertTrue(sent, sent.contains("jantar com amigos em dia de chuva") && sent.contains("Artist1"))
        assertTrue("sem chave, não há cabeçalho de autorização: $sent", !sent.lowercase().contains("authorization:"))
    }

    @Test
    fun servidorAberto_analisaOPerfil_eErrosChegamEmPortugues() = runBlocking {
        seedHistory()
        reply = { 200 to chatJson(ANALYSIS_REPLY) }
        val open = openLlm()
        val analyzer = ProfileAnalyzer(db, TasteBuilder(db, Stats(db)), open)

        assertEquals("Ouvinte de teste", analyzer.analyze(Range.ALL).analysis.headline)
        assertTrue(analyzer.analyze(Range.ALL).cached)
        assertEquals(1, server.requests.size)

        reply = { 404 to """{"error":"model 'qwen3:8b' not found, try pulling it first"}""" }
        try {
            analyzer.analyze(Range.ALL, refresh = true)
            fail("devia ter lançado")
        } catch (e: LlmException) {
            assertEquals("llm_model", e.code)
            assertTrue(e.message!!, e.message!!.contains("ollama pull"))
        }
    }

    @Test
    fun previaPorTema_claudeSugere_spotifyConfirma_eOInventadoCai() = runBlocking {
        seedHistory()
        val preview = generator(fakeSpotify()).preview(PlaylistMode.THEME, "jantar com amigos em dia de chuva", 5, excludeKnown = false)

        assertEquals("Noite de teste", preview.name)
        assertEquals("a repetida 'song a' some; ficam 5 sugestões distintas", 5, preview.stats.suggested)
        assertEquals(listOf("Song A", "Song B", "Song C", "Song D"), preview.tracks.map { it.track.title })
        assertEquals(listOf("Canção Inexistente"), preview.unresolved.map { it.title })
        assertEquals("abre bem", preview.tracks.first().why)
        assertEquals(1500L, preview.usage.inputTokens)

        // O pedido ao Claude leva o tema e o perfil real do usuário.
        val sent = server.requests.single()
        assertTrue(sent, sent.contains("jantar com amigos em dia de chuva"))
        assertTrue(sent, sent.contains("Artist1"))
    }

    @Test
    fun descobrir_escondeOQueJaFoiOuvidoOuSalvo() = runBlocking {
        seedHistory()
        val preview = generator(fakeSpotify()).preview(PlaylistMode.DISCOVER, "", 5, excludeKnown = true)

        assertEquals(listOf("Song B"), preview.tracks.map { it.track.title })
        assertEquals("A e C ouvidas, D salva", 3, preview.stats.skippedKnown)
    }

    @Test
    fun analiseDoPerfil_geraGuardaEReaproveitaSemNovaChamada() = runBlocking {
        seedHistory()
        val analyzer = ProfileAnalyzer(db, TasteBuilder(db, Stats(db)), llm)

        val first = analyzer.analyze(Range.ALL)
        assertEquals("Ouvinte de teste", first.analysis.headline)
        assertEquals(listOf("Jazz"), first.analysis.blindSpots)
        assertFalse(first.cached)
        assertEquals(1, server.requests.size)

        val again = analyzer.analyze(Range.ALL)
        assertTrue(again.cached)
        assertEquals("Ouvinte de teste", again.analysis.headline)
        assertEquals("a segunda leitura vem do banco, sem gastar a API", 1, server.requests.size)

        assertFalse(analyzer.analyze(Range.ALL, refresh = true).cached)
        assertEquals(2, server.requests.size)
    }

    @Test
    fun respostaForaDoFormato_naoViraPlaylistPela_metade() = runBlocking {
        seedHistory()
        reply = { 200 to messageJson("""{"name":"Sem faixas","description":"x"}""") }
        try {
            generator(fakeSpotify()).preview(PlaylistMode.THEME, "qualquer tema", 5, excludeKnown = false)
            fail("devia ter lançado")
        } catch (e: LlmException) {
            assertEquals("bad_format", e.code)
        }
    }
}
