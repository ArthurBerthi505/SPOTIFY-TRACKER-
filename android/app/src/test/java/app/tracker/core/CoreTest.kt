package app.tracker.core

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TextTest {
    @Test
    fun normalizeTitle_ignoraAcentoCaixaRemasterEFeat() {
        assertEquals("acai", normalizeTitle("Açaí (Remastered 2011)"))
        assertEquals("song a", normalizeTitle("Song A - 2011 Remastered Version"))
        assertEquals("song a", normalizeTitle("Song A (feat. Fulano)"))
        assertEquals("rock and roll", normalizeTitle("Rock & Roll"))
        assertEquals("", normalizeTitle(null))
        assertEquals("", normalizeTitle("   "))
    }

    @Test
    fun nameKey_unificaGrafiasDoMesmoNomeSemApagarPontuacao() {
        assertEquals("beyonce", nameKey("Beyoncé"))
        assertEquals("beyonce", nameKey("  BEYONCE "))
        assertEquals("(g)i-dle", nameKey("(G)I-DLE"))
        assertEquals("ac/dc", nameKey("AC/DC"))
        assertEquals("eco verde", nameKey("Eco   Verde"))
        assertEquals("", nameKey(null))
    }

    @Test
    fun primaryArtist_ficaComOPrimeiro() {
        assertEquals("Artista", primaryArtist("Artista feat. Outro, Mais Um"))
        assertEquals("A", primaryArtist("A x B"))
        assertEquals("Solo", primaryArtist("Solo"))
        assertEquals("", primaryArtist(null))
    }
}

class DatesTest {
    @Test
    fun isoMillis_temSempreTresCasas_eComparaCorretamenteComoTexto() {
        assertEquals("2019-05-01T10:00:00.000Z", isoMillis(1_556_704_800_000L))
        assertTrue(isoMillis(1_556_704_800_000L) < isoMillis(1_556_704_800_001L))
    }

    @Test
    fun parseIsoOrNull_aceitaFusoEDescartaOResto() {
        val expected = 1_556_704_800_000L
        assertEquals(expected, parseIsoOrNull("2019-05-01T10:00:00Z"))
        assertEquals(expected, parseIsoOrNull("2019-05-01T10:00:00.000Z"))
        assertEquals(expected, parseIsoOrNull("2019-05-01T13:00:00+0300"))
        assertEquals(expected, parseIsoOrNull("2019-05-01T13:00:00+03:00"))
        assertNull("sem fuso não se adivinha", parseIsoOrNull("2019-05-01 10:00:00"))
        assertNull(parseIsoOrNull("2019-05-01T10:00:00"))
        assertNull(parseIsoOrNull("ontem"))
        assertNull(parseIsoOrNull("2019-13-45T10:00:00Z"))
    }

    @Test
    fun sinceFromRange_cortaNaQuantidadeCertaDeDias() {
        val now = 1_556_704_800_000L
        assertEquals(isoMillis(now - 30 * 86_400_000L), sinceFromRange(Range.D30, now))
        assertEquals(isoMillis(now - 365 * 86_400_000L), sinceFromRange(Range.Y1, now))
        assertEquals(ALL_TIME_SINCE, sinceFromRange(Range.ALL, now))
        assertTrue("o corte de 'tudo' vem antes de qualquer reprodução", ALL_TIME_SINCE < isoMillis(0))
    }

    @Test
    fun range_porChave_comPadrao() {
        assertEquals(Range.D90, Range.of("90d"))
        assertEquals(Range.ALL, Range.of("all"))
        assertEquals(Range.D30, Range.of("lixo"))
        assertEquals(Range.D90, Range.of(null, Range.D90))
        assertEquals(TopRange.MEDIUM, TopRange.of("lixo"))
        assertEquals(TopRange.LONG, TopRange.of("long_term"))
    }
}

class MapPoolTest {
    @Test
    fun mantemAOrdemEDevolveTudo() = runTest {
        val out = (1..20).toList().mapPool(3) { n ->
            delay((20 - n).toLong()) // os últimos terminam antes: a ordem do resultado é a da entrada, não a de término
            n * 2
        }
        assertEquals((1..20).map { it * 2 }, out)
    }

    @Test
    fun nuncaPassaDoLimiteDeSimultaneas() = runTest {
        val running = AtomicInteger(0)
        val peak = AtomicInteger(0)
        (1..12).toList().mapPool(3) {
            val now = running.incrementAndGet()
            peak.updateAndGet { p -> maxOf(p, now) }
            delay(5)
            running.decrementAndGet()
        }
        assertTrue("pico de ${peak.get()} simultâneas", peak.get() in 1..3)
    }

    @Test
    fun listaVazia_eErroPropagado() = runTest {
        assertEquals(emptyList<Int>(), emptyList<Int>().mapPool(4) { it })
        try {
            listOf(1, 2, 3).mapPool(2) { if (it == 2) error("falhou no 2") else it }
            fail("devia ter lançado")
        } catch (e: IllegalStateException) {
            assertEquals("falhou no 2", e.message)
        }
    }
}
