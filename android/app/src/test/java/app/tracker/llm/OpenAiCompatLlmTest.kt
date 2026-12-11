package app.tracker.llm

import app.tracker.core.AppJson
import app.tracker.core.PROVIDER_CLAUDE
import app.tracker.core.PROVIDER_OPENAI
import app.tracker.core.get
import app.tracker.core.str
import app.tracker.data.MemorySecrets
import app.tracker.data.MemorySettings
import app.tracker.data.SecretKeys
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class OpenAiCompatEndpointTest {
    private fun url(raw: String) = normalizeBaseUrl(raw).toString()

    private fun expectRejected(raw: String): LlmException {
        try {
            normalizeBaseUrl(raw)
        } catch (e: LlmException) {
            assertEquals(e.message, "llm_not_configured", e.code)
            return e
        }
        fail("devia recusar: $raw")
        error("inalcançável")
    }

    @Test
    fun semCaminho_assumeV1_eAceitaHttpNaRedeLocal() {
        assertEquals("http://192.168.0.10:11434/v1", url("http://192.168.0.10:11434"))
        assertEquals("http://192.168.0.10:11434/v1", url("  http://192.168.0.10:11434/  "))
    }

    @Test
    fun semEsquema_httpNaRedeLocal_httpsFora() {
        assertEquals("http://192.168.0.10:11434/v1", url("192.168.0.10:11434"))
        assertEquals("http://meupc:11434/v1", url("meupc:11434"))
        assertEquals("https://api.groq.com/openai/v1", url("api.groq.com/openai/v1"))
    }

    @Test
    fun mantemOCaminhoInformado_eTiraOQueSobra() {
        assertEquals("https://openrouter.ai/api/v1", url("https://openrouter.ai/api/v1/"))
        assertEquals("https://api.groq.com/openai/v1", url("https://api.groq.com/openai/v1/chat/completions"))
        assertEquals("https://api.groq.com/openai/v1", url("https://api.groq.com/openai/v1?x=1#y"))
        assertEquals("https://exemplo.com/minha/api", url("https://exemplo.com/minha/api"))
    }

    @Test
    fun httpForaDaRedeLocal_eRecusado_poisChaveEGostoIriamSemCriptografia() {
        val e = expectRejected("http://api.groq.com/openai/v1")
        assertTrue(e.message!!, e.message!!.contains("https"))
        expectRejected("http://8.8.8.8:11434/v1")
        expectRejected("http://172.32.0.1/v1") // logo depois da faixa privada 172.16/12
    }

    @Test
    fun vazioEInvalido_sao_recusados() {
        expectRejected("")
        expectRejected("   ")
        expectRejected("http://")
        expectRejected("https://")
        expectRejected("///")
        expectRejected("https://exe mplo.com")
    }

    @Test
    fun redeLocal_reconheceOsEnderecosCertos() {
        val local = listOf(
            "localhost", "127.0.0.1", "10.0.2.2", "10.255.0.1", "192.168.1.20", "172.16.0.1", "172.31.255.255", "169.254.1.1",
            "100.64.0.5", "100.127.255.255", "meupc", "pc.local", "nas.lan", "casa.home.arpa", "maquina.tail1234.ts.net", "::1", "[::1]", "fd12::1", "fe80::1",
        )
        local.forEach { assertTrue("devia ser local: $it", isPrivateHost(it)) }

        val remote = listOf(
            "8.8.8.8", "172.32.0.1", "172.15.255.255", "100.128.0.1", "100.63.255.255", "192.169.1.1", "11.0.0.1", "300.1.1.1",
            "api.groq.com", "openrouter.ai", "exemplo.com", "2001:db8::1",
        )
        remote.forEach { assertFalse("devia ser público: $it", isPrivateHost(it)) }
    }
}

class OpenAiCompatExtractJsonTest {
    private fun a(raw: String) = extractJson(raw)["a"]

    @Test
    fun jsonPuro() {
        assertEquals("1", a("""{"a":1}""").toString())
    }

    @Test
    fun cercaDeMarkdown_comOuSemTextoAoRedor() {
        assertEquals("1", a("```json\n{\"a\":1}\n```").toString())
        assertEquals("1", a("Claro! Aqui está:\n```\n{\"a\":1}\n```\nEspero que ajude.").toString())
    }

    @Test
    fun blocoThink_eIgnorado_mesmoComChavesDentro() {
        assertEquals("2", a("<think>vou pensar { } talvez</think>\n{\"a\":2}").toString())
        assertEquals("2", a("<THINK>\nlinha 1\nlinha 2\n</THINK>{\"a\":2}").toString())
    }

    @Test
    fun conversaAntesEDepois() {
        assertEquals("""{"b":"}"}""", a("""Aqui vai: {"a":{"b":"}"}} fim.""").toString())
    }

    @Test
    fun cercaDentroDeUmaStringNaoConfundeQuandoJaComecaComChave() {
        val raw = """{"a":"use ```assim``` no texto"}"""
        assertEquals("\"use ```assim``` no texto\"", a(raw).toString())
    }

    @Test
    fun naoEObjeto_ouEstaQuebrado_devolveNulo() {
        assertNull(extractJson("[1,2,3]"))
        assertNull(extractJson("sem json nenhum"))
        assertNull(extractJson("{quebrado"))
        assertNull(extractJson(""))
        assertNull(extractJson("<think>só pensei</think>"))
    }
}

class OpenAiCompatLlmTest {
    private lateinit var server: MockWebServer
    private lateinit var secrets: MemorySecrets
    private lateinit var settings: MemorySettings
    private lateinit var llm: OpenAiCompatLlm

    private val schema: JsonObject = schemaObject("headline" to schemaString("resumo"), "items" to schemaArray(schemaString()))
    private val goodJson = """{"headline":"Ouvinte de teste","items":["a","b"]}"""

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        secrets = MemorySecrets()
        settings = MemorySettings(llmProvider = PROVIDER_OPENAI, openAiBaseUrl = server.url("/v1/").toString(), openAiModel = "qwen3:8b")
        llm = OpenAiCompatLlm(secrets, settings)
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    private fun completion(content: String?, finish: String = "stop", model: String = "qwen3:8b", refusal: String? = null) = MockResponse()
        .setHeader("Content-Type", "application/json")
        .setBody(
            buildJsonObject {
                put("id", "chatcmpl-1")
                put("object", "chat.completion")
                put("model", model)
                put(
                    "choices",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("index", 0)
                                put("finish_reason", finish)
                                put(
                                    "message",
                                    buildJsonObject {
                                        put("role", "assistant")
                                        if (content == null) put("content", JsonNull) else put("content", content)
                                        if (refusal != null) put("refusal", refusal)
                                    },
                                )
                            },
                        )
                    },
                )
                put("usage", buildJsonObject { put("prompt_tokens", 900); put("completion_tokens", 250) })
            }.toString(),
        )

    private fun error(code: Int, body: String, vararg headers: Pair<String, String>) = MockResponse()
        .setResponseCode(code)
        .setHeader("Content-Type", "application/json")
        .apply { headers.forEach { (k, v) -> setHeader(k, v) } }
        .setBody(body)

    private fun formatComplaint(what: String) = error(400, """{"error":{"message":"$what","type":"invalid_request_error"}}""")

    // O corpo é um fluxo que só pode ser lido uma vez; guardamos o texto na primeira leitura.
    private val bodies = HashMap<RecordedRequest, JsonObject>()

    private fun body(req: RecordedRequest): JsonObject = bodies.getOrPut(req) { AppJson.parseToJsonElement(req.body.readUtf8()) as JsonObject }

    private fun next(): RecordedRequest = server.takeRequest(5, TimeUnit.SECONDS) ?: fail("nenhuma requisição chegou").let { error("inalcançável") }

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

    private suspend fun ask() = llm.askStructured("sistema", "usuário", schema)

    // --- O pedido ---

    @Test
    fun pedido_vaiParaChatCompletions_comModeloMensagensEEsquema() = runTest {
        server.enqueue(completion(goodJson))

        val r = llm.askStructured("Você é a Lira.", "Monte uma playlist", schema, maxTokens = 3000)
        assertEquals("Ouvinte de teste", r.data["headline"].str())

        val req = next()
        assertEquals("POST", req.method)
        assertEquals("/v1/chat/completions", req.path)
        val b = body(req)
        assertEquals("qwen3:8b", b["model"].str())
        assertEquals("system", b["messages"][0]["role"].str())
        val system = b["messages"][0]["content"].str()!!
        assertTrue(system, system.startsWith("Você é a Lira."))
        assertTrue("o esquema também vai escrito no prompt: $system", system.contains("JSON Schema") && system.contains("\"headline\""))
        assertEquals("user", b["messages"][1]["role"].str())
        assertEquals("Monte uma playlist", b["messages"][1]["content"].str())
        assertEquals("3000", b["max_tokens"].toString())
        assertEquals("false", b["stream"].toString())
        assertEquals("json_schema", b["response_format"]["type"].str())
        assertEquals("true", b["response_format"]["json_schema"]["strict"].toString())
        assertEquals("headline", ((b["response_format"]["json_schema"]["schema"]["required"]) as kotlinx.serialization.json.JsonArray)[0].str())
    }

    @Test
    fun limiteDeTokens_naoPassaDe8192_poisServidoresAbertosRecusamMais() = runTest {
        server.enqueue(completion(goodJson))
        llm.askStructured("s", "u", schema, maxTokens = 16000)
        assertEquals("8192", body(next())["max_tokens"].toString())
    }

    @Test
    fun chave_soVaiSeExistir_eComoBearer() = runTest {
        server.enqueue(completion(goodJson))
        ask()
        assertNull("o Ollama não usa chave", next().getHeader("Authorization"))

        secrets.put(SecretKeys.OPENAI_KEY, "  gsk_chave-de-teste  ")
        server.enqueue(completion(goodJson))
        ask()
        assertEquals("Bearer gsk_chave-de-teste", next().getHeader("Authorization"))
    }

    @Test
    fun enderecoSemV1_funcionaIgual() = runTest {
        settings.openAiBaseUrl = "http://${server.hostName}:${server.port}"
        server.enqueue(completion(goodJson))
        ask()
        assertEquals("/v1/chat/completions", next().path)
    }

    // --- Recuo de formato ---

    @Test
    fun servidorSemJsonSchema_recuaParaJsonObject_edepoisParaTextoPuro_eLembra() = runTest {
        server.enqueue(formatComplaint("response_format of type json_schema is not supported by this model"))
        server.enqueue(formatComplaint("response_format json_object is not supported"))
        server.enqueue(completion("```json\n$goodJson\n```"))

        val r = ask()
        assertEquals("Ouvinte de teste", r.data["headline"].str())

        assertEquals("json_schema", body(next())["response_format"]["type"].str())
        assertEquals("json_object", body(next())["response_format"]["type"].str())
        val third = body(next())
        assertNull("no último recuo não há response_format", third["response_format"])
        assertTrue("mas o esquema continua no prompt", third["messages"][0]["content"].str()!!.contains("JSON Schema"))

        // A próxima pergunta já começa no formato que funcionou: uma requisição só.
        server.enqueue(completion(goodJson))
        ask()
        assertNull(body(next())["response_format"])
        assertEquals(4, server.requestCount)
    }

    @Test
    fun erro400QueNaoEDoFormato_naoRepete_eMostraOMotivo() = runTest {
        server.enqueue(error(400, """{"error":{"message":"max_tokens is too large: 8192. This model supports at most 4096 completion tokens."}}"""))

        val e = expectError("llm_bad_request") { ask() }

        assertTrue(e.message!!, e.message!!.contains("at most 4096"))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun seOServidorRecusaOFormatoAteNoTextoPuro_desiste() = runTest {
        repeat(3) { server.enqueue(formatComplaint("schema inválido")) }
        expectError("llm_bad_request") { ask() }
        assertEquals(3, server.requestCount)
    }

    // --- A resposta ---

    @Test
    fun resposta_trazUsoEModeloDoServidor() = runTest {
        server.enqueue(completion(goodJson, model = "qwen3:8b-q4_K_M"))
        val r = ask()
        assertEquals(LlmUsage(900, 250), r.usage)
        assertEquals("qwen3:8b-q4_K_M", r.model)
    }

    @Test
    fun modeloQuePensaEmVozAlta_eConversa_aindaViraJson() = runTest {
        server.enqueue(completion("<think>O usuário quer... {talvez}</think>\nClaro! Aqui está:\n```json\n$goodJson\n```"))
        assertEquals("Ouvinte de teste", ask().data["headline"].str())
    }

    @Test
    fun mensagemEmPartes_eLida() = runTest {
        server.enqueue(
            MockResponse().setHeader("Content-Type", "application/json").setBody(
                """{"model":"m","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":[{"type":"text","text":"{\"headline\":\"em partes\","},{"type":"text","text":"\"items\":[]}"}]}}]}""",
            ),
        )
        val r = ask()
        assertEquals("em partes", r.data["headline"].str())
        assertEquals("sem 'usage' no servidor: zero", LlmUsage(0, 0), r.usage)
    }

    @Test
    fun cortadaOuRecusada_viraMensagemClara_eNaoErroDeParse() = runTest {
        server.enqueue(completion("""{"headline":"cortad""", finish = "length"))
        expectError("truncated") { ask() }

        server.enqueue(completion("", finish = "content_filter"))
        expectError("refusal") { ask() }

        server.enqueue(completion(null, refusal = "Não posso ajudar com isso."))
        expectError("refusal") { ask() }
    }

    @Test
    fun semTextoOuForaDoFormato_viraBadFormat() = runTest {
        server.enqueue(completion(null))
        expectError("bad_format") { ask() }

        server.enqueue(completion("Desculpe, não consegui montar a lista."))
        val e = expectError("bad_format") { ask() }
        assertTrue(e.message!!, e.message!!.contains("modelo maior"))
    }

    @Test
    fun respostaQueNaoEDaApiDaOpenAI_apontaOEndereco() = runTest {
        server.enqueue(MockResponse().setHeader("Content-Type", "text/html").setBody("<html><body>Bem-vindo ao roteador</body></html>"))
        val e = expectError("llm_error") { ask() }
        assertTrue(e.message!!, e.message!!.contains("/v1"))
    }

    // --- Erros ---

    @Test
    fun errosHttp_viramMensagensEmPortugues_comOCodigoCerto() = runTest {
        server.enqueue(error(401, """{"error":{"message":"Invalid API Key"}}"""))
        expectError("llm_not_configured") { ask() }

        server.enqueue(error(403, """{"error":{"message":"region not supported"}}"""))
        val forbidden = expectError("llm_forbidden") { ask() }
        assertTrue(forbidden.message!!, forbidden.message!!.contains("region not supported"))

        server.enqueue(error(500, """{"error":{"message":"modelo travou"}}"""))
        val boom = expectError("llm_error") { ask() }
        assertTrue(boom.message!!, boom.message!!.contains("500") && boom.message!!.contains("modelo travou"))

        server.enqueue(error(504, "gateway timeout"))
        expectError("llm_timeout") { ask() }
    }

    @Test
    fun modeloNaoEncontrado_citaOModelo_eOComandoDoOllama() = runTest {
        // O Ollama devolve {"error":"..."} como texto, não como objeto.
        server.enqueue(error(404, """{"error":"model 'qwen3:8b' not found, try pulling it first"}"""))
        val e = expectError("llm_model") { ask() }
        assertTrue(e.message!!, e.message!!.contains("qwen3:8b") && e.message!!.contains("ollama pull"))
    }

    @Test
    fun limiteDeUso_avisaQuantoEsperar() = runTest {
        server.enqueue(error(429, """{"error":{"message":"rate limit"}}""", "Retry-After" to "12"))
        val e = expectError("llm_rate_limit") { ask() }
        assertTrue(e.message!!, e.message!!.contains("12s"))

        server.enqueue(error(429, "{}"))
        val semEspera = expectError("llm_rate_limit") { ask() }
        assertFalse(semEspera.message!!, semEspera.message!!.contains("Tente de novo em"))
    }

    @Test
    fun servidorDesligado_viraErroDeConexao_comOEnderecoNaMensagem() = runTest {
        val port = server.port
        server.shutdown()
        val e = expectError("llm_connection") { ask() }
        assertTrue(e.message!!, e.message!!.contains(":$port"))
        assertTrue(e.message!!, e.message!!.contains("mesma rede Wi-Fi"))
    }

    @Test
    fun servidorQueNaoResponde_viraTimeout() = runTest {
        llm = OpenAiCompatLlm(secrets, settings, OkHttpClient.Builder().readTimeout(300, TimeUnit.MILLISECONDS).build())
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        expectError("llm_timeout") { ask() }
    }

    @Test
    fun semConfiguracao_pedeParaConfigurar_semFalarComARede() = runTest {
        settings.openAiBaseUrl = ""
        expectError("llm_not_configured") { ask() }

        settings.openAiBaseUrl = server.url("/v1/").toString()
        settings.openAiModel = "  "
        val e = expectError("llm_not_configured") { ask() }
        assertTrue(e.message!!, e.message!!.contains("modelo"))

        assertEquals(0, server.requestCount)
    }
}

class SwitchingLlmTest {
    private class Fake(val name: String) : Llm {
        var calls = 0
        override suspend fun askStructured(system: String, user: String, schema: JsonObject, maxTokens: Int): LlmResponse {
            calls++
            return LlmResponse(JsonPrimitive(name), name, LlmUsage())
        }
    }

    private val schema = schemaObject("x" to schemaString())

    @Test
    fun cadaPerguntaVaiParaOProvedorEscolhidoNaHora() = runTest {
        val settings = MemorySettings(llmProvider = PROVIDER_OPENAI)
        val claude = Fake("claude")
        val open = Fake("aberto")
        val llm = SwitchingLlm(settings, claude, open)

        assertEquals("aberto", llm.askStructured("s", "u", schema).model)
        settings.llmProvider = PROVIDER_CLAUDE
        assertEquals("claude", llm.askStructured("s", "u", schema).model)
        settings.llmProvider = PROVIDER_OPENAI
        assertEquals("aberto", llm.askStructured("s", "u", schema).model)

        assertEquals(1, claude.calls)
        assertEquals(2, open.calls)
    }

    @Test
    fun configurado_dependeDoProvedor() {
        val secrets = MemorySecrets()
        val settings = MemorySettings(llmProvider = PROVIDER_OPENAI)

        assertFalse(isLlmReady(settings, secrets))
        settings.openAiBaseUrl = "http://192.168.0.10:11434/v1"
        assertFalse("falta o modelo", isLlmReady(settings, secrets))
        settings.openAiModel = "qwen3:8b"
        assertTrue("a chave é opcional", isLlmReady(settings, secrets))

        settings.llmProvider = PROVIDER_CLAUDE
        assertFalse("para o Claude a chave é obrigatória", isLlmReady(settings, secrets))
        secrets.put(SecretKeys.CLAUDE_KEY, "sk-ant-x")
        assertTrue(isLlmReady(settings, secrets))
        assertNotNull(settings.claudeModel)
    }
}
