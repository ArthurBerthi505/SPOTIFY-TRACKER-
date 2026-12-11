package app.tracker.core

import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** Endereço de retorno do login. Cadastre exatamente este valor no dashboard do Spotify. */
const val REDIRECT_URI = "spotifytracker://callback"

/** Escopos mínimos: ler o perfil de escuta e criar playlists. */
val SCOPES = listOf(
    "user-top-read",
    "user-read-recently-played",
    "user-library-read",
    "user-follow-read",
    "playlist-read-private",
    "playlist-modify-private",
    "playlist-modify-public",
)

const val DEFAULT_CLAUDE_MODEL = "claude-opus-5-5"

/**
 * Quem responde ao assistente: um servidor de modelo aberto (grátis), o Claude (pago, com chave própria) ou um modelo
 * aberto pequeno rodando no próprio celular (grátis, sem rede, mais lento).
 */
const val PROVIDER_OPENAI = "openai"
const val PROVIDER_CLAUDE = "claude"
const val PROVIDER_LOCAL = "local"

/** Os provedores que o app conhece; qualquer outro valor guardado vira o padrão. */
val PROVIDERS = setOf(PROVIDER_OPENAI, PROVIDER_CLAUDE, PROVIDER_LOCAL)

/** Nome do assistente de IA no app. */
const val ASSISTANT_NAME = "Lira"
const val SYNC_INTERVAL_MIN = 15L

/** Períodos do histórico coletado. */
enum class Range(val key: String, val days: Int?, val label: String) {
    D7("7d", 7, "7 dias"),
    D30("30d", 30, "30 dias"),
    D90("90d", 90, "90 dias"),
    Y1("365d", 365, "1 ano"),
    ALL("all", null, "Tudo"),
    ;

    companion object {
        fun of(key: String?, fallback: Range = D30) = entries.firstOrNull { it.key == key } ?: fallback
    }
}

/** Janelas do "top" oficial do Spotify. */
enum class TopRange(val key: String, val label: String, val promptLabel: String) {
    SHORT("short_term", "Últimas 4 semanas", "últimas 4 semanas"),
    MEDIUM("medium_term", "Últimos 6 meses", "últimos 6 meses"),
    LONG("long_term", "Último ano", "último ano"),
    ;

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key } ?: MEDIUM
    }
}

private val ISO_MILLIS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

/** ISO 8601 em UTC com sempre 3 casas de milissegundos: comparar como texto equivale a comparar como data. */
fun isoMillis(epochMs: Long): String = ISO_MILLIS.format(Instant.ofEpochMilli(epochMs))

fun nowIso(): String = isoMillis(System.currentTimeMillis())

const val ALL_TIME_SINCE = "0000-01-01T00:00:00.000Z"

/** Instante ISO de corte para um período (ou o menor possível para "tudo"). */
fun sinceFromRange(range: Range, nowMs: Long = System.currentTimeMillis()): String =
    range.days?.let { isoMillis(nowMs - it * 86_400_000L) } ?: ALL_TIME_SINCE

/** Deslocamento do fuso local no formato que o SQLite aceita em datetime(x, ?). */
fun localOffsetModifier(nowMs: Long = System.currentTimeMillis()): String =
    "${TimeZone.getDefault().getOffset(nowMs) / 60_000} minutes"

private val ISO_UTC = Regex("""^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:?\d{2})$""")

/** Lê um carimbo ISO 8601 com fuso; null se não tiver esse formato. */
fun parseIsoOrNull(text: String): Long? {
    if (!ISO_UTC.matches(text)) return null
    // "+0300" -> "+03:00": o parser do Java exige os dois pontos.
    val fixed = text.replace(Regex("""([+-]\d{2})(\d{2})$"""), "$1:$2")
    return runCatching { OffsetDateTime.parse(fixed).toInstant().toEpochMilli() }.getOrNull()
}

fun round1(n: Double?): Double = Math.round((n ?: 0.0) * 10.0) / 10.0

/**
 * Executa [fn] para cada item com no máximo [limit] chamadas simultâneas, preservando a ordem.
 * Se uma falhar, as demais são canceladas e o primeiro erro é propagado.
 */
suspend fun <T, R> List<T>.mapPool(limit: Int, fn: suspend (T) -> R): List<R> {
    val results = arrayOfNulls<Any?>(size)
    val next = AtomicInteger(0)
    // O coroutineScope só termina quando todos os trabalhadores terminam; a lista é montada DEPOIS dele.
    // (Montá-la dentro do bloco devolveria uma cópia tirada antes de qualquer trabalhador rodar: tudo nulo.)
    coroutineScope {
        repeat(minOf(limit.coerceAtLeast(1), size)) {
            launch {
                while (true) {
                    val i = next.getAndIncrement()
                    if (i >= size) break
                    results[i] = fn(this@mapPool[i])
                }
            }
        }
    }
    @Suppress("UNCHECKED_CAST")
    return results.toList() as List<R>
}
