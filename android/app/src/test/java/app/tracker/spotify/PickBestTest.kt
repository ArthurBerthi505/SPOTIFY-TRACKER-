package app.tracker.spotify

import app.tracker.core.get
import app.tracker.core.str
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PickBestTest {
    private fun track(id: String, name: String, vararg artists: String): JsonElement = buildJsonObject {
        put("id", id)
        put("uri", "spotify:track:$id")
        put("name", name)
        put("artists", buildJsonArray { artists.forEach { a -> add(buildJsonObject { put("id", "ar-$a"); put("name", a) }) } })
    }

    private val studio = track("A".repeat(22), "Song A", "Artist1")
    private val live = track("L".repeat(22), "Song A - Live", "Artist1")

    @Test
    fun preferAVersaoDeEstudioMesmoQuandoAoVivoVemPrimeiro() {
        assertEquals(studio["id"].str(), pickBest(listOf(live, studio), "Song A", "Artist1")["id"].str())
    }

    @Test
    fun exigeOMesmoArtista() {
        assertNull(pickBest(listOf(live, studio), "Song A", "Outro Artista"))
    }

    @Test
    fun rejeitaTituloInventado() {
        assertNull(pickBest(listOf(live, studio), "Música Que Não Existe", "Artist1"))
    }

    @Test
    fun ignoraAcentoRemasterEFeat() {
        val remaster = track("X".repeat(22), "Açaí (Remastered 2011)", "Beyoncé")
        assertNotNull(pickBest(listOf(remaster), "acai", "Beyonce"))
        val juntos = track("Y".repeat(22), "Açaí", "Beyoncé feat. Alguém")
        assertNotNull(pickBest(listOf(juntos), "Açaí", "Beyonce"))
    }

    @Test
    fun aceitaAoVivoQuandoFoiPedido() {
        assertEquals(live["id"].str(), pickBest(listOf(live), "Song A (Live)", "Artist1")["id"].str())
    }

    @Test
    fun artistaComVariosNomesCasaPeloPrincipalPedido() {
        val dueto = track("D".repeat(22), "Duo", "Fulana", "Ciclano")
        assertNotNull(pickBest(listOf(dueto), "Duo", "Ciclano"))
        assertNotNull(pickBest(listOf(dueto), "Duo", "Fulana feat. Ciclano"))
    }

    @Test
    fun entradasVaziasOuListaVaziaDevolvemNulo() {
        assertNull(pickBest(emptyList(), "Song A", "Artist1"))
        assertNull(pickBest(listOf(studio), "", "Artist1"))
        assertNull(pickBest(listOf(studio), "Song A", ""))
    }
}
