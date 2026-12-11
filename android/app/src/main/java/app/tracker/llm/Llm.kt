package app.tracker.llm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Falha ao falar com o Claude (ou ao entender a resposta). [code] permite à tela reagir (ex.: abrir Configurações). */
class LlmException(message: String, val code: String) : Exception(message)

data class LlmUsage(val inputTokens: Long = 0, val outputTokens: Long = 0)

data class LlmResponse(val data: JsonElement, val model: String, val usage: LlmUsage)

/**
 * Uma chamada ao Claude que devolve JSON no formato do [schema]. É um fluxo controlado pelo código, não um agente:
 * uma pergunta, uma resposta estruturada. A interface existe para os testes trocarem o Claude por um falso.
 */
interface Llm {
    suspend fun askStructured(system: String, user: String, schema: JsonObject, maxTokens: Int = 16000): LlmResponse
}

// --- Montagem de JSON Schema (o formato aceito em output_config.format) ---

internal fun schemaString(description: String? = null): JsonObject = buildJsonObject {
    put("type", "string")
    if (description != null) put("description", description)
}

internal fun schemaArray(items: JsonObject, description: String? = null): JsonObject = buildJsonObject {
    put("type", "array")
    put("items", items)
    if (description != null) put("description", description)
}

/** Objeto com todas as propriedades obrigatórias e sem propriedades extras (exigência das saídas estruturadas). */
internal fun schemaObject(vararg props: Pair<String, JsonObject>): JsonObject = buildJsonObject {
    put("type", "object")
    put("properties", buildJsonObject { props.forEach { (name, schema) -> put(name, schema) } })
    put("required", buildJsonArray { props.forEach { add(JsonPrimitive(it.first)) } })
    put("additionalProperties", false)
}

// --- Leitura validada da resposta (o papel que o Zod faz no app web) ---

internal fun bad(what: String): Nothing = throw LlmException("O Claude não devolveu a resposta no formato esperado ($what). Tente de novo.", "bad_format")

internal fun JsonElement.asObj(what: String): JsonObject = this as? JsonObject ?: bad(what)

internal fun JsonElement.asArr(what: String): JsonArray = this as? JsonArray ?: bad(what)

internal fun JsonObject.reqString(key: String): String {
    val p = this[key] as? JsonPrimitive ?: bad(key)
    if (!p.isString) bad(key)
    return p.content
}

internal fun JsonObject.reqStrings(key: String): List<String> =
    (this[key] ?: bad(key)).asArr(key).map { e ->
        val p = e as? JsonPrimitive ?: bad(key)
        if (!p.isString) bad(key)
        p.content
    }
