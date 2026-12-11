package app.tracker

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import app.tracker.data.Database
import app.tracker.data.TrackerDb
import java.util.concurrent.CopyOnWriteArrayList
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer

object TestEnv {
    val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    /** Banco em memória: nasce limpo em cada teste e some ao fechar. */
    fun memoryDb() = Database(TrackerDb(context, null))
}

/** Id de faixa do Spotify (22 caracteres alfanuméricos) a partir de um número. */
fun trackId(n: Int) = "T" + n.toString().padStart(21, '0')

fun Request.bodyText(): String = body?.let { b -> Buffer().also { b.writeTo(it) }.readUtf8() }.orEmpty()

/**
 * Um Spotify de mentira: responde no próprio OkHttp, sem rede. As rotas são testadas na ordem; a primeira que casa vence,
 * então um teste registra as suas antes das padrão. Rota sem resposta devolve 404 (e o teste enxerga isso).
 */
class FakeSpotify : Interceptor {
    private class Route(val pattern: Regex, val handler: (Request) -> Pair<Int, String>)

    private val routes = CopyOnWriteArrayList<Route>()

    /** "MÉTODO /caminho" de cada chamada, na ordem. */
    val calls = CopyOnWriteArrayList<String>()

    val requests = CopyOnWriteArrayList<Request>()

    fun on(pattern: String, handler: (Request) -> Pair<Int, String>) {
        routes += Route(Regex(pattern), handler)
    }

    fun on(pattern: String, code: Int, body: String) = on(pattern) { code to body }

    fun count(pattern: String) = calls.count { Regex(pattern).matches(it) }

    fun client(): OkHttpClient = OkHttpClient.Builder().addInterceptor(this).build()

    override fun intercept(chain: Interceptor.Chain): Response {
        val req = chain.request()
        val key = "${req.method} ${req.url.encodedPath}"
        calls += key
        requests += req
        val (code, body) = routes.firstOrNull { it.pattern.matches(key) }?.handler?.invoke(req)
            ?: (404 to """{"error":{"status":404,"message":"sem rota para $key"}}""")
        return Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("fake")
            .header("Content-Type", "application/json")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()
    }
}
