package app.tracker.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.tracker.AppGraph
import app.tracker.BuildConfig
import app.tracker.core.ASSISTANT_NAME
import app.tracker.core.DEFAULT_CLAUDE_MODEL
import app.tracker.core.PROVIDER_CLAUDE
import app.tracker.core.PROVIDER_LOCAL
import app.tracker.core.PROVIDER_OPENAI
import app.tracker.core.REDIRECT_URI
import app.tracker.data.SecretKeys
import app.tracker.llm.schemaObject
import app.tracker.llm.schemaString
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

private val MODEL_SUGGESTIONS = listOf("claude-opus-5-5", "claude-sonnet-5-5", "claude-haiku-5-5")

private enum class Provider(val key: String, val label: String) {
    OPEN(PROVIDER_OPENAI, "Modelo aberto (grátis)"),
    LOCAL(PROVIDER_LOCAL, "No celular (offline)"),
    CLAUDE(PROVIDER_CLAUDE, "Claude (pago)"),
    ;

    companion object {
        fun of(key: String) = entries.firstOrNull { it.key == key } ?: OPEN
    }
}

/** Um atalho que preenche endereço e modelo de um servidor conhecido, e explica como usá-lo. */
private class Preset(val label: String, val url: String, val model: String, val hint: String, val matches: (String) -> Boolean)

private val PRESETS = listOf(
    Preset(
        "Ollama no PC",
        "http://IP-DO-PC:11434/v1",
        "qwen3:8b",
        "No PC, instale o Ollama (ollama.com) e baixe o modelo: ollama pull qwen3:8b. Por padrão ele só atende o próprio PC: " +
            "defina a variável de ambiente OLLAMA_HOST=0.0.0.0, reinicie o Ollama e libere a porta 11434 no firewall. " +
            "Celular e PC precisam estar na mesma rede Wi-Fi. Troque IP-DO-PC pelo IP do computador (comando ipconfig). " +
            "Seu gosto musical não sai da sua casa.",
        { it.contains(":11434") },
    ),
    Preset(
        "Groq",
        "https://api.groq.com/openai/v1",
        "llama-3.3-70b-versatile",
        "Crie uma chave grátis em console.groq.com, sem cartão. O plano gratuito tem limite diário que varia por modelo. " +
            "Se der erro de modelo, veja a lista atual em console.groq.com/docs/models.",
        { it.contains("groq.com") },
    ),
    Preset(
        "OpenRouter",
        "https://openrouter.ai/api/v1",
        "openrouter/free",
        "Crie uma chave em openrouter.ai/keys. O modelo openrouter/free escolhe sozinho um modelo gratuito; " +
            "modelos com final :free também não cobram, mas têm limite diário baixo.",
        { it.contains("openrouter.ai") },
    ),
)

@Composable
fun SettingsScreen(graph: AppGraph, connected: Boolean, onConnect: () -> Unit) {
    val config by graph.configVersion.collectAsState()
    val auth by graph.authStatus.collectAsState()
    val scope = rememberCoroutineScope()
    var clientId by remember(config) { mutableStateOf(graph.settings.clientId) }
    var provider by remember(config) { mutableStateOf(Provider.of(graph.settings.llmProvider)) }

    // Claude
    var model by remember(config) { mutableStateOf(graph.settings.claudeModel) }
    var newKey by remember { mutableStateOf("") }
    val hasKey = remember(config) { !graph.secrets.get(SecretKeys.CLAUDE_KEY).isNullOrBlank() }

    // Servidor de modelo aberto
    var baseUrl by remember(config) { mutableStateOf(graph.settings.openAiBaseUrl) }
    var oaModel by remember(config) { mutableStateOf(graph.settings.openAiModel) }
    var oaKey by remember { mutableStateOf("") }
    val hasOaKey = remember(config) { !graph.secrets.get(SecretKeys.OPENAI_KEY).isNullOrBlank() }

    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<String?>(null) }
    var testOk by remember { mutableStateOf(false) }
    var confirmLogout by remember { mutableStateOf(false) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        AppCard {
            SectionTitle("Spotify")
            Text(
                if (connected) "Conectado${auth.name?.let { " como $it" }.orEmpty()}." else "Não conectado.",
                style = MaterialTheme.typography.bodyLarge,
            )
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = clientId,
                onValueChange = { clientId = it },
                label = { Text("Client ID") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                modifier = Modifier.fillMaxWidth(),
            )
            Muted("Endereço de retorno cadastrado no painel do Spotify: $REDIRECT_URI", Modifier.padding(top = 4.dp, bottom = 8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(
                    onClick = {
                        graph.settings.clientId = clientId
                        graph.configChanged()
                        graph.notify("Client ID salvo")
                    },
                    enabled = clientId.trim() != graph.settings.clientId,
                ) { Text("Salvar") }
                if (connected) {
                    TextButton(onClick = { confirmLogout = true }) { Text("Desconectar", color = MaterialTheme.colorScheme.error) }
                } else {
                    Button(onClick = onConnect) { Text("Conectar") }
                }
            }
        }

        AppCard {
            SectionTitle("$ASSISTANT_NAME, a assistente de IA")
            Muted("Escolha quem responde quando você pede uma playlist ou uma análise.")
            Spacer(Modifier.height(8.dp))
            ChoiceChips(Provider.entries, provider, { it.label }) {
                provider = it
                graph.settings.llmProvider = it.key
                graph.configChanged()
                testResult = null
            }
            Spacer(Modifier.height(12.dp))

            if (provider == Provider.OPEN) {
                val preset = PRESETS.firstOrNull { it.matches(baseUrl) }
                val oaDirty = baseUrl.trim() != graph.settings.openAiBaseUrl || oaModel.trim() != graph.settings.openAiModel || oaKey.isNotBlank()

                Text(
                    if (graph.llmReady()) "Servidor configurado." else "Falta preencher o endereço e o modelo.",
                    style = MaterialTheme.typography.bodyLarge,
                )
                Spacer(Modifier.height(8.dp))
                Muted("Atalhos para preencher:")
                Spacer(Modifier.height(4.dp))
                ChoiceChips<Preset?>(PRESETS, preset, { it?.label.orEmpty() }) { chosen ->
                    if (chosen != null) {
                        baseUrl = chosen.url
                        oaModel = chosen.model
                    }
                }
                if (preset != null) Muted(preset.hint, Modifier.padding(top = 8.dp))
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    label = { Text("Endereço do servidor") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = oaModel,
                    onValueChange = { oaModel = it },
                    label = { Text("Modelo") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = oaKey,
                    onValueChange = { oaKey = it },
                    label = { Text(if (hasOaKey) "Substituir a chave (opcional)" else "Chave (opcional; o Ollama não pede)") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                Muted(
                    "Quando você pede algo, o servidor recebe um resumo do seu gosto (artistas, músicas, gêneros, horários), nunca o histórico inteiro. " +
                        "Endereços fora da sua rede precisam começar com https://. A chave fica cifrada no Keystore do Android.",
                    Modifier.padding(top = 4.dp, bottom = 8.dp),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        onClick = {
                            graph.settings.openAiBaseUrl = baseUrl
                            graph.settings.openAiModel = oaModel
                            if (oaKey.isNotBlank()) {
                                graph.secrets.put(SecretKeys.OPENAI_KEY, oaKey.trim())
                                oaKey = ""
                            }
                            graph.configChanged()
                            graph.notify("Servidor do modelo salvo")
                        },
                        enabled = oaDirty && baseUrl.isNotBlank() && oaModel.isNotBlank(),
                    ) { Text("Salvar") }
                    if (hasOaKey) {
                        TextButton(onClick = {
                            graph.secrets.remove(SecretKeys.OPENAI_KEY)
                            graph.configChanged()
                            graph.notify("Chave removida")
                        }) { Text("Remover chave", color = MaterialTheme.colorScheme.error) }
                    }
                }
            } else if (provider == Provider.LOCAL) {
                LocalModelSection(graph)
            } else {
                Text(
                    if (hasKey) "Chave salva, cifrada neste aparelho." else "Nenhuma chave salva.",
                    style = MaterialTheme.typography.bodyLarge,
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = newKey,
                    onValueChange = { newKey = it },
                    label = { Text(if (hasKey) "Substituir a chave" else "Cole sua chave da API") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                Muted(
                    "Crie uma em console.anthropic.com (Chaves de API). Ela fica guardada só aqui, cifrada com o Keystore do Android, " +
                        "e é enviada apenas à Anthropic, quando você pede uma playlist ou análise. Cada pedido consome créditos da sua conta Anthropic.",
                    Modifier.padding(top = 4.dp, bottom = 8.dp),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            graph.secrets.put(SecretKeys.CLAUDE_KEY, newKey.trim())
                            newKey = ""
                            graph.configChanged()
                            graph.notify("Chave do Claude salva")
                        },
                        enabled = newKey.isNotBlank(),
                    ) { Text("Salvar chave") }
                    if (hasKey) {
                        TextButton(onClick = {
                            graph.secrets.remove(SecretKeys.CLAUDE_KEY)
                            graph.configChanged()
                            graph.notify("Chave removida")
                        }) { Text("Remover", color = MaterialTheme.colorScheme.error) }
                    }
                }
                Spacer(Modifier.height(16.dp))
                OutlinedTextField(
                    value = model,
                    onValueChange = { model = it },
                    label = { Text("Modelo") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                ChoiceChips(MODEL_SUGGESTIONS, model.trim(), { it }) { model = it }
                Muted(
                    "Opus é o mais capaz; Sonnet e Haiku são mais rápidos e baratos. Padrão: $DEFAULT_CLAUDE_MODEL.",
                    Modifier.padding(top = 8.dp, bottom = 8.dp),
                )
                OutlinedButton(
                    onClick = {
                        graph.settings.claudeModel = model
                        graph.configChanged()
                        graph.notify("Modelo salvo")
                    },
                    enabled = model.trim() != graph.settings.claudeModel,
                ) { Text("Salvar modelo") }
            }

            // Uma pergunta mínima, só para ver se o caminho até o modelo funciona (e, se não, por quê).
            val unsaved = provider == Provider.OPEN &&
                (baseUrl.trim() != graph.settings.openAiBaseUrl || oaModel.trim() != graph.settings.openAiModel || oaKey.isNotBlank())
            Spacer(Modifier.height(12.dp))
            OutlinedButton(
                onClick = {
                    testing = true
                    testResult = null
                    scope.launch {
                        try {
                            val r = graph.llm.askStructured(
                                "Responda em JSON.",
                                "Diga olá em uma frase curta, em português.",
                                schemaObject("mensagem" to schemaString()),
                                300,
                            )
                            val said = ((r.data as? JsonObject)?.get("mensagem") as? JsonPrimitive)?.contentOrNull ?: r.data.toString()
                            testOk = true
                            testResult = "Funcionou. ${r.model} respondeu: “${said.take(160)}”"
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            testOk = false
                            testResult = describeError(e).message
                        } finally {
                            testing = false
                        }
                    }
                },
                enabled = !testing && !unsaved && graph.llmReady(),
            ) { Text(if (testing) "Testando…" else "Testar conexão") }
            if (unsaved) Muted("Salve antes de testar.", Modifier.padding(top = 4.dp))
            if (provider == Provider.LOCAL && graph.llmReady()) {
                Muted("O primeiro teste demora mais: o modelo precisa ser carregado na memória.", Modifier.padding(top = 4.dp))
            }
            testResult?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (testOk) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        }

        Muted("Spotify Tracker ${BuildConfig.VERSION_NAME}. Seus dados ficam só neste celular.")
    }

    if (confirmLogout) {
        AlertDialog(
            onDismissRequest = { confirmLogout = false },
            title = { Text("Desconectar do Spotify?") },
            text = { Text("O app para de coletar o que você ouve. O histórico já guardado no celular continua aqui.") },
            confirmButton = { TextButton(onClick = { confirmLogout = false; graph.logout() }) { Text("Desconectar") } },
            dismissButton = { TextButton(onClick = { confirmLogout = false }) { Text("Cancelar") } },
        )
    }
}
