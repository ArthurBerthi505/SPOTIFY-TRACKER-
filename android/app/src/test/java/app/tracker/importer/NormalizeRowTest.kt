package app.tracker.importer

import java.time.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NormalizeRowTest {
    private val now = Instant.parse("2026-12-10T12:00:00Z").toEpochMilli()

    private fun track(n: Int) = "spotify:track:" + n.toString().padStart(22, '0')

    private object Remove

    /** Uma linha do export; [overrides] troca campos (null vira JSON null; Remove tira o campo). */
    private fun row(vararg overrides: Pair<String, Any?>): JsonObject {
        val fields = linkedMapOf<String, Any?>(
            "ts" to "2019-05-01T10:00:00Z",
            "ms_played" to 200_000,
            "spotify_track_uri" to track(1),
            "master_metadata_track_name" to "Maré Alta",
            "master_metadata_album_artist_name" to "Eco Verde",
            "master_metadata_album_album_name" to "Maré",
        )
        overrides.forEach { (k, v) -> fields[k] = v }
        return buildJsonObject {
            fields.forEach { (k, v) ->
                when (v) {
                    Remove -> Unit
                    null -> put(k, JsonNull)
                    is String -> put(k, v)
                    is Int -> put(k, v)
                    is Long -> put(k, v)
                    is Double -> put(k, v)
                    else -> error("tipo de teste não suportado: $v")
                }
            }
        }
    }

    private fun skip(raw: JsonObject?) = (normalizeRow(raw, now) as Normalized.Skip).reason

    @Test
    fun linhaBoa_viraReproducao() {
        val ok = normalizeRow(row(), now) as Normalized.Ok
        assertEquals("2019-05-01T10:00:00.000Z", ok.row.playedAt)
        assertEquals("0000000000000000000001", ok.row.trackId)
        assertEquals("Maré Alta", ok.row.trackName)
        assertEquals("Eco Verde", ok.row.artist)
        assertEquals("Maré", ok.row.album)
        assertEquals(200_000L, ok.row.msPlayed)
    }

    @Test
    fun menosDeTrintaSegundosNaoContaMasTrintaExatosSim() {
        assertEquals(SkipReason.SHORT, skip(row("ms_played" to 29_999)))
        assertTrue(normalizeRow(row("ms_played" to 30_000), now) is Normalized.Ok)
    }

    @Test
    fun podcastELocalSaoDescartadosComMotivoDiferente() {
        val podcast = row(
            "spotify_track_uri" to null,
            "master_metadata_track_name" to null,
            "master_metadata_album_artist_name" to null,
            "master_metadata_album_album_name" to null,
            "episode_name" to "Ep 1",
            "spotify_episode_uri" to "spotify:episode:abc",
        )
        assertEquals(SkipReason.EPISODES, skip(podcast))
        assertEquals(SkipReason.NO_TRACK, skip(row("spotify_track_uri" to null)))
        assertEquals(SkipReason.NO_TRACK, skip(row("spotify_track_uri" to "spotify:track:curto")))
    }

    @Test
    fun dataSemFusoOuImpossivelEhInvalida() {
        assertEquals(SkipReason.INVALID, skip(row("ts" to "2019-05-01 10:00:00")))
        assertEquals(SkipReason.INVALID, skip(row("ts" to "ontem")))
        assertEquals(SkipReason.INVALID, skip(row("ts" to "1999-01-01T00:00:00Z")))
        assertEquals(SkipReason.INVALID, skip(row("ts" to "2999-01-01T00:00:00Z")))
        assertEquals(SkipReason.INVALID, skip(row("ts" to Remove)))
    }

    @Test
    fun camposObrigatoriosAusentesOuVazios() {
        assertEquals(SkipReason.INVALID, skip(row("ms_played" to Remove)))
        assertEquals(SkipReason.INVALID, skip(row("ms_played" to null)))
        assertEquals(SkipReason.INVALID, skip(row("ms_played" to -5)))
        assertEquals(SkipReason.INVALID, skip(row("master_metadata_track_name" to "  ")))
        assertEquals(SkipReason.INVALID, skip(null))
        assertEquals(SkipReason.INVALID, (normalizeRow(JsonArray(emptyList()), now) as Normalized.Skip).reason)
    }

    @Test
    fun fusoEhConvertidoParaUtc() {
        val ok = normalizeRow(row("ts" to "2019-05-01T13:00:00+0300"), now) as Normalized.Ok
        assertEquals("2019-05-01T10:00:00.000Z", ok.row.playedAt)
    }

    @Test
    fun artistaOuAlbumAusentes() {
        val ok = normalizeRow(row("master_metadata_album_artist_name" to null, "master_metadata_album_album_name" to null), now) as Normalized.Ok
        assertEquals("Artista desconhecido", ok.row.artist)
        assertEquals(null, ok.row.album)
    }

    @Test
    fun duracaoFracionadaEhArredondada() {
        val ok = normalizeRow(row("ms_played" to 200_000.6), now) as Normalized.Ok
        assertEquals(200_001L, ok.row.msPlayed)
    }
}
