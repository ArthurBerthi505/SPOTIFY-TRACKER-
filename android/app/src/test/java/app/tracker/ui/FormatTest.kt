package app.tracker.ui

import app.tracker.core.Range
import app.tracker.stats.Granularity
import app.tracker.stats.Patterns
import app.tracker.stats.SeriesPoint
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Test

class FormatTest {
    @Test
    fun formatInt_usaPontoComoSeparadorDeMilhar() {
        assertEquals("0", formatInt(0))
        assertEquals("999", formatInt(999))
        assertEquals("1.234.567", formatInt(1_234_567))
        assertEquals("12.345", formatInt(12_345L))
    }

    @Test
    fun formatDuration_escolheAUnidadeCerta() {
        assertEquals("0 min", formatDuration(0))
        assertEquals("45 min", formatDuration(45))
        assertEquals("1 h", formatDuration(60))
        assertEquals("2 h 15 min", formatDuration(135))
        assertEquals("99 h 59 min", formatDuration(5_999))
        assertEquals("100 h", formatDuration(6_000))
        assertEquals("205 h", formatDuration(12_345))
        assertEquals("1.000 h", formatDuration(60_000))
    }

    @Test
    fun datas_emPortuguesSemOPontoDoMes() {
        val utc = ZoneOffset.UTC
        assertEquals("1 de mai de 2019", formatDate("2019-05-01T10:00:00.000Z", utc))
        assertEquals("1 mai 2019, 10:00", formatDateTime("2019-05-01T10:00:00.000Z", utc))
        assertEquals("—", formatDate(null))
        assertEquals("—", formatDate("lixo"))
        assertEquals("—", formatDateTime(null))
    }

    @Test
    fun datas_respeitamOFusoDoAparelho() {
        // 02:30 UTC de 1º de maio ainda é 30 de abril em Brasília (UTC-3).
        val brasilia = ZoneOffset.ofHours(-3)
        assertEquals("30 de abr de 2019", formatDate("2019-05-01T02:30:00.000Z", brasilia))
    }

    @Test
    fun relTime_degrausEData() {
        val base = "2019-05-01T10:00:00.000Z"
        val t0 = 1_556_704_800_000L
        val utc = ZoneOffset.UTC
        assertEquals("agora mesmo", relTime(base, t0 + 30_000, utc))
        assertEquals("há 5 min", relTime(base, t0 + 5 * 60_000, utc))
        assertEquals("há 3 h", relTime(base, t0 + 3 * 3_600_000, utc))
        assertEquals("há 2 d", relTime(base, t0 + 2 * 86_400_000, utc))
        assertEquals("1 de mai de 2019", relTime(base, t0 + 10 * 86_400_000L, utc))
        assertEquals("—", relTime(null))
    }

    @Test
    fun rotulosDeEixo() {
        assertEquals("10/12", dayShort("2026-12-10"))
        assertEquals("quinta-feira, 10 de dezembro de 2026", dayLong("2026-12-10"))
        assertEquals("mar/26", monthShort("2026-03"))
        assertEquals("março de 2026", monthLong("2026-03"))
        assertEquals("lixo", dayShort("lixo"))
        assertEquals("lixo", monthLong("lixo"))
    }
}

class FillSeriesTest {
    private val today = LocalDate.of(2026, 12, 10)

    private fun patterns(g: Granularity, vararg points: Pair<String, Int>) =
        Patterns(List(24) { 0 }, List(7) { 0 }, g, points.map { SeriesPoint(it.first, it.second) }, emptyList())

    @Test
    fun dias_completaComZeroEterminaHoje() {
        val out = fillSeries(patterns(Granularity.DAY, "2026-12-08" to 5, "2026-12-10" to 2), Range.D7, today)
        assertEquals(7, out.size)
        assertEquals("2026-12-04", out.first().key)
        assertEquals("2026-12-10", out.last().key)
        assertEquals(5, out.first { it.key == "2026-12-08" }.plays)
        assertEquals(2, out.last().plays)
        assertEquals(0, out.first { it.key == "2026-12-09" }.plays)
    }

    @Test
    fun dias_ignoraOQueEstaForaDaJanela() {
        val out = fillSeries(patterns(Granularity.DAY, "2026-10-01" to 99), Range.D30, today)
        assertEquals(30, out.size)
        assertEquals(0, out.sumOf { it.plays })
    }

    @Test
    fun meses_umAnoSaoDozeMesesAteOAtual() {
        val out = fillSeries(patterns(Granularity.MONTH, "2026-03" to 40), Range.Y1, today)
        assertEquals(12, out.size)
        assertEquals("2026-01", out.first().key)
        assertEquals("2026-12", out.last().key)
        assertEquals(40, out.first { it.key == "2026-03" }.plays)
    }

    @Test
    fun meses_tudoComecaNoPrimeiroMesComDados() {
        val out = fillSeries(patterns(Granularity.MONTH, "2024-11" to 3, "2025-02" to 7), Range.ALL, today)
        assertEquals("2024-11", out.first().key)
        assertEquals("2026-12", out.last().key)
        assertEquals("nov/2024 a dez/2026 = 2 + 12 + 12 meses", 26, out.size)
        assertEquals(7, out.first { it.key == "2025-02" }.plays)
    }

    @Test
    fun meses_tudoSemDadosMostraSoOMesAtual() {
        val out = fillSeries(patterns(Granularity.MONTH), Range.ALL, today)
        assertEquals(listOf(SeriesPoint("2026-12", 0)), out)
    }
}
