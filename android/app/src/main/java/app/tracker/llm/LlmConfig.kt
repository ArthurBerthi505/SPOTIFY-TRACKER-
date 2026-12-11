package app.tracker.llm

import app.tracker.core.PROVIDER_LOCAL
import app.tracker.core.PROVIDER_OPENAI
import app.tracker.data.SecretKeys
import app.tracker.data.Secrets
import app.tracker.data.Settings
import kotlinx.serialization.json.JsonObject

/**
 * Escolhe, a cada pergunta, quem responde: o servidor de modelo aberto, o modelo dentro do celular ou o Claude,
 * conforme as Configurações. Trocar de provedor vale já na próxima pergunta, sem reiniciar o app.
 * [local] é opcional para os testes que não o usam; sem ele, escolher "no celular" devolve um erro claro.
 */
class SwitchingLlm(
    private val settings: Settings,
    private val claude: Llm,
    private val openAi: Llm,
    private val local: Llm? = null,
) : Llm {
    override suspend fun askStructured(system: String, user: String, schema: JsonObject, maxTokens: Int): LlmResponse {
        val chosen = when (settings.llmProvider) {
            PROVIDER_OPENAI -> openAi
            PROVIDER_LOCAL -> local ?: throw LlmException("O modelo do celular não está disponível nesta versão.", "llm_not_configured")
            else -> claude
        }
        return chosen.askStructured(system, user, schema, maxTokens)
    }
}

/**
 * O assistente já pode ser usado? Servidor de modelo aberto: endereço e modelo (a chave é opcional).
 * No celular: o arquivo do modelo já está baixado ([localModelReady]). Claude: a chave.
 */
fun isLlmReady(settings: Settings, secrets: Secrets, localModelReady: () -> Boolean = { false }): Boolean = when (settings.llmProvider) {
    PROVIDER_OPENAI -> settings.openAiBaseUrl.isNotBlank() && settings.openAiModel.isNotBlank()
    PROVIDER_LOCAL -> localModelReady()
    else -> !secrets.get(SecretKeys.CLAUDE_KEY).isNullOrBlank()
}
