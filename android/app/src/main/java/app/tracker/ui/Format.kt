package app.tracker.ui

import app.tracker.core.Range
import app.tracker.core.parseIsoOrNull
import app.tracker.stats.Granularity
import app.tracker.stats.Patterns
import app.tracker.stats.SeriesPoint
import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

// Funções puras de apresentação (sem Android), para serem testadas na JVM.

private val PT = Locale("pt", "BR")

fun formatInt(n: Int): String = NumberFormat.getIntegerInstance(PT).format(n)

fun formatInt(n: Long): String = NumberFormat.getIntegerInstance(PT).format(n)

/** 45 -> "45 min"; 135 -> "2 h 15 min"; 12 345 -> "205 h" (a partir de 100 h os minutos só atrapalham). */
fun formatDuration(minutes: Long): String {
    if (minutes < 60) return "$minutes min"
    val h = minutes / 60
    val m = minutes % 60
    return when {
        h >= 100 -> "${formatInt(h)} h"
        m == 0L -> "$h h"
        else -> "$h h $m min"
    }
}

private val DATE = DateTimeFormatter.ofPattern("d 'de' MMM 'de' yyyy", PT)
private val DATE_TIME = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", PT)
private val DAY_SHORT = DateTimeFormatter.ofPattern("dd/MM", PT)
private val DAY_LONG = DateTimeFormatter.ofPattern("EEEE, d 'de' MMMM 'de' yyyy", PT)
private val MONTH_SHORT = DateTimeFormatter.ofPattern("MMM/yy", PT)
private val MONTH_LONG = DateTimeFormatter.ofPattern("MMMM 'de' yyyy", PT)

// O Java abrevia meses em português com ponto ("dez."); sem ele fica mais limpo ao lado de "/26".
private fun String.noDot() = replace(".", "")

fun formatDate(iso: String?, zone: ZoneId = ZoneId.systemDefault()): String {
    val ms = iso?.let(::parseIsoOrNull) ?: return "—"
    return DATE.format(Instant.ofEpochMilli(ms).atZone(zone)).noDot()
}

fun formatDateTime(iso: String?, zone: ZoneId = ZoneId.systemDefault()): String {
    val ms = iso?.let(::parseIsoOrNull) ?: return "—"
    return DATE_TIME.format(Instant.ofEpochMilli(ms).atZone(zone)).noDot()
}

/** "agora mesmo", "há 5 min", "há 3 h", "há 2 d" e, passada uma semana, a data. */
fun relTime(iso: String?, nowMs: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String {
    val ms = iso?.let(::parseIsoOrNull) ?: return "—"
    val s = (nowMs - ms) / 1000
    return when {
        s < 60 -> "agora mesmo"
        s < 3600 -> "há ${s / 60} min"
        s < 86_400 -> "há ${s / 3600} h"
        s < 7 * 86_400 -> "há ${s / 86_400} d"
        else -> formatDate(iso, zone)
    }
}

fun dayShort(key: String): String = runCatching { DAY_SHORT.format(LocalDate.parse(key)) }.getOrDefault(key)

fun dayLong(key: String): String = runCatching { DAY_LONG.format(LocalDate.parse(key)).noDot() }.getOrDefault(key)

fun monthShort(key: String): String = runCatching { MONTH_SHORT.format(YearMonth.parse(key)).noDot() }.getOrDefault(key)

fun monthLong(key: String): String = runCatching { MONTH_LONG.format(YearMonth.parse(key)) }.getOrDefault(key)

/**
 * Completa os dias/meses sem reprodução com zero, para o eixo do gráfico ser contínuo.
 * Dias: exatamente os últimos N do período, terminando em [today]. Meses: 12 para "1 ano"; para "tudo",
 * do primeiro mês com dados até o atual.
 */
fun fillSeries(p: Patterns, range: Range, today: LocalDate): List<SeriesPoint> {
    val counts = p.series.associate { it.key to it.plays }
    return when (p.granularity) {
        Granularity.DAY -> {
            val days = range.days ?: 30
            (days - 1 downTo 0).map { back ->
                val key = today.minusDays(back.toLong()).toString()
                SeriesPoint(key, counts[key] ?: 0)
            }
        }
        Granularity.MONTH -> {
            val end = YearMonth.from(today)
            val start = if (range == Range.ALL) {
                p.series.minByOrNull { it.key }?.let { runCatching { YearMonth.parse(it.key) }.getOrNull() } ?: end
            } else {
                end.minusMonths(11)
            }
            generateSequence(start) { it.plusMonths(1) }.takeWhile { !it.isAfter(end) }
                .map { SeriesPoint(it.toString(), counts[it.toString()] ?: 0) }
                .toList()
        }
    }
}
