package app.tracker.llm

import app.tracker.core.AppJson
import app.tracker.data.SecretKeys
import app.tracker.data.Secrets
import app.tracker.data.Settings
import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.errors.BadRequestException
import com.anthropic.errors.NotFoundException
import com.anthropic.errors.PermissionDeniedException
import com.anthropic.errors.RateLimitException
import com.anthropic.errors.UnauthorizedException
import com.anthropic.models.beta.AnthropicBeta
import com.anthropic.models.beta.messages.BetaJsonOutputFormat
import com.anthropic.models.beta.messages.BetaOutputConfig
import com.anthropic.models.beta.messages.BetaThinkingConfigAdaptive
import com.anthropic.models.beta.messages.MessageCreateParams
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

// Se o classificador de segurança recusar um pedido inofensivo por engano, a API refaz a chamada em outro modelo,
// no mesmo request. Só os modelos que suportam esse recurso recebem o parâmetro.
private val FALLBACK_MODELS = setOf("claude-opus-5-5", "claude-opus-5", "claude-sonnet-5-5", "claude-fable-5-2", "claude-fable-5-1")

/** JSON do kotlinx → tipos simples (Map, List, String, Number, Boolean) que o SDK transforma em JsonValue. */
internal fun JsonElement.toPlain(): Any? = when (this) {
    is JsonNull -> null
    is JsonPrimitive -> if (isString) content else booleanOrNull ?: longOrNull ?: doubleOrNull ?: content
    is JsonArray -> map { it.toPlain() }
    is JsonObject -> mapValues { it.value.toPlain() }
}

/**
 * O Claude, via SDK oficial, com a chave do usuário (guardada cifrada no aparelho). Nada passa por servidor nosso:
 * o celular fala direto com a API da Anthropic.
 * [clientFactory] existe para os testes apontarem o SDK para um servidor falso.
 */
class ClaudeLlm(
    private val secrets: Secrets,
    private val settings: Settings,
    private val clientFactory: (apiKey: String) -> AnthropicClient = { key -> AnthropicOkHttpClient.builder().apiKey(key).build() },
) : Llm {
    private var clientKey: String? = null
    private var client: AnthropicClient? = null

    @Synchronized
    private fun clientFor(apiKey: String): AnthropicClient {
        if (client == null || clientKey != apiKey) {
            client?.close()
            client = clientFactory(apiKey)
            clientKey = apiKey
        }
        return client!!
    }

    internal fun buildParams(model: String, system: String, user: String, schema: JsonObject, maxTokens: Int): MessageCreateParams {
        val format = BetaJsonOutputFormat.builder()
            .schema(
                BetaJsonOutputFormat.Schema.builder()
                    .additionalProperties(schema.mapValues { JsonValue.from(it.value.toPlain()) })
                    .build(),
            )
            .build()
        val builder = MessageCreateParams.builder()
            .model(model)
            .maxTokens(maxTokens.toLong())
            .thinking(BetaThinkingConfigAdaptive.builder().build())
            .outputConfig(BetaOutputConfig.builder().effort(BetaOutputConfig.Effort.MEDIUM).format(format).build())
            .system(system)
            .addUserMessage(user)
        if (model in FALLBACK_MODELS) builder.fallbacksDefault().addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01)
        return builder.build()
    }

    override suspend fun askStructured(system: String, user: String, schema: JsonObject, maxTokens: Int): LlmResponse {
        val apiKey = secrets.get(SecretKeys.CLAUDE_KEY)?.trim().orEmpty()
        if (apiKey.isEmpty()) throw LlmException("Falta a chave da API do Claude. Cole a sua em Configurações.", "llm_not_configured")
        val model = settings.claudeModel

        // create() e não um parse automático: assim o stop_reason é lido ANTES de interpretar o JSON, e uma recusa
        // vira uma mensagem clara em vez de um erro de parsing.
        val message = try {
            val params = buildParams(model, system, user, schema, maxTokens)
            runInterruptible(Dispatchers.IO) { clientFor(apiKey).beta().messages().create(params) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw translate(e, model)
        }

        when (message.stopReason().map { it.asString() }.orElse("")) {
            "refusal" -> throw LlmException("O Claude recusou esta solicitação. Tente reformular o pedido.", "refusal")
            "max_tokens" -> throw LlmException("A resposta do Claude foi cortada. Peça menos músicas e tente de novo.", "truncated")
        }
        val text = message.content().mapNotNull { it.text().orElse(null)?.text() }.joinToString("")
        val data = try {
            AppJson.parseToJsonElement(text)
        } catch (e: Exception) {
            throw LlmException("O Claude não devolveu a resposta no formato esperado. Tente de novo.", "bad_format")
        }
        return LlmResponse(
            data = data,
            model = message.model().asString(),
            usage = LlmUsage(message.usage().inputTokens(), message.usage().outputTokens()),
        )
    }

    private fun translate(e: Exception, model: String): LlmException = when (e) {
        is LlmException -> e
        is UnauthorizedException -> LlmException("A chave do Claude é inválida ou foi revogada. Confira em Configurações.", "llm_not_configured")
        is PermissionDeniedException -> LlmException("Sua conta não tem acesso ao modelo $model. Troque o modelo em Configurações.", "llm_forbidden")
        is NotFoundException -> LlmException("Modelo não encontrado: $model. Confira o nome em Configurações.", "llm_model")
        is RateLimitException -> LlmException("Limite de uso da API do Claude atingido. Aguarde um pouco e tente de novo.", "llm_rate_limit")
        is BadRequestException -> LlmException("A API do Claude recusou o pedido: ${e.message}", "llm_bad_request")
        is AnthropicIoException -> LlmException("Não consegui conectar à API do Claude. Verifique sua internet.", "llm_connection")
        is AnthropicServiceException -> LlmException("Erro da API do Claude (${e.statusCode()}): ${e.message}", "llm_error")
        else -> LlmException("Falha ao falar com o Claude: ${e.message}", "llm_error")
    }
}
