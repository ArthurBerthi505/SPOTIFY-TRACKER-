package app.tracker.llm

import app.tracker.core.AppJson
import app.tracker.core.get
import app.tracker.core.str
import app.tracker.data.MemorySecrets
import app.tracker.data.MemorySettings
import app.tracker.data.SecretKeys
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class ClaudeLlmTest {
    private lateinit var server: MockWebServer
    private lateinit var secrets: MemorySecrets
    private lateinit var settings: MemorySettings
    private lateinit var llm: ClaudeLlm

    private val schema: JsonObject = schemaObject("headline" to schemaString("resumo"), "items" to schemaArray(schemaString()))

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        secrets = MemorySecrets().also { it.put(SecretKeys.CLAUDE_KEY, "sk-ant-test-123") }
        settings = MemorySettings()
        val base = server.url("/").toString().trimEnd('/')
        // Sem repetições automáticas do SDK: cada resposta enfileirada vale uma chamada.
        llm = ClaudeLlm(secrets, settings) { key -> AnthropicOkHttpClient.builder().apiKey(key).baseUrl(base).maxRetries(0).build() }
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    private fun message(text: String, stop: String = "end_turn", model: String = "claude-opus-5-5") = MockResponse()
        .setHeader("Content-Type", "application/json")
        .setBody(
            buildJsonObject {
                put("id", JsonPrimitive("msg_1"))
                put("type", JsonPrimitive("message"))
                put("role", JsonPrimitive("assistant"))
                put("model", JsonPrimitive(model))
                put("content", JsonArray(listOf(buildJsonObject { put("type", JsonPrimitive("text")); put("text", JsonPrimitive(text)) })))
                put("stop_reason", JsonPrimitive(stop))
                put("stop_sequence", kotlinx.serialization.json.JsonNull)
                put("usage", buildJsonObject { put("input_tokens", JsonPrimitive(1200)); put("output_tokens", JsonPrimitive(300)) })
            }.toString(),
        )

    private fun apiError(code: Int, type: String, msg: String) = MockResponse()
        .setResponseCode(code)
        .setHeader("Content-Type", "application/json")
        .setBody("""{"type":"error","error":{"type":"$type","message":"$msg"}}""")

    // O corpo é um fluxo que só pode ser lido uma vez; guardamos o texto na primeira leitura.
    private val bodies = HashMap<RecordedRequest, JsonObject>()

    private fun body(req: RecordedRequest): JsonObject = bodies.getOrPut(req) { AppJson.parseToJsonElement(req.body.readUtf8()) as JsonObject }

    /** A chave enviada, seja em "x-api-key" ou em "Authorization: Bearer": o SDK decide, o teste só confere que ela chega. */
    private fun sentKey(req: RecordedRequest): String? =
        req.getHeader("x-api-key") ?: req.getHeader("Authorization")?.removePrefix("Bearer ")?.trim()

    private suspend fun expectError(code: String, block: suspend () -> Unit): LlmException {
        try {
            block()
        } catch (e: LlmException) {
            assertEquals(e.message, code, e.code)
            return e
        }
        fail("devia ter lançado LlmException($code)")
        error("inalcançável")
    }

    // --- Resposta ---

    @Test
    fun respostaBoa_viraJsonComUsoEModelo() = runTest {
        server.enqueue(message("""{"headline":"Ouvinte de teste","items":["a","b"]}"""))

        val r = llm.askStructured("sistema", "usuário", schema)

        assertEquals("Ouvinte de teste", r.data["headline"].str())
        assertEquals(LlmUsage(1200, 300), r.usage)
        assertEquals("claude-opus-5-5", r.model)
    }

    @Test
    fun respostaCortadaOuRecusada_viraMensagemClara_eNaoErroDeParse() = runTest {
        server.enqueue(message("""{"headline":"cortad""", stop = "max_tokens"))
        expectError("truncated") { llm.askStructured("s", "u", schema) }

        server.enqueue(message("", stop = "refusal"))
        expectError("refusal") { llm.askStructured("s", "u", schema) }
    }

    @Test
    fun textoQueNaoEJson_viraBadFormat() = runTest {
        server.enqueue(message("isto não é JSON"))
        expectError("bad_format") { llm.askStructured("s", "u", schema) }
    }

    // --- Requisição ---

    @Test
    fun requisicao_levaChaveModeloPensamentoEEsquema() = runTest {
        server.enqueue(message("""{"headline":"x","items":[]}"""))
        llm.askStructured("Você é um curador.", "Monte uma playlist.", schema, maxTokens = 4000)

        val req = server.takeRequest()
        val json = body(req)
        assertTrue(req.path!!, req.path!!.startsWith("/v1/messages"))
        assertTrue("a chave vai ao Claude no cabeçalho de autenticação do SDK: ${req.headers.names()}", sentKey(req) == "sk-ant-test-123")
        assertEquals("claude-opus-5-5", json["model"].str())
        assertEquals(JsonPrimitive(4000), json["max_tokens"])
        assertEquals("adaptive", json["thinking"]["type"].str())
        assertEquals("medium", json["output_config"]["effort"].str())

        val format = json["output_config"]["format"]
        assertEquals("json_schema", format["type"].str())
        assertEquals("object", format["schema"]["type"].str())
        assertEquals(JsonPrimitive(false), format["schema"]["additionalProperties"])
        assertEquals(listOf("headline", "items"), (format["schema"]["required"] as JsonArray).map { (it as JsonPrimitive).content })

        assertTrue("o prompt do sistema vai como 'system'", json["system"].toString().contains("Você é um curador."))
        assertTrue(json["messages"].toString().contains("Monte uma playlist."))
    }

    @Test
    fun modelosQueSuportam_pedemFallbackDoServidor() = runTest {
        server.enqueue(message("""{"headline":"x","items":[]}"""))
        llm.askStructured("s", "u", schema)
        val req = server.takeRequest()
        assertTrue("cabeçalho beta: ${req.getHeader("anthropic-beta")}", req.getHeader("anthropic-beta")!!.contains("server-side-fallback-2026-07-01"))
        assertTrue("corpo: ${body(req)}", body(req).containsKey("fallbacks"))
    }

    @Test
    fun modelosSemSuporte_naoMandamFallback() = runTest {
        settings.claudeModel = "claude-haiku-5-5"
        server.enqueue(message("""{"headline":"x","items":[]}""", model = "claude-haiku-5-5"))
        llm.askStructured("s", "u", schema)
        val req = server.takeRequest()
        assertEquals("claude-haiku-5-5", body(req)["model"].str())
        assertFalse(body(req).containsKey("fallbacks"))
        assertFalse("sem o modelo na lista, nada de beta de fallback: ${req.getHeader("anthropic-beta")}", req.getHeader("anthropic-beta").orEmpty().contains("fallback"))
    }

    @Test
    fun trocarAChave_usaONovoClienteSemReaproveitarOAntigo() = runTest {
        server.enqueue(message("""{"headline":"1","items":[]}"""))
        llm.askStructured("s", "u", schema)
        secrets.put(SecretKeys.CLAUDE_KEY, "  sk-ant-outra  ")
        server.enqueue(message("""{"headline":"2","items":[]}"""))
        llm.askStructured("s", "u", schema)

        assertEquals("sk-ant-test-123", sentKey(server.takeRequest()))
        assertEquals("sk-ant-outra", sentKey(server.takeRequest()))
    }

    // --- Erros ---

    @Test
    fun semChave_naoChamaARede() = runTest {
        secrets.remove(SecretKeys.CLAUDE_KEY)
        expectError("llm_not_configured") { llm.askStructured("s", "u", schema) }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun errosDaApi_viramMensagensEmPortugues() = runTest {
        val cases = listOf(
            Triple(401, "authentication_error", "llm_not_configured"),
            Triple(403, "permission_error", "llm_forbidden"),
            Triple(404, "not_found_error", "llm_model"),
            Triple(429, "rate_limit_error", "llm_rate_limit"),
            Triple(400, "invalid_request_error", "llm_bad_request"),
            Triple(500, "api_error", "llm_error"),
        )
        for ((status, type, code) in cases) {
            server.enqueue(apiError(status, type, "mensagem $status"))
            val e = expectError(code) { llm.askStructured("s", "u", schema) }
            assertFalse("a mensagem nunca pode conter a chave", e.message!!.contains("sk-ant"))
        }
    }

    @Test
    fun semConexao_viraErroDeConexao() = runTest {
        server.shutdown()
        expectError("llm_connection") { llm.askStructured("s", "u", schema) }
    }

    // --- Utilitários de esquema e validação ---

    @Test
    fun schemaObject_exigeTodasAsPropriedadesESemExtras() {
        val s = schemaObject("a" to schemaString(), "b" to schemaArray(schemaString()))
        assertEquals(listOf("a", "b"), (s["required"] as JsonArray).map { (it as JsonPrimitive).content })
        assertEquals(JsonPrimitive(false), s["additionalProperties"])
        assertNull(s["properties"]["c"])
    }

    @Test
    fun validadores_recusamFormatoErrado() {
        val ok = AppJson.parseToJsonElement("""{"t":"x","l":["a","b"]}""").asObj("raiz")
        assertEquals("x", ok.reqString("t"))
        assertEquals(listOf("a", "b"), ok.reqStrings("l"))
        for (bad in listOf("""{"t":1}""", """{}""", """{"t":null}""")) {
            try {
                AppJson.parseToJsonElement(bad).asObj("raiz").reqString("t")
                fail("devia recusar $bad")
            } catch (e: LlmException) {
                assertEquals("bad_format", e.code)
            }
        }
        try {
            AppJson.parseToJsonElement("""{"l":[1,2]}""").asObj("raiz").reqStrings("l")
            fail("devia recusar lista de números")
        } catch (e: LlmException) {
            assertEquals("bad_format", e.code)
        }
        try {
            (AppJson.parseToJsonElement("[1]") as JsonElement).asObj("raiz")
            fail("devia recusar array no lugar de objeto")
        } catch (e: LlmException) {
            assertEquals("bad_format", e.code)
        }
    }
}
