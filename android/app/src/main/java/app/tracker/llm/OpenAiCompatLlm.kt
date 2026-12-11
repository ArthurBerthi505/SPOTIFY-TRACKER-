package app.tracker.llm

import app.tracker.core.AppJson
import app.tracker.data.SecretKeys
import app.tracker.data.Secrets
import app.tracker.data.Settings
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** Teto de tokens pedido a servidores de modelo aberto: vários recusam valores maiores que o limite do modelo. */
private const val MAX_OUTPUT_TOKENS = 8192

/** Cliente com prazos longos: um modelo rodando no seu PC, sem GPU, pode levar minutos para responder. */
internal fun defaultLlmHttp(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(15, TimeUnit.SECONDS)
    .writeTimeout(30, TimeUnit.SECONDS)
    .readTimeout(10, TimeUnit.MINUTES)
    .build()

/**
 * Qualquer servidor que fale o formato "chat completions" da OpenAI e rode um modelo aberto: Ollama, LM Studio,
 * llama.cpp, vLLM, Groq, OpenRouter... O celular fala direto com ele; nada passa por servidor nosso.
 *
 * Servidores diferem no suporte a saída estruturada, então o pedido recua sozinho: primeiro `json_schema`
 * (o servidor força o formato), depois `json_object` (só garante JSON) e por fim texto puro. Em todos os casos o
 * esquema também vai escrito no prompt, e a resposta é lida com tolerância (cercas de markdown, blocos <think>).
 */
class OpenAiCompatLlm(
    private val secrets: Secrets,
    private val settings: Settings,
    private val http: OkHttpClient = defaultLlmHttp(),
) : Llm {
    private enum class FormatMode {
        JSON_SCHEMA,
        JSON_OBJECT,
        NONE,
        ;

        fun next(): FormatMode? = entries.getOrNull(ordinal + 1)
    }

    /** O servidor não aceitou o `response_format` pedido: tentar um formato mais simples. */
    private class FormatRejected(val detail: String) : Exception(detail)

    // Lembra, por servidor+modelo, até onde foi preciso recuar, para não repetir tentativas que já falharam.
    private val startMode = ConcurrentHashMap<String, FormatMode>()

    override suspend fun askStructured(system: String, user: String, schema: JsonObject, maxTokens: Int): LlmResponse {
        val base = normalizeBaseUrl(settings.openAiBaseUrl)
        val model = settings.openAiModel.trim()
        if (model.isEmpty()) throw LlmException("Falta o nome do modelo. Preencha em Configurações.", "llm_not_configured")
        val key = secrets.get(SecretKeys.OPENAI_KEY)?.trim().orEmpty()

        val cacheKey = "$base|$model"
        var mode = startMode[cacheKey] ?: FormatMode.JSON_SCHEMA
        while (true) {
            try {
                return send(base, model, key, system, user, schema, maxTokens, mode)
            } catch (e: FormatRejected) {
                mode = mode.next() ?: throw LlmException("O servidor recusou o pedido: ${e.detail}", "llm_bad_request")
                startMode[cacheKey] = mode
            }
        }
    }

    private suspend fun send(
        base: HttpUrl,
        model: String,
        key: String,
        system: String,
        user: String,
        schema: JsonObject,
        maxTokens: Int,
        mode: FormatMode,
    ): LlmResponse {
        val body = buildJsonObject {
            put("model", model)
            put(
                "messages",
                buildJsonArray {
                    add(message("system", system + schemaInstruction(schema)))
                    add(message("user", user))
                },
            )
            put("max_tokens", minOf(maxTokens, MAX_OUTPUT_TOKENS))
            put("stream", false)
            when (mode) {
                FormatMode.JSON_SCHEMA -> put(
                    "response_format",
                    buildJsonObject {
                        put("type", "json_schema")
                        put(
                            "json_schema",
                            buildJsonObject {
                                put("name", "resposta")
                                put("strict", true)
                                put("schema", schema)
                            },
                        )
                    },
                )
                FormatMode.JSON_OBJECT -> put("response_format", buildJsonObject { put("type", "json_object") })
                FormatMode.NONE -> Unit
            }
        }
        val request = Request.Builder()
            .url(base.newBuilder().addPathSegments("chat/completions").build())
            .header("Accept", "application/json")
            .apply { if (key.isNotEmpty()) header("Authorization", "Bearer $key") }
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()

        val reply = try {
            withContext(Dispatchers.IO) {
                http.newCall(request).await().use { r -> Reply(r.code, r.body?.string().orEmpty(), r.header("Retry-After")) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw connectionError(e, base)
        }

        if (reply.code !in 200..299) throw httpError(reply, model, mode)
        return parseReply(reply.body, model)
    }

    private class Reply(val code: Int, val body: String, val retryAfter: String?)

    private fun message(role: String, content: String) = buildJsonObject {
        put("role", role)
        put("content", content)
    }

    private fun httpError(r: Reply, model: String, mode: FormatMode): Exception {
        val detail = errorDetail(r.body)
        return when (r.code) {
            400, 422 -> if (mode != FormatMode.NONE && FORMAT_COMPLAINT.containsMatchIn(detail)) {
                FormatRejected(detail)
            } else {
                LlmException("O servidor recusou o pedido: $detail", "llm_bad_request")
            }
            401 -> LlmException("O servidor recusou a chave (não autorizado). Confira a chave em Configurações.", "llm_not_configured")
            403 -> LlmException("O servidor negou o acesso ($detail). Confira a chave e as permissões da conta.", "llm_forbidden")
            404 -> LlmException(
                "Servidor ou modelo não encontrado: $model. Confira o endereço (costuma terminar em /v1) e o nome do modelo. No Ollama, rode “ollama pull $model”.",
                "llm_model",
            )
            408, 504 -> LlmException("O servidor demorou demais para responder. Tente de novo ou use um modelo menor.", "llm_timeout")
            429 -> {
                val wait = r.retryAfter?.trim()?.toLongOrNull()?.let { " Tente de novo em ${it}s." }.orEmpty()
                LlmException("Limite de uso do servidor atingido (planos gratuitos têm limite por minuto e por dia).$wait", "llm_rate_limit")
            }
            else -> LlmException("Erro do servidor do modelo (${r.code}): $detail", "llm_error")
        }
    }

    private fun parseReply(text: String, model: String): LlmResponse {
        val notOpenAi = { LlmException("O servidor respondeu algo que não parece a API da OpenAI. Confira o endereço em Configurações (costuma terminar em /v1).", "llm_error") }
        val root = try {
            AppJson.parseToJsonElement(text) as? JsonObject
        } catch (e: Exception) {
            null
        } ?: throw notOpenAi()
        val choice = (root["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: throw notOpenAi()

        when ((choice["finish_reason"] as? JsonPrimitive)?.contentOrNull) {
            "length" -> throw LlmException("A resposta do modelo foi cortada. Peça menos músicas, ou use um modelo com mais espaço de resposta.", "truncated")
            "content_filter" -> throw LlmException("O modelo recusou esta solicitação. Tente reformular o pedido.", "refusal")
        }
        val msg = choice["message"] as? JsonObject
        val content = contentText(msg?.get("content"))
        if (content.isBlank()) {
            val refusal = (msg?.get("refusal") as? JsonPrimitive)?.contentOrNull
            if (!refusal.isNullOrBlank()) throw LlmException("O modelo recusou esta solicitação. Tente reformular o pedido.", "refusal")
            throw LlmException("O modelo não devolveu texto. Tente de novo ou use outro modelo.", "bad_format")
        }
        val data = extractJson(content)
            ?: throw LlmException("O modelo não devolveu a resposta no formato esperado. Modelos pequenos às vezes erram: tente de novo ou use um modelo maior.", "bad_format")

        val usage = root["usage"] as? JsonObject
        return LlmResponse(
            data = data,
            model = (root["model"] as? JsonPrimitive)?.contentOrNull ?: model,
            usage = LlmUsage(
                (usage?.get("prompt_tokens") as? JsonPrimitive)?.longOrNull ?: 0,
                (usage?.get("completion_tokens") as? JsonPrimitive)?.longOrNull ?: 0,
            ),
        )
    }

    private fun contentText(c: JsonElement?): String = when (c) {
        is JsonPrimitive -> if (c.isString) c.content else ""
        // Alguns servidores devolvem a mensagem em partes: [{"type":"text","text":"..."}]
        is JsonArray -> c.joinToString("") { ((it as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull.orEmpty() }
        else -> ""
    }

    private fun connectionError(e: IOException, base: HttpUrl): LlmException {
        val where = base.host + if (base.port != 80 && base.port != 443) ":${base.port}" else ""
        return when (e) {
            is UnknownHostException -> LlmException("Não encontrei o endereço $where. Confira o endereço do servidor em Configurações.", "llm_connection")
            is SocketTimeoutException -> LlmException(
                "O servidor $where demorou demais para responder. Modelos grandes em computador fraco podem levar minutos; tente um modelo menor.",
                "llm_timeout",
            )
            is SocketException -> LlmException(
                "Não consegui conectar a $where. Confira se o servidor está ligado, o endereço e a porta, e se o celular está na mesma rede Wi-Fi do computador.",
                "llm_connection",
            )
            is SSLException -> LlmException("Falha de segurança (HTTPS) ao falar com $where: ${e.message}", "llm_connection")
            else -> LlmException("Não consegui falar com $where: ${e.message}", "llm_connection")
        }
    }

    internal companion object {
        // Só um 400 que reclama do formato pedido justifica tentar de novo com um formato mais simples.
        private val FORMAT_COMPLAINT = Regex("response[_ ]format|json[_ ]schema|json[_ ]object|structured|grammar|schema", RegexOption.IGNORE_CASE)

        fun schemaInstruction(schema: JsonObject): String =
            "\n\nResponda SOMENTE com um objeto JSON válido, sem markdown e sem nenhum texto antes ou depois, " +
                "que siga exatamente este JSON Schema:\n$schema"

        private fun errorDetail(body: String): String {
            val el = try {
                AppJson.parseToJsonElement(body)
            } catch (e: Exception) {
                null
            }
            val fromJson = when (el) {
                is JsonObject -> {
                    val err = el["error"]
                    when {
                        err is JsonObject -> (err["message"] as? JsonPrimitive)?.contentOrNull
                        err is JsonPrimitive -> err.contentOrNull // Ollama: {"error":"model ... not found"}
                        else -> (el["message"] as? JsonPrimitive)?.contentOrNull ?: (el["detail"] as? JsonPrimitive)?.contentOrNull
                    }
                }
                else -> null
            }
            return (fromJson ?: body).trim().replace(Regex("\\s+"), " ").take(300).ifEmpty { "sem detalhes" }
        }
    }
}

private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    enqueue(
        object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                if (cont.isActive) cont.resume(response) else response.close()
            }
        },
    )
}

/**
 * Tira o JSON de uma resposta de texto: ignora blocos <think>, cercas de markdown e conversa antes ou depois.
 * Devolve nulo se não houver um objeto JSON válido.
 */
internal fun extractJson(raw: String): JsonElement? {
    var s = raw.replace(Regex("<think>.*?</think>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)), "").trim()
    if (!s.startsWith("{")) {
        Regex("```(?:json)?\\s*(.*?)```", RegexOption.DOT_MATCHES_ALL).find(s)?.let { s = it.groupValues[1].trim() }
    }
    val start = s.indexOf('{')
    val end = s.lastIndexOf('}')
    if (start < 0 || end <= start) return null
    return try {
        AppJson.parseToJsonElement(s.substring(start, end + 1)).takeIf { it is JsonObject }
    } catch (e: Exception) {
        null
    }
}

/** Endereços que são da sua própria rede ou do próprio aparelho: os únicos onde se aceita http sem criptografia. */
internal fun isPrivateHost(host: String): Boolean {
    val h = host.lowercase().trim('[', ']')
    if (h == "localhost" || h.endsWith(".localhost") || h == "::1") return true
    Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""").matchEntire(h)?.let { m ->
        val o = m.groupValues.drop(1).map { it.toInt() }
        if (o.any { it > 255 }) return false
        return o[0] == 127 || o[0] == 10 || (o[0] == 172 && o[1] in 16..31) || (o[0] == 192 && o[1] == 168) ||
            (o[0] == 169 && o[1] == 254) || (o[0] == 100 && o[1] in 64..127) // 100.64/10: Tailscale
    }
    if (h.contains(':')) return h.startsWith("fc") || h.startsWith("fd") || h.startsWith("fe80")
    return !h.contains('.') || h.endsWith(".local") || h.endsWith(".lan") || h.endsWith(".home.arpa") || h.endsWith(".ts.net")
}

/**
 * Endereço digitado em Configurações → base da API (termina em /v1 quando o usuário não informou caminho).
 * Sem esquema: http na rede local, https fora dela. http fora da rede local é recusado: a chave e o gosto musical
 * iriam sem criptografia.
 */
internal fun normalizeBaseUrl(raw: String): HttpUrl {
    // Só espaços: aparar "/" aqui comeria as barras do próprio "http://" e deixaria "http:" virar o nome de um servidor.
    // As barras do fim do caminho saem mais abaixo, já com o endereço lido.
    val t = raw.trim()
    if (t.isEmpty()) throw LlmException("Falta o endereço do servidor do modelo. Preencha em Configurações.", "llm_not_configured")
    val hasScheme = t.contains("://")
    val parsed = (if (hasScheme) t else "http://$t").toHttpUrlOrNull()
        ?: throw LlmException("O endereço do servidor não é válido: “$t”.", "llm_not_configured")
    val url = if (!hasScheme && !isPrivateHost(parsed.host)) parsed.newBuilder().scheme("https").build() else parsed
    if (url.scheme == "http" && !isPrivateHost(url.host)) {
        throw LlmException(
            "Para servidores fora da sua rede local, use https:// no endereço (sem isso a chave e o seu gosto musical viajariam sem criptografia).",
            "llm_not_configured",
        )
    }
    val path = url.encodedPath.trimEnd('/').removeSuffix("/chat/completions").ifEmpty { "/v1" }
    return url.newBuilder().encodedPath(path).query(null).fragment(null).build()
}
