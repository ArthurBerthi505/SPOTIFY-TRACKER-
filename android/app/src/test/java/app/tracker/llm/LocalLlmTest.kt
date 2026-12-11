package app.tracker.llm

import app.tracker.core.AppJson
import app.tracker.core.PROVIDER_CLAUDE
import app.tracker.core.PROVIDER_LOCAL
import app.tracker.core.PROVIDER_OPENAI
import app.tracker.data.MemorySecrets
import app.tracker.data.MemorySettings
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class JsonGrammarTest {
    private fun grammarOf(schema: JsonObject) = JsonGrammar.fromSchema(schema)

    private fun rejected(schema: JsonObject): String {
        try {
            grammarOf(schema)
        } catch (e: IllegalArgumentException) {
            return e.message.orEmpty()
        }
        fail("devia recusar: $schema")
        error("inalcançável")
    }

    private fun obj(json: String) = AppJson.parseToJsonElement(json) as JsonObject

    /** Os nomes que aparecem no lado direito das regras (fora de textos entre aspas e de classes de caracteres). */
    private fun referencedNames(grammar: String): Set<String> {
        val quoted = Regex("\"(\\\\.|[^\"\\\\])*\"")
        val charClass = Regex("\\[(\\\\.|[^\\]\\\\])*]")
        return grammar.lines().filter { it.isNotBlank() }.flatMap { line ->
            val rhs = line.substringAfter("::=").replace(quoted, " ").replace(charClass, " ")
            Regex("[a-z][a-z0-9-]*").findAll(rhs).map { it.value }.toList()
        }.toSet()
    }

    private fun definedNames(grammar: String): Set<String> =
        grammar.lines().filter { "::=" in it }.map { it.substringBefore("::=").trim() }.toSet()

    @Test
    fun esquemaDaPlaylist_geraGramaticaComTodosOsCamposNaOrdem() {
        val g = grammarOf(PLAYLIST_SCHEMA)
        assertTrue(g.startsWith("root ::= "))
        val order = listOf("name", "description", "tracks", "title", "artist", "why").map { g.indexOf("\\\"$it\\\"") }
        assertTrue("todos os campos aparecem: $order", order.all { it >= 0 })
        assertTrue("name, description e tracks nesta ordem", order[0] < order[1] && order[1] < order[2])
        assertTrue("title, artist e why nesta ordem", order[3] < order[4] && order[4] < order[5])
    }

    @Test
    fun esquemaDaAnalise_geraGramaticaSemReferenciasSoltas() {
        for (schema in listOf(PLAYLIST_SCHEMA, ANALYSIS_SCHEMA)) {
            val g = grammarOf(schema)
            val undefined = referencedNames(g) - definedNames(g)
            assertTrue("regras usadas e não definidas: $undefined\n$g", undefined.isEmpty())
        }
    }

    @Test
    fun raizTerminaEmChave_semEspacoDepois() {
        val g = grammarOf(schemaObject("x" to schemaString()))
        val rootRule = g.lines().first().substringAfter("::=").trim()
        val body = g.lines().first { it.startsWith("$rootRule ::=") }
        assertTrue("o objeto fecha com chave e nada depois: $body", body.trimEnd().endsWith("\"}\""))
    }

    @Test
    fun espacoEmBrancoTemLimite() {
        val g = grammarOf(PLAYLIST_SCHEMA)
        assertTrue(g.contains("ws ::= | \" \" | \"\\n\" [ \\t]{0,12}"))
        assertFalse("sem repetição infinita de espaços", g.lines().first { it.startsWith("ws ::=") }.contains("*"))
    }

    @Test
    fun textoNaoAceitaControleNemAspasSoltas() {
        val g = grammarOf(schemaObject("x" to schemaString()))
        assertTrue(g.contains("[^\"\\\\\\x7F\\x00-\\x1F]"))
    }

    @Test
    fun nomesDeCampoComAspasEBarraSaoEscapados() {
        val schema = obj("""{"type":"object","properties":{"a\"b":{"type":"string"},"c\\d":{"type":"string"}},"required":["a\"b","c\\d"],"additionalProperties":false}""")
        val g = grammarOf(schema)
        // O JSON do campo é "a\"b"; na gramática, cada aspas e cada barra desse texto aparece escapada.
        assertTrue(g, g.contains("\"\\\"a\\\\\\\"b\\\"\""))
        assertTrue(g, g.contains("\"\\\"c\\\\\\\\d\\\"\""))
    }

    @Test
    fun enumInteiroNumeroEBooleano() {
        val schema = obj(
            """{"type":"object","properties":{
                "mood":{"type":"string","enum":["alegre","triste"]},
                "n":{"type":"integer"},"x":{"type":"number"},"ok":{"type":"boolean"}},
               "required":["mood","n","x","ok"],"additionalProperties":false}""",
        )
        val g = grammarOf(schema)
        assertTrue(g.contains("\"\\\"alegre\\\"\" | \"\\\"triste\\\"\""))
        assertTrue(g.contains("\ninteger ::="))
        assertTrue(g.contains("\nnumber ::="))
        assertTrue(g.contains("\nboolean ::="))
        assertTrue((referencedNames(g) - definedNames(g)).isEmpty())
    }

    @Test
    fun arrayComMinItems1_naoAceitaVazio() {
        val vazio = grammarOf(schemaArray(schemaString()))
        val umOuMais = grammarOf(obj("""{"type":"array","items":{"type":"string"},"minItems":1}"""))
        val ruleVazio = vazio.lines().first { it.startsWith("r0 ::=") }
        val ruleMin = umOuMais.lines().first { it.startsWith("r0 ::=") }
        assertTrue("sem minItems o item é opcional: $ruleVazio", ruleVazio.contains(")? \"]\""))
        assertFalse("com minItems 1 o item é obrigatório: $ruleMin", ruleMin.contains(")?"))
    }

    @Test
    fun objetoSemPropriedades() {
        val g = grammarOf(obj("""{"type":"object","additionalProperties":false}"""))
        assertTrue(g.contains("\"{\" ws \"}\""))
    }

    @Test
    fun recusaOQueNaoSabeTraduzir() {
        assertTrue(rejected(obj("""{"anyOf":[{"type":"string"},{"type":"integer"}]}""")).contains("anyOf"))
        assertTrue(rejected(obj("""{"type":"string","pattern":"^a+$"}""")).contains("pattern"))
        assertTrue(rejected(obj("""{"type":"null"}""")).contains("null"))
        assertTrue(rejected(obj("""{"type":"array"}""")).contains("items"))
        assertTrue(rejected(obj("""{"type":"array","items":{"type":"string"},"minItems":3}""")).contains("minItems"))
        assertTrue(rejected(obj("""{"enum":[]}""")).contains("enum"))
        assertTrue(rejected(obj("""{"enum":[1,2]}""")).contains("enum"))
        assertTrue(
            "propriedade opcional",
            rejected(obj("""{"type":"object","properties":{"a":{"type":"string"},"b":{"type":"string"}},"required":["a"],"additionalProperties":false}"""))
                .contains("obrigatórias"),
        )
        assertTrue(
            "propriedades extras permitidas",
            rejected(obj("""{"type":"object","properties":{"a":{"type":"string"}},"required":["a"],"additionalProperties":true}""")).contains("additionalProperties"),
        )
    }

    @Test
    fun mensagemDeErroDizOndeEstaOProblema() {
        val schema = schemaObject("tracks" to schemaArray(obj("""{"type":"string","pattern":"x"}""")))
        assertTrue(rejected(schema).contains("raiz.tracks[]"))
    }
}

class LocalLlmTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeEngine : LlamaEngine {
        val requests = CopyOnWriteArrayList<LlamaRequest>()

        @Volatile
        var path: String? = null
        var loadError: LlmException? = null
        val cancelCalls = AtomicInteger()
        val closeCalls = AtomicInteger()
        var handler: (LlamaRequest) -> LlamaResult = { reply("""{"x":"oi"}""") }

        override fun load(path: String) {
            loadError?.let { throw it }
            this.path = path
        }

        override fun loadedPath() = path
        override fun complete(request: LlamaRequest): LlamaResult {
            requests += request
            return handler(request)
        }

        override fun cancel() {
            cancelCalls.incrementAndGet()
        }

        override fun close() {
            closeCalls.incrementAndGet()
            path = null
        }

        override fun describe() = "falso"
    }

    private companion object {
        fun reply(text: String, status: Int = LlamaStatus.STOP) = LlamaResult(status, text, 120, 30, 1_000_000, 3_000_000)
    }

    private val schema = schemaObject("x" to schemaString())
    private lateinit var model: File
    private lateinit var engine: FakeEngine

    @Before
    fun setUp() {
        model = tmp.newFile("Qwen3-4B-Q4_K_M.gguf").also { it.writeText("GGUF") }
        engine = FakeEngine()
    }

    private fun llm(file: File? = model, awake: AwakeGuard = AwakeGuard.None) = LocalLlm(modelFile = { file }, engine = engine, threads = 4, awake = awake)

    private fun expectError(code: String, block: suspend () -> Unit): LlmException = runBlocking {
        try {
            block()
        } catch (e: LlmException) {
            assertEquals(e.message, code, e.code)
            return@runBlocking e
        }
        fail("devia falhar com $code")
        error("inalcançável")
    }

    @Test
    fun respondeComJsonEContaOsTokens() = runTest {
        val r = llm().askStructured("Você é a Lira.", "Oi", schema)
        assertEquals("oi", ((r.data as JsonObject)["x"] as JsonPrimitive).content)
        assertEquals("Qwen3-4B-Q4_K_M (no celular)", r.model)
        assertEquals(LlmUsage(120, 30), r.usage)
        assertEquals(model.absolutePath, engine.loadedPath())
    }

    @Test
    fun promptTemOFormatoDaQwen3_comRaciocinioDesligado_eEsquema() = runTest {
        llm().askStructured("Regras da Lira.", "Faça uma playlist", schema)
        val p = engine.requests.single().prompt
        assertTrue(p.startsWith("<|im_start|>system\nRegras da Lira."))
        assertTrue("o esquema também vai escrito no prompt", p.contains("JSON Schema"))
        assertTrue(p.contains("<|im_end|>\n<|im_start|>user\nFaça uma playlist<|im_end|>\n<|im_start|>assistant\n"))
        assertTrue("começa direto pela resposta", p.endsWith("<think>\n\n</think>\n\n"))
    }

    @Test
    fun pedidoLevaGramaticaThreadsELimiteDeTokens() = runTest {
        llm().askStructured("s", "u", schema, maxTokens = 16000)
        llm().askStructured("s", "u", schema, maxTokens = 10)
        llm().askStructured("s", "u", schema, maxTokens = 1500)
        val (grande, pequeno, medio) = engine.requests.toList()
        assertEquals(LocalLlm.MAX_NEW_TOKENS, grande.maxNewTokens)
        assertEquals(256, pequeno.maxNewTokens)
        assertEquals(1500, medio.maxNewTokens)
        assertEquals(4, grande.threads)
        assertEquals(JsonGrammar.fromSchema(schema), grande.grammar)
        assertEquals(0.7f, grande.temperature)
        assertEquals(20, grande.topK)
        assertEquals(0.8f, grande.topP)
    }

    @Test
    fun semModelo_pedeParaBaixar_semChamarOMotor() {
        for (file in listOf<File?>(null, File(tmp.root, "nao-existe.gguf"), tmp.newFile("vazio.gguf"))) {
            expectError("llm_not_configured") { llm(file).askStructured("s", "u", schema) }
        }
        assertTrue(engine.requests.isEmpty())
        assertNull(engine.loadedPath())
    }

    @Test
    fun erroAoCarregarOModeloChegaComOCodigoDoMotor() {
        engine.loadError = LlmException("sem dotprod", "llm_model")
        expectError("llm_model") { llm().askStructured("s", "u", schema) }
    }

    @Test
    fun esquemaQueAGramaticaNaoEntende_viraErroDePedido() {
        val strange = AppJson.parseToJsonElement("""{"anyOf":[{"type":"string"}]}""") as JsonObject
        expectError("llm_bad_request") { llm().askStructured("s", "u", strange) }
        assertTrue(engine.requests.isEmpty())
    }

    @Test
    fun cortadoNoLimite_comJsonIncompleto_viraTruncated() {
        engine.handler = { reply("""{"x":"abc""", LlamaStatus.MAX_TOKENS) }
        expectError("truncated") { llm().askStructured("s", "u", schema) }
    }

    @Test
    fun limiteAtingidoMasJsonCompleto_aproveita() = runTest {
        engine.handler = { reply("""{"x":"fechou"}""", LlamaStatus.MAX_TOKENS) }
        val r = llm().askStructured("s", "u", schema)
        assertEquals("fechou", ((r.data as JsonObject)["x"] as JsonPrimitive).content)
    }

    @Test
    fun textoSemJson_viraBadFormat() {
        engine.handler = { reply("desculpe, não sei") }
        expectError("bad_format") { llm().askStructured("s", "u", schema) }
    }

    @Test
    fun statusDoMotorViramErrosEmPortugues() {
        val cases = mapOf(
            LlamaStatus.ERR_CONTEXT to "llm_memory",
            LlamaStatus.ERR_PROMPT_TOO_LONG to "llm_bad_request",
            LlamaStatus.ERR_GRAMMAR to "llm_bad_request",
            LlamaStatus.CANCELLED to "llm_cancelled",
            LlamaStatus.ERR_DECODE to "llm_error",
            LlamaStatus.ERR_TOKENIZE to "llm_error",
            LlamaStatus.ERR_BUSY to "llm_error",
        )
        for ((status, code) in cases) {
            engine.handler = { reply("", status) }
            val e = expectError(code) { llm().askStructured("s", "u", schema) }
            assertFalse("mensagem em português, sem vazar o código cru: ${e.message}", e.message.isNullOrBlank())
        }
    }

    @Test
    fun guardaDeTelaFicaLigadoSoEnquantoGera() = runTest {
        val events = CopyOnWriteArrayList<String>()
        val guard = object : AwakeGuard {
            override suspend fun <T> hold(block: suspend () -> T): T {
                events += "liga"
                try {
                    return block()
                } finally {
                    events += "desliga"
                }
            }
        }
        engine.handler = {
            events += "gera"
            reply("""{"x":"a"}""")
        }
        llm(awake = guard).askStructured("s", "u", schema)
        assertEquals(listOf("liga", "gera", "desliga"), events.toList())
    }

    @Test
    fun guardaSoltaMesmoQuandoFalha() {
        val events = CopyOnWriteArrayList<String>()
        val guard = object : AwakeGuard {
            override suspend fun <T> hold(block: suspend () -> T): T {
                events += "liga"
                try {
                    return block()
                } finally {
                    events += "desliga"
                }
            }
        }
        engine.handler = { reply("", LlamaStatus.ERR_DECODE) }
        expectError("llm_error") { llm(awake = guard).askStructured("s", "u", schema) }
        assertEquals(listOf("liga", "desliga"), events.toList())
    }

    @Test
    fun duasPerguntasNaoRodamAoMesmoTempo() = runBlocking {
        val active = AtomicInteger()
        val peak = AtomicInteger()
        engine.handler = {
            peak.accumulateAndGet(active.incrementAndGet(), ::maxOf)
            Thread.sleep(60)
            active.decrementAndGet()
            reply("""{"x":"ok"}""")
        }
        val llm = llm()
        coroutineScope {
            listOf(async(Dispatchers.Default) { llm.askStructured("s", "1", schema) }, async(Dispatchers.Default) { llm.askStructured("s", "2", schema) }).awaitAll()
        }
        assertEquals(2, engine.requests.size)
        assertEquals("o motor só pode ter uma geração por vez", 1, peak.get())
    }

    @Test
    fun cancelarACoroutineInterrompeOMotor() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        engine.handler = {
            started.countDown()
            // Um motor de verdade só volta quando recebe o pedido de cancelamento.
            release.await(5, TimeUnit.SECONDS)
            reply("", LlamaStatus.CANCELLED)
        }
        val cancelCalls = engine.cancelCalls
        val job = launch(Dispatchers.Default) {
            try {
                llm().askStructured("s", "u", schema)
            } finally {
                // se o cancelamento do motor não tivesse acontecido, a espera acima teria estourado
            }
        }
        assertTrue("o motor começou", started.await(5, TimeUnit.SECONDS))
        // libera o motor só depois do cancelamento: simulamos a reação dele ao engine.cancel()
        val watcher = launch(Dispatchers.Default) {
            while (cancelCalls.get() == 0) delay(10)
            release.countDown()
        }
        job.cancel()
        job.join()
        watcher.join()
        assertTrue("engine.cancel() foi chamado", cancelCalls.get() >= 1)
        assertTrue(job.isCancelled)
    }

    @Test
    fun terminarNormalmente_naoCancelaOMotor() = runTest {
        llm().askStructured("s", "u", schema)
        assertEquals(0, engine.cancelCalls.get())
    }

    @Test
    fun release_cancelaEDescarrega() = runTest {
        val llm = llm()
        llm.askStructured("s", "u", schema)
        assertNotNull(engine.loadedPath())
        llm.release()
        assertEquals(1, engine.cancelCalls.get())
        assertEquals(1, engine.closeCalls.get())
        assertNull(engine.loadedPath())
    }

    @Test
    fun semUsoPorUmTempo_descarregaOModelo_eNovaPerguntaAdiaADescarga() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val llm = LocalLlm(modelFile = { model }, engine = engine, threads = 2, scope = scope, idleReleaseMs = 400)
            llm.askStructured("s", "u", schema)
            delay(250)
            llm.askStructured("s", "u", schema) // recomeça a contagem
            delay(250)
            assertEquals("ainda não passou o tempo desde a última pergunta", 0, engine.closeCalls.get())
            assertNotNull(engine.loadedPath())
            var waited = 0
            while (engine.closeCalls.get() == 0 && waited++ < 100) delay(20)
            assertEquals(1, engine.closeCalls.get())
            assertNull(engine.loadedPath())
            // e depois de descarregado, a próxima pergunta recarrega sozinha
            llm.askStructured("s", "u", schema)
            assertEquals(model.absolutePath, engine.loadedPath())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun semEscopo_nuncaDescarregaSozinho() = runBlocking {
        val llm = LocalLlm(modelFile = { model }, engine = engine, threads = 2, idleReleaseMs = 10)
        llm.askStructured("s", "u", schema)
        delay(150)
        assertEquals(0, engine.closeCalls.get())
        assertNotNull(engine.loadedPath())
    }

    @Test
    fun ponteirosEtiquetadosDoAndroid_naoSaoErro() {
        assertTrue(isLoadError(-1))
        assertTrue(isLoadError(-2))
        assertTrue(isLoadError(0))
        // No Android o heap devolve ponteiros como 0xb400007b12345678, que em Long são negativos.
        val tagged = 0xb400007b12345678uL.toLong()
        assertTrue(tagged < 0)
        assertFalse(isLoadError(tagged))
        assertFalse(isLoadError(0x7b12345678L))
        assertFalse(isLoadError(Long.MIN_VALUE))
    }

    @Test
    fun guardaOsNumerosDaUltimaResposta() = runTest {
        val llm = llm()
        assertNull(llm.lastStats)
        llm.askStructured("s", "u", schema)
        val s = llm.lastStats!!
        assertEquals(120.0, s.promptTokensPerSecond, 0.001)
        assertEquals(10.0, s.generationTokensPerSecond, 0.001)
    }

    @Test
    fun formatoChatMl() {
        assertEquals(
            "<|im_start|>system\nS<|im_end|>\n<|im_start|>user\nU<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n",
            LocalLlm.chatMl("S", "U"),
        )
    }
}

class SwitchingLocalTest {
    private class Fake(val name: String) : Llm {
        var calls = 0
        override suspend fun askStructured(system: String, user: String, schema: JsonObject, maxTokens: Int): LlmResponse {
            calls++
            return LlmResponse(JsonPrimitive(name), name, LlmUsage())
        }
    }

    private val schema = schemaObject("x" to schemaString())

    @Test
    fun escolherNoCelular_vaiParaOModeloLocal() = runTest {
        val settings = MemorySettings(llmProvider = PROVIDER_LOCAL)
        val local = Fake("local")
        val llm = SwitchingLlm(settings, Fake("claude"), Fake("aberto"), local)
        assertEquals("local", llm.askStructured("s", "u", schema).model)
        settings.llmProvider = PROVIDER_OPENAI
        assertEquals("aberto", llm.askStructured("s", "u", schema).model)
        settings.llmProvider = PROVIDER_CLAUDE
        assertEquals("claude", llm.askStructured("s", "u", schema).model)
        assertEquals(1, local.calls)
    }

    @Test
    fun semModeloLocalNaMontagem_dizOQueFazer() = runBlocking {
        val llm = SwitchingLlm(MemorySettings(llmProvider = PROVIDER_LOCAL), Fake("c"), Fake("a"))
        try {
            llm.askStructured("s", "u", schema)
            fail("devia falhar")
        } catch (e: LlmException) {
            assertEquals("llm_not_configured", e.code)
        }
    }

    @Test
    fun noCelular_prontoQuandoOArquivoExiste() {
        val settings = MemorySettings(llmProvider = PROVIDER_LOCAL)
        val secrets = MemorySecrets()
        assertFalse(isLlmReady(settings, secrets))
        assertFalse(isLlmReady(settings, secrets) { false })
        assertTrue(isLlmReady(settings, secrets) { true })
        settings.llmProvider = PROVIDER_OPENAI
        assertFalse("o arquivo do modelo não vale para o servidor aberto", isLlmReady(settings, secrets) { true })
    }
}

class ModelStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val server = MockWebServer()
    private lateinit var dir: File
    private lateinit var payload: ByteArray
    private lateinit var spec: ModelSpec

    @Before
    fun setUp() {
        dir = File(tmp.root, "models")
        payload = ByteArray(300_000) { (it * 31 % 251).toByte() }
        payload[0] = 'G'.code.toByte()
        payload[1] = 'G'.code.toByte()
        server.start()
        spec = ModelSpec("Teste", "teste.gguf", server.url("/modelo.gguf").toString(), payload.size.toLong(), sha(payload), "Apache 2.0")
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun store(space: Long = Long.MAX_VALUE, minImport: Long = 1000) =
        ModelStore(dir, OkHttpClient(), spec, freeSpace = { space }, minImportBytes = minImport)

    private fun body(bytes: ByteArray) = Buffer().write(bytes)

    /** Um servidor que entende Range, como o do Hugging Face. */
    private fun rangeServer(ignoreRange: Boolean = false) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")?.removePrefix("bytes=")?.substringBefore("-")?.toIntOrNull()
                return if (range != null && range > 0 && !ignoreRange) {
                    MockResponse().setResponseCode(206).setBody(body(payload.copyOfRange(range, payload.size)))
                        .setHeader("Content-Range", "bytes $range-${payload.size - 1}/${payload.size}")
                } else {
                    MockResponse().setBody(body(payload))
                }
            }
        }
    }

    @Test
    fun comecaSemModelo() {
        val s = store()
        assertEquals(ModelState.Missing, s.state.value)
        assertFalse(s.isReady())
        assertNull(s.readyFile())
    }

    @Test
    fun baixaConfereESalva() = runBlocking {
        rangeServer()
        val s = store()
        s.download()
        assertEquals(ModelState.Ready(payload.size.toLong(), false), s.state.value)
        assertTrue(s.isReady())
        assertEquals(sha(payload), sha(s.readyFile()!!.readBytes()))
        assertFalse("não sobra o arquivo parcial", File(dir, "teste.gguf.part").exists())
        assertEquals("sem Range na primeira vez começa do byte 0", "bytes=0-", server.takeRequest().getHeader("Range"))
    }

    @Test
    fun retomaDeOndeParou() = runBlocking {
        rangeServer()
        dir.mkdirs()
        File(dir, "teste.gguf.part").writeBytes(payload.copyOfRange(0, 100_000))
        val s = store()
        s.download()
        assertEquals("bytes=100000-", server.takeRequest().getHeader("Range"))
        assertEquals(sha(payload), sha(s.readyFile()!!.readBytes()))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun servidorQueIgnoraRange_recomecaDoZero() = runBlocking {
        rangeServer(ignoreRange = true)
        dir.mkdirs()
        File(dir, "teste.gguf.part").writeBytes(ByteArray(50_000) { 7 })
        val s = store()
        s.download()
        assertEquals("lixo do parcial antigo não pode sobrar", sha(payload), sha(s.readyFile()!!.readBytes()))
    }

    @Test
    fun arquivoCorrompido_naoEntra_eFalhaComMensagem() = runBlocking {
        val bad = payload.copyOf().also { it[1000] = (it[1000] + 1).toByte() }
        server.enqueue(MockResponse().setBody(body(bad)))
        val s = store()
        s.download()
        val state = s.state.value as ModelState.Failed
        assertTrue(state.message, state.message.contains("não confere"))
        assertFalse(s.isReady())
        assertFalse(File(dir, "teste.gguf.part").exists())
    }

    @Test
    fun conexaoQueCaiAntesDoFim_guardaOParcialParaRetomar() = runBlocking {
        server.enqueue(MockResponse().setBody(body(payload.copyOfRange(0, 120_000))))
        val s = store()
        s.download()
        val state = s.state.value as ModelState.Failed
        assertTrue(state.message, state.message.contains("continuar"))
        assertEquals(120_000L, File(dir, "teste.gguf.part").length())
        assertFalse(s.isReady())
    }

    @Test
    fun erroDoServidor_viraMensagem() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503))
        val s = store()
        s.download()
        assertTrue((s.state.value as ModelState.Failed).message.contains("503"))
    }

    @Test
    fun semEspaco_naoComecaABaixar() = runBlocking {
        val s = store(space = 1_000)
        s.download()
        assertTrue((s.state.value as ModelState.Failed).message.contains("Sem espaço"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun jaBaixado_naoBaixaDeNovo() = runBlocking {
        rangeServer()
        val s = store()
        s.download()
        s.download()
        assertEquals(1, server.requestCount)
    }

    @Test
    fun cancelar_guardaOParcial_eVoltaAEstadoEstavel() = runBlocking {
        server.enqueue(MockResponse().setBody(body(payload)).throttleBody(10_000, 100, TimeUnit.MILLISECONDS))
        val s = store()
        val job = launch(Dispatchers.Default) { s.download() }
        // espera chegar algum byte antes de cancelar
        var waited = 0
        while (!File(dir, "teste.gguf.part").exists() || File(dir, "teste.gguf.part").length() == 0L) {
            delay(20)
            if (++waited > 200) fail("o download nem começou")
        }
        job.cancel()
        job.join()
        assertEquals(ModelState.Missing, s.state.value)
        assertFalse(s.isReady())
        assertTrue("o parcial fica para retomar", File(dir, "teste.gguf.part").exists())
    }

    @Test
    fun importarArquivoGguf_valeComoProprio() = runBlocking {
        val s = store()
        s.importFrom(ByteArrayInputStream(("GGUF".toByteArray() + ByteArray(5000) { 1 })))
        assertEquals(ModelState.Ready(5004, true), s.state.value)
        assertTrue(s.isReady())
    }

    @Test
    fun importarArquivoQueNaoEGguf_ouEPequenoDemais_eRecusado() = runBlocking {
        val s = store()
        s.importFrom(ByteArrayInputStream(ByteArray(5000) { 1 }))
        assertTrue((s.state.value as ModelState.Failed).message.contains("GGUF"))
        s.importFrom(ByteArrayInputStream("GGUF".toByteArray() + ByteArray(10)))
        assertTrue((s.state.value as ModelState.Failed).message.contains("pequeno"))
        assertFalse(s.isReady())
        assertTrue("não sobra arquivo temporário", dir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun remover_apagaTudo() = runBlocking {
        rangeServer()
        dir.mkdirs()
        val s = store()
        s.download()
        File(dir, "teste.gguf.part").writeText("x")
        s.remove()
        assertEquals(ModelState.Missing, s.state.value)
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun umModeloJaNoLugar_apareceProntoNaProximaAbertura() = runBlocking {
        rangeServer()
        store().download()
        val again = store()
        assertEquals(ModelState.Ready(payload.size.toLong(), false), again.state.value)
    }

    @Test
    fun catalogo_temOsDadosPublicadosDoQwen3() {
        assertEquals("Qwen3-4B-Q4_K_M.gguf", QWEN3_4B.fileName)
        assertEquals(2_497_280_256L, QWEN3_4B.sizeBytes)
        assertEquals(64, QWEN3_4B.sha256.length)
        assertTrue(QWEN3_4B.url.startsWith("https://huggingface.co/Qwen/Qwen3-4B-GGUF/resolve/main/"))
        assertTrue(QWEN3_4B.url.endsWith(QWEN3_4B.fileName))
    }

    @Test
    fun formatoDeTamanho() {
        assertEquals("2,5 GB", formatBytes(2_497_280_256L))
        assertEquals("300 MB", formatBytes(300_000_000))
        assertEquals("5 KB", formatBytes(5_000))
    }
}
