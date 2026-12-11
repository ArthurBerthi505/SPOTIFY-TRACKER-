package app.tracker.llm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Converte o JSON Schema que o app já usa em uma gramática GBNF do llama.cpp. Com ela, o modelo pequeno do celular
 * só consegue escrever JSON que respeita o esquema (nomes dos campos, aspas, vírgulas, colchetes), mesmo que ele
 * "queira" errar: cada token fora da gramática é descartado na hora de escolher o próximo.
 *
 * Suporta o que o app usa (string, array, object com todas as propriedades obrigatórias) e, de bônus, integer, number,
 * boolean e enum de textos. Qualquer outra coisa (anyOf, $ref, pattern, propriedades opcionais...) é recusada com
 * [IllegalArgumentException] em vez de ser ignorada: uma gramática "quase certa" daria resposta errada sem avisar.
 */
object JsonGrammar {
    fun fromSchema(schema: JsonObject): String = Builder().build(schema)

    // Espaço em branco entre os elementos: curto de propósito, para o modelo não gastar tokens (nem se perder) em indentação.
    private const val WS = "ws ::= | \" \" | \"\\n\" [ \\t]{0,12}"

    // Mesmas regras de texto do JSON (aspas, barra invertida, \uXXXX, sem caracteres de controle) que o próprio llama.cpp gera.
    private const val STRING =
        "string ::= \"\\\"\" ([^\"\\\\\\x7F\\x00-\\x1F] | \"\\\\\" ([\"\\\\bfnrt] | \"u\" [0-9a-fA-F]{4}))* \"\\\"\""
    private const val INTEGER = "integer ::= \"-\"? ([0-9] | [1-9] [0-9]{0,15})"
    private const val NUMBER = "number ::= \"-\"? ([0-9] | [1-9] [0-9]{0,15}) (\".\" [0-9]+)? ([eE] [-+]? [0-9]+)?"
    private const val BOOLEAN = "boolean ::= \"true\" | \"false\""

    private val ALLOWED_KEYWORDS = setOf(
        "type", "description", "title", "properties", "required", "additionalProperties", "items", "minItems", "enum", "\$schema",
    )

    private class Builder {
        private val rules = LinkedHashMap<String, String>()
        private val primitives = linkedSetOf("ws")

        fun build(schema: JsonObject): String {
            val root = expr(schema, "raiz")
            val out = StringBuilder()
            out.append("root ::= ").append(root).append('\n')
            rules.forEach { (name, body) -> out.append(name).append(" ::= ").append(body).append('\n') }
            for (p in primitives) {
                out.append(
                    when (p) {
                        "ws" -> WS
                        "string" -> STRING
                        "integer" -> INTEGER
                        "number" -> NUMBER
                        else -> BOOLEAN
                    },
                ).append('\n')
            }
            return out.toString()
        }

        private fun newRule(body: String): String {
            val name = "r${rules.size}"
            rules[name] = body
            return name
        }

        /** Devolve o nome da regra (ou primitiva) que reconhece valores deste [schema]. */
        private fun expr(schema: JsonElement, path: String): String {
            val s = schema as? JsonObject ?: unsupported(path, "o esquema não é um objeto")
            s.keys.firstOrNull { it !in ALLOWED_KEYWORDS }?.let { unsupported(path, "palavra-chave '$it'") }

            (s["enum"] as? JsonArray)?.let { values ->
                if (values.isEmpty()) unsupported(path, "enum vazio")
                val options = values.map { v ->
                    val p = v as? JsonPrimitive ?: unsupported(path, "enum só aceita textos")
                    if (!p.isString) unsupported(path, "enum só aceita textos")
                    literal(JsonPrimitive(p.content).toString())
                }
                return newRule(options.joinToString(" | "))
            }

            return when (val type = (s["type"] as? JsonPrimitive)?.contentOrNull) {
                "string" -> primitive("string")
                "integer" -> primitive("integer")
                "number" -> primitive("number")
                "boolean" -> primitive("boolean")
                "array" -> array(s, path)
                "object" -> obj(s, path)
                else -> unsupported(path, "tipo '${type ?: "(ausente)"}'")
            }
        }

        private fun primitive(name: String): String {
            primitives += name
            return name
        }

        private fun array(s: JsonObject, path: String): String {
            val itemRule = expr(s["items"] ?: unsupported(path, "array sem 'items'"), "$path[]")
            val min = (s["minItems"] as? JsonPrimitive)?.let { it.intOrNull ?: unsupported(path, "minItems inválido") } ?: 0
            if (min !in 0..1) unsupported(path, "minItems diferente de 0 ou 1")
            primitives += "ws"
            val rest = "(\",\" ws $itemRule ws)*"
            val body = if (min == 1) "\"[\" ws $itemRule ws $rest \"]\"" else "\"[\" ws ($itemRule ws $rest)? \"]\""
            return newRule(body)
        }

        private fun obj(s: JsonObject, path: String): String {
            val extra = s["additionalProperties"]
            if (extra != null && (extra as? JsonPrimitive)?.booleanOrNull != false) unsupported(path, "additionalProperties diferente de false")
            val props = s["properties"] as? JsonObject ?: JsonObject(emptyMap())
            val required = (s["required"] as? JsonArray)?.map { (it as? JsonPrimitive)?.contentOrNull }?.toSet() ?: emptySet()
            if (required != props.keys) unsupported(path, "todas as propriedades precisam ser obrigatórias")
            primitives += "ws"
            if (props.isEmpty()) return newRule("\"{\" ws \"}\"")
            val fields = props.entries.map { (key, value) ->
                val valueRule = expr(value, "$path.$key")
                "${literal(JsonPrimitive(key).toString())} ws \":\" ws $valueRule ws"
            }
            return newRule("\"{\" ws " + fields.joinToString(" \",\" ws ") + " \"}\"")
        }

        /** Texto entre aspas da GBNF (com as barras e aspas escapadas). */
        private fun literal(text: String): String =
            "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r") + "\""

        private fun unsupported(path: String, what: String): Nothing =
            throw IllegalArgumentException("Esquema não suportado pela gramática em $path: $what.")
    }
}
