package app.tracker.spotify

import app.tracker.core.AppJson
import app.tracker.core.get
import app.tracker.core.str
import java.io.IOException
import kotlin.math.ceil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Chamada autenticada à Web API do Spotify.
 *  - renova o token em 401 (uma vez);
 *  - respeita Retry-After em 429;
 *  - repete 5xx com espera crescente.
 */
class SpotifyClient(
    private val auth: TokenSource,
    private val http: OkHttpClient,
    private val base: String = "https://api.spotify.com/v1",
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    suspend fun get(path: String, query: Map<String, Any?> = emptyMap()): JsonElement? = call("GET", path, query, null)

    suspend fun post(path: String, body: JsonElement): JsonElement? = call("POST", path, emptyMap(), body)

    private suspend fun call(method: String, path: String, query: Map<String, Any?>, body: JsonElement?): JsonElement? {
        val url = (if (path.startsWith("http")) path else base + path).toHttpUrl().newBuilder().apply {
            query.forEach { (k, v) -> if (v != null) setQueryParameter(k, v.toString()) }
        }.build()
        val payload = body?.let { AppJson.encodeToString(JsonElement.serializer(), it).toRequestBody(JSON) }

        var invalid: String? = null
        var refreshedOn401 = false

        for (attempt in 0 until MAX_ATTEMPTS) {
            val token = auth.accessToken(invalid)
            invalid = null
            val request = Request.Builder().url(url).header("Authorization", "Bearer $token").method(method, payload).build()

            val reply = try {
                withContext(Dispatchers.IO) {
                    http.newCall(request).execute().use { Reply(it.code, it.header("Retry-After"), it.body?.string().orEmpty()) }
                }
            } catch (e: IOException) {
                throw SpotifyException(0, "Sem conexão com o Spotify. Verifique a internet.", path)
            }

            if (reply.code in 200..299) {
                return if (reply.code == 204 || reply.text.isBlank()) null else AppJson.parseToJsonElement(reply.text)
            }
            if (reply.code == 401 && !refreshedOn401) {
                refreshedOn401 = true
                invalid = token
                continue
            }
            if (reply.code == 429) {
                val wait = reply.retryAfter?.toDoubleOrNull() ?: 1.0
                if (wait > MAX_WAIT_S) {
                    throw SpotifyException(429, "Limite de requisições do Spotify atingido. Tente de novo em ${ceil(wait / 60).toInt()} min.", path)
                }
                sleep(((wait + 0.5) * 1000).toLong())
                continue
            }
            if (reply.code >= 500 && attempt < MAX_ATTEMPTS - 1) {
                sleep(500L shl attempt)
                continue
            }
            val message = runCatching { AppJson.parseToJsonElement(reply.text)["error"]["message"].str() }.getOrNull()
            throw SpotifyException(reply.code, message ?: "Erro ${reply.code} do Spotify", path)
        }
        throw SpotifyException(0, "O Spotify não respondeu após várias tentativas.", path)
    }

    private class Reply(val code: Int, val retryAfter: String?, val text: String)

    private companion object {
        const val MAX_ATTEMPTS = 6
        const val MAX_WAIT_S = 60.0
        val JSON = "application/json".toMediaType()
    }
}
