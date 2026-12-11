package app.tracker

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.tracker.llm.ANALYSIS_SCHEMA
import app.tracker.llm.ANALYSIS_SYSTEM
import app.tracker.llm.LlamaRequest
import app.tracker.llm.LlamaStatus
import app.tracker.llm.LlmException
import app.tracker.llm.LocalLlm
import app.tracker.llm.NativeLlamaEngine
import app.tracker.llm.PLAYLIST_SCHEMA
import app.tracker.llm.PLAYLIST_SYSTEM
import app.tracker.llm.QWEN3_4B
import app.tracker.llm.parseAnalysis
import app.tracker.llm.parsePlaylistDraft
import app.tracker.llm.schemaObject
import app.tracker.llm.schemaString
import java.io.File
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * O modelo de IA rodando de verdade dentro do aparelho (llama.cpp via JNI).
 *
 * Os dois primeiros blocos não precisam do modelo: provam que a biblioteca nativa carrega neste processador e que arquivos
 * ruins são recusados com erro claro. Os demais usam o Qwen3-4B de verdade e são PULADOS (não falham) se o arquivo não
 * estiver na pasta do app (files/models/). Eles também registram a velocidade no logcat (etiqueta ModelOnDeviceTest),
 * que é o que a documentação cita.
 */
@RunWith(AndroidJUnit4::class)
class ModelOnDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val modelFile = File(File(context.filesDir, "models"), QWEN3_4B.fileName)

    private fun requireModel() = assumeTrue(
        "o modelo não está no aparelho (${modelFile.name}); copie-o para files/models/ do app para rodar estes testes",
        modelFile.isFile && modelFile.length() == QWEN3_4B.sizeBytes,
    )

    private fun log(msg: String) {
        Log.i(TAG, msg)
        println("$TAG: $msg")
    }

    /** Memória residente do processo, em MB (linha VmRSS de /proc/self/status). */
    private fun rssMb(): Long = File("/proc/self/status").readLines().first { it.startsWith("VmRSS:") }.filter { it.isDigit() }.toLong() / 1024

    private fun newLlm(threads: Int = LocalLlm.defaultThreads(), repack: Boolean = false) =
        LocalLlm(modelFile = { modelFile }, engine = NativeLlamaEngine(repack), threads = threads)

    @Test
    fun bibliotecaNativaCarrega_eRelataOProcessador() {
        val info = NativeLlamaEngine().describe()
        log("CPU: $info")
        assertTrue("o ggml deveria usar NEON e DOTPROD neste aparelho: $info", info.contains("NEON") && info.contains("DOTPROD"))
    }

    @Test
    fun arquivoInexistenteOuQueNaoEModelo_eRecusadoComErroClaro() {
        val engine = NativeLlamaEngine()
        for (path in listOf("/nao/existe/modelo.gguf", File(context.cacheDir, "lixo.gguf").also { it.writeText("isto não é um modelo") }.absolutePath)) {
            try {
                engine.load(path)
                fail("devia recusar $path")
            } catch (e: LlmException) {
                assertEquals(e.message, "llm_model", e.code)
                assertTrue(e.message, e.message!!.contains("modelo"))
            }
        }
        assertEquals(null, engine.loadedPath())
        engine.close()
    }

    @Test
    fun geraUmaPlaylist_queOParserDoAppAceita() = runBlocking {
        requireModel()
        val llm = newLlm()
        val before = rssMb()
        val t0 = System.nanoTime()
        val r = llm.askStructured(
            PLAYLIST_SYSTEM,
            "Monte uma playlist com 6 músicas sobre o tema: rock brasileiro dos anos 90. Para cada música, explique em uma frase por que ela entra.",
            PLAYLIST_SCHEMA,
            2048,
        )
        val seconds = (System.nanoTime() - t0) / 1e9
        val draft = parsePlaylistDraft(r.data)
        val s = llm.lastStats!!
        log(
            "PLAYLIST: %.1fs no total | prompt %d tok a %.1f tok/s | geração %d tok a %.1f tok/s | RSS %d→%d MB".format(
                seconds, s.promptTokens, s.promptTokensPerSecond, s.generatedTokens, s.generationTokensPerSecond, before, rssMb(),
            ),
        )
        log("PLAYLIST: '${draft.name}' — ${draft.description}")
        draft.tracks.forEachIndexed { i, t -> log("PLAYLIST ${i + 1}: ${t.title} — ${t.artist} (${t.why})") }
        assertTrue("nome da playlist", draft.name.isNotBlank())
        assertTrue("devolveu músicas: ${draft.tracks.size}", draft.tracks.size >= 3)
        assertTrue(draft.tracks.all { it.title.isNotBlank() && it.artist.isNotBlank() })
        llm.release()
    }

    @Test
    fun geraAAnaliseDoPerfil_queOParserDoAppAceita() = runBlocking {
        requireModel()
        val llm = newLlm()
        val profile = """
            Período: últimos 6 meses. 4.210 reproduções, 38 dias com música, 61% à noite.
            Artistas mais ouvidos: Legião Urbana (212), Djavan (180), Tim Maia (143), Cazuza (97), Gilberto Gil (88).
            Gêneros: mpb (41%), rock brasileiro (28%), soul (11%), samba (6%).
            Músicas mais ouvidas: Tempo Perdido, Oceano, Azul da Cor do Mar, Exagerado, Andar com Fé.
            Hábitos: ouve mais entre 22h e 1h; ouve álbuns inteiros aos domingos; 18% das músicas são repetidas no mesmo dia.
        """.trimIndent()
        val t0 = System.nanoTime()
        val r = llm.askStructured(ANALYSIS_SYSTEM, "<dados>\n$profile\n</dados>\n\nFaça a análise do meu perfil de escuta.", ANALYSIS_SCHEMA, 3072)
        val seconds = (System.nanoTime() - t0) / 1e9
        val analysis = parseAnalysis(r.data)
        val s = llm.lastStats!!
        log(
            "ANALISE: %.1fs no total | prompt %d tok a %.1f tok/s | geração %d tok a %.1f tok/s".format(
                seconds, s.promptTokens, s.promptTokensPerSecond, s.generatedTokens, s.generationTokensPerSecond,
            ),
        )
        log("ANALISE: '${analysis.headline}' | ${analysis.sections.size} seções")
        log("ANALISE personalidade: ${analysis.personality}")
        analysis.sections.forEach { log("ANALISE seção '${it.title}': ${it.body}") }
        log("ANALISE destaques: ${analysis.highlights} | pontos cegos: ${analysis.blindSpots}")
        assertTrue(analysis.headline.isNotBlank())
        assertTrue(analysis.sections.isNotEmpty())
        llm.release()
    }

    @Test
    fun acentosEEmojiAtravessamOJni() = runBlocking {
        requireModel()
        val llm = newLlm()
        val r = llm.askStructured(
            "Você é a Lira, uma assistente musical.",
            "Escreva uma frase curta sobre coração e ração 🎵 usando acentos e o emoji 🎶.",
            schemaObject("frase" to schemaString()),
            300,
        )
        val frase = ((r.data as JsonObject)["frase"] as JsonPrimitive).content
        log("UTF8: $frase")
        assertTrue(frase.isNotBlank())
        assertTrue("não pode haver o caractere de substituição de UTF-8 inválido: $frase", !frase.contains('�'))
        llm.release()
    }

    @Test
    fun cancelarNoMeioParaRapido_eOMotorContinuaUsavel() = runBlocking {
        requireModel()
        val llm = newLlm()
        var cancelledAfterMs = -1L
        val job = launch(Dispatchers.Default) {
            llm.askStructured(PLAYLIST_SYSTEM, "Monte uma playlist com 40 músicas de MPB, com um comentário longo em cada uma.", PLAYLIST_SCHEMA, 4096)
        }
        delay(8_000)
        val t0 = System.nanoTime()
        job.cancel()
        job.join()
        cancelledAfterMs = (System.nanoTime() - t0) / 1_000_000
        log("CANCELAR: parou em $cancelledAfterMs ms depois do pedido")
        assertTrue(job.isCancelled)
        assertTrue("devia parar em poucos segundos, levou $cancelledAfterMs ms", cancelledAfterMs < 10_000)

        // Depois de cancelar, uma pergunta nova tem que funcionar normalmente.
        val r = llm.askStructured("Responda em JSON.", "Diga olá em uma frase curta.", schemaObject("mensagem" to schemaString()), 200)
        assertNotNull(((r.data as JsonObject)["mensagem"] as JsonPrimitive).content)
        llm.release()
    }

    @Test
    fun medirVelocidadePorQuantidadeDeThreads() = runBlocking {
        requireModel()
        for (threads in listOf(3, 4, 6, 8)) {
            val llm = newLlm(threads)
            llm.askStructured("Responda em JSON.", "Liste cinco gêneros musicais brasileiros, com uma frase sobre cada um.", schemaObject("texto" to schemaString()), 160)
            val s = llm.lastStats!!
            log("THREADS=$threads: prompt %.1f tok/s | geração %.1f tok/s (%d tok)".format(s.promptTokensPerSecond, s.generationTokensPerSecond, s.generatedTokens))
            llm.release()
        }
    }

    @Test
    fun medirReorganizacaoDosPesos_velocidadeEMemoria() = runBlocking {
        requireModel()
        for (repack in listOf(true, false)) {
            val llm = newLlm(repack = repack)
            val rssBefore = rssMb()
            val t0 = System.nanoTime()
            llm.askStructured("Responda em JSON.", "Liste cinco gêneros musicais brasileiros, com uma frase sobre cada um.", schemaObject("texto" to schemaString()), 200)
            val total = (System.nanoTime() - t0) / 1e9
            val rssAfter = rssMb()
            val s = llm.lastStats!!
            log(
                "REPACK=$repack: total %.1fs | prompt %d tok a %.1f tok/s | geração %d tok a %.1f tok/s | RSS %d→%d MB".format(
                    total, s.promptTokens, s.promptTokensPerSecond, s.generatedTokens, s.generationTokensPerSecond, rssBefore, rssAfter,
                ),
            )
            llm.release()
            log("REPACK=$repack: depois de descarregar, RSS ${rssMb()} MB")
        }
    }

    @Test
    fun motorDireto_semGramatica_terminaPeloLimiteOuPeloFim() {
        requireModel()
        val engine = NativeLlamaEngine()
        engine.load(modelFile.absolutePath)
        val r = engine.complete(
            LlamaRequest(
                prompt = LocalLlm.chatMl("Responda em uma palavra.", "Qual é a capital do Brasil?"),
                grammar = null,
                maxNewTokens = 40,
                threads = LocalLlm.defaultThreads(),
                temperature = 0f,
            ),
        )
        log("DIRETO: status=${r.status} texto='${r.text.trim()}' (${r.generatedTokens} tok)")
        assertTrue(r.status == LlamaStatus.STOP || r.status == LlamaStatus.MAX_TOKENS)
        assertTrue("Brasília deveria aparecer: '${r.text}'", r.text.contains("Bras", ignoreCase = true))
        engine.close()
    }

    private companion object {
        const val TAG = "ModelOnDeviceTest"
    }
}
