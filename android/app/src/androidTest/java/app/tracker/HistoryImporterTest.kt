package app.tracker

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.tracker.data.Database
import app.tracker.importer.HistoryImporter
import app.tracker.importer.ImportException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HistoryImporterTest {
    private lateinit var db: Database
    private lateinit var importer: HistoryImporter

    @Before
    fun setUp() {
        db = TestEnv.memoryDb()
        importer = HistoryImporter(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun row(ts: String, n: Int, title: String, artist: String = "Eco Verde", album: String? = "Maré", ms: Int = 200_000) =
        """{"ts":"$ts","ms_played":$ms,"spotify_track_uri":"spotify:track:${trackId(n)}","master_metadata_track_name":"$title",""" +
            """"master_metadata_album_artist_name":"$artist","master_metadata_album_album_name":${album?.let { "\"$it\"" } ?: "null"}}"""

    private fun json(vararg rows: String) = "[" + rows.joinToString(",") + "]"

    private fun zip(vararg files: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            files.forEach { (name, content) ->
                z.putNextEntry(ZipEntry(name))
                z.write(content.toByteArray())
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun import(bytes: ByteArray, name: String = "arquivo.zip") = importer.import(ByteArrayInputStream(bytes), name)

    private fun importError(bytes: ByteArray, name: String = "arquivo.zip"): ImportException {
        try {
            import(bytes, name)
        } catch (e: ImportException) {
            return e
        }
        fail("devia ter lançado ImportException")
        error("inalcançável")
    }

    private fun playCount(where: String = "1 = 1") = db.count("SELECT COUNT(*) FROM plays WHERE $where")

    private val podcast = """{"ts":"2019-06-02T10:00:00Z","ms_played":900000,"spotify_track_uri":null,"episode_name":"Ep 1","spotify_episode_uri":"spotify:episode:abc"}"""
    private val local = """{"ts":"2019-06-03T10:00:00Z","ms_played":200000,"spotify_track_uri":null,"master_metadata_track_name":"Arquivo local"}"""

    private fun sampleZip() = zip(
        "Spotify Extended Streaming History/Streaming_History_Audio_2019.json" to json(
            row("2019-05-01T10:00:00Z", 1, "Maré Alta"),
            row("2019-05-02T10:00:00Z", 2, "Maré Baixa"),
            row("2019-05-04T10:00:00Z", 5, "Outra Maré", album = "Outra"),
            row("2019-06-01T10:00:00Z", 1, "Maré Alta", ms = 10_000), // pulou a faixa
            podcast,
            local,
        ),
        "Spotify Extended Streaming History/Streaming_History_Audio_2020.json" to json(
            row("2020-01-01T10:00:00Z", 6, "Neon Sul", album = "Neon"),
            row("2020-01-01T10:00:00Z", 6, "Neon Sul", album = "Neon"), // mesma reprodução repetida
        ),
        "Spotify Extended Streaming History/Streaming_History_Video_2019.json" to """[{"x":1}]""", // não é áudio: ignorado
        "Spotify Extended Streaming History/ReadMeFirst_ExtendedStreamingHistory.pdf" to "pdf",
        "__MACOSX/Spotify Extended Streaming History/Streaming_History_Audio_2019.json" to "lixo do macOS",
    )

    @Test
    fun importaOZip_filtraONaoMusica_eUsaIdsProvisorios() {
        val s = import(sampleZip())

        assertEquals(8, s.rows)
        assertEquals(4, s.imported)
        assertEquals(1, s.duplicates)
        assertEquals(1, s.skipped.short)
        assertEquals(1, s.skipped.episodes)
        assertEquals(1, s.skipped.noTrack)
        assertEquals(0, s.skipped.invalid)
        assertEquals("2019-05-01T10:00:00.000Z", s.firstPlay)
        assertEquals("2020-01-01T10:00:00.000Z", s.lastPlay)
        assertEquals(listOf("Streaming_History_Audio_2019.json", "Streaming_History_Audio_2020.json"), s.files.map { it.name })

        assertEquals(4, playCount("source = 'import'"))
        assertEquals(200_000L, db.one("SELECT duration_ms FROM plays WHERE track_id = ?", trackId(1)) { it.getLong(0) })
        assertEquals(listOf("imp:a:eco verde"), db.query("SELECT DISTINCT artist_id FROM play_artists") { it.getString(0) })
        assertEquals(
            listOf("imp:b:eco verde|mare", "imp:b:eco verde|neon", "imp:b:eco verde|outra"),
            db.query("SELECT DISTINCT album_id FROM plays ORDER BY 1") { it.getString(0) },
        )

        val st = importer.status()
        assertEquals(4, st.plays)
        assertEquals(1, st.artists)
        assertEquals(1, st.pendingArtists)
        assertEquals(3, st.pendingAlbums)
        assertEquals(0, st.unmatchedArtists)
        assertEquals(4, st.lastImport?.imported)
    }

    @Test
    fun importarDeNovo_naoDuplicaNada() {
        import(sampleZip())
        val again = import(sampleZip())
        assertEquals(0, again.imported)
        assertEquals(5, again.duplicates) // as 4 reproduções + a repetida dentro do arquivo
        assertEquals(4, playCount())
    }

    @Test
    fun naoDuplicaOQueAColetaNormalJaGuardou_eReaproveitaArtistaAlbumECapa() {
        fun apiPlay(playedAt: String, n: Int) {
            db.exec(
                "INSERT INTO plays (played_at, track_id, track_name, album_id, album_name, album_image, release_year, duration_ms, source) " +
                    "VALUES (?, ?, 'Faixa Dois', 'al-real', 'Álbum Real', 'http://img/al.png', 2015, 200000, 'api')",
                playedAt, trackId(n),
            )
            db.exec("INSERT INTO play_artists (played_at, track_id, artist_id, artist_name, position) VALUES (?, ?, 'ar-real', 'Banda Real', 0)", playedAt, trackId(n))
        }
        apiPlay("2021-06-01T10:00:03.000Z", 2) // a coleta carimba o fim da faixa
        apiPlay("2021-06-02T10:00:00.000Z", 2)

        val s = import(
            zip(
                "Streaming_History_Audio_2021.json" to json(
                    row("2021-06-01T10:00:00Z", 2, "Faixa Dois", "Banda Real", "Álbum Real"), // 3 s de diferença: é a da coleta
                    row("2021-06-02T10:03:20Z", 2, "Faixa Dois", "Banda Real", "Álbum Real"), // carimbo de início: também
                    row("2021-06-01T10:20:00Z", 2, "Faixa Dois", "Banda Real", "Álbum Real"), // outra reprodução, 20 min depois
                    row("2021-06-01T10:00:00Z", 9, "Outra Faixa", "Banda Real", "Álbum Real"), // outra faixa, mesma hora
                    row("2021-07-01T12:00:00Z", 3, "Faixa Três", "Banda Real", "Outro"), // fora do período coletado
                ),
            ),
        )

        assertEquals(3, s.imported)
        assertEquals(2, s.duplicates)
        assertEquals(3, playCount("source = 'import'"))
        assertEquals("o artista já conhecido é ligado pelo nome, sem criar provisório", 0, db.count("SELECT COUNT(*) FROM play_artists WHERE artist_id LIKE 'imp:a:%'"))
        // Faixa já conhecida: herda o álbum, a capa e o ano da coleta. Faixa nova de álbum conhecido: ligada pelo nome.
        val row9 = db.one("SELECT album_id, album_image, release_year FROM plays WHERE track_id = ?", trackId(9)) { Triple(it.getString(0), it.getString(1), it.getInt(2)) }
        assertEquals(Triple("al-real", "http://img/al.png", 2015), row9)
        assertEquals("al-real", db.one("SELECT album_id FROM plays WHERE track_id = ? AND source = 'import'", trackId(2)) { it.getString(0) })
        assertEquals("imp:b:banda real|outro", db.one("SELECT album_id FROM plays WHERE track_id = ?", trackId(3)) { it.getString(0) })
    }

    @Test
    fun removerOImportado_preservaAColeta() {
        db.exec(
            "INSERT INTO plays (played_at, track_id, track_name, album_id, album_name, duration_ms, source) VALUES ('2022-01-01T10:00:00.000Z', ?, 'Coletada', 'al', 'Al', 1, 'api')",
            trackId(77),
        )
        db.exec("INSERT INTO play_artists (played_at, track_id, artist_id, artist_name, position) VALUES ('2022-01-01T10:00:00.000Z', ?, 'ar', 'Ar', 0)", trackId(77))
        import(sampleZip())
        db.setKv("analysis:90d", "{}")

        assertEquals(4, importer.clear())

        assertEquals(1, playCount())
        assertEquals(1, db.count("SELECT COUNT(*) FROM play_artists"))
        assertEquals("a análise guardada fica velha e some", null, db.getKv("analysis:90d"))
        assertEquals(0, importer.status().plays)
        assertEquals(null, importer.status().lastImport)
    }

    @Test
    fun jsonSolto_comBom_tambemImporta() {
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val s = import(bom + json(row("2020-03-03T10:00:00Z", 4, "Com BOM")).toByteArray(), "Streaming_History_Audio_2020_3.json")
        assertEquals(1, s.imported)
        assertEquals(listOf("Streaming_History_Audio_2020_3.json"), s.files.map { it.name })
    }

    // --- Arquivos errados: recusa com explicação e sem gravar nada ---

    @Test
    fun historicoSimplesDeDadosDaConta_eRecusadoComExplicacao() {
        val simples = """[{"endTime":"2019-05-01 10:00","artistName":"Eco Verde","trackName":"Maré Alta","msPlayed":200000}]"""
        val deZip = importError(zip("my_spotify_data/StreamingHistory0.json" to simples))
        assertEquals("wrong_export", deZip.code)
        assertTrue(deZip.message!!, deZip.message!!.contains("estendido"))

        val solto = importError(simples.toByteArray(), "StreamingHistory0.json")
        assertEquals("wrong_export", solto.code)
        assertEquals(0, playCount())
    }

    @Test
    fun zipSemArquivosDeAudio_eFormatoDesconhecido() {
        assertEquals("no_files", importError(zip("qualquer/coisa.txt" to "oi")).code)
        val e = importError("""[{"foo":1,"bar":2}]""".toByteArray(), "x.json")
        assertEquals("unrecognized_format", e.code)
        assertTrue("diz as chaves que encontrou: ${e.message}", e.message!!.contains("foo"))
    }

    /** Posição do cabeçalho do segundo arquivo dentro do zip (assinatura PK 03 04). */
    private fun startOfSecondEntry(bytes: ByteArray): Int {
        var found = 0
        for (i in 0..bytes.size - 4) {
            if (bytes[i] == 0x50.toByte() && bytes[i + 1] == 0x4B.toByte() && bytes[i + 2] == 0x03.toByte() && bytes[i + 3] == 0x04.toByte() && ++found == 2) return i
        }
        error("o zip de teste devia ter dois arquivos")
    }

    @Test
    fun zipCortadoNoMeio_guardaOsArquivosInteiros_registraEAvisa() {
        val full = zip(
            "x/Streaming_History_Audio_a.json" to json(row("2019-05-01T10:00:00Z", 1, "Maré Alta"), row("2019-05-02T10:00:00Z", 2, "Maré Baixa")),
            "x/Streaming_History_Audio_b.json" to json(
                row("2019-06-01T10:00:00Z", 3, "Terceira"),
                row("2019-06-02T10:00:00Z", 4, "Quarta"),
                row("2019-06-03T10:00:00Z", 5, "Quinta"),
            ),
        )
        val cut = full.copyOf(startOfSecondEntry(full) + 100) // o download parou no meio do segundo arquivo
        db.setKv("analysis:90d", "{}")

        val e = importError(cut)

        assertEquals("bad_zip", e.code)
        assertEquals("o primeiro arquivo estava inteiro e ficou guardado; o cortado não deixa metade", 2, playCount())
        assertTrue(e.message!!, e.message!!.contains("2 registros"))
        assertEquals("a análise guardada fica velha e some", null, db.getKv("analysis:90d"))
        assertNotNull("a importação parcial também é registrada", db.getKv("last_import"))

        // Reenviar o zip completo termina o serviço sem duplicar o que já entrou.
        val again = import(full)
        assertEquals(3, again.imported)
        assertEquals(2, again.duplicates)
        assertEquals(5, playCount())
    }

    @Test
    fun zipCortadoJaNoComeco_naoGravaNadaENaoRegistraImportacao() {
        val full = sampleZip()
        val e = importError(full.copyOf(60)) // nem o primeiro arquivo chegou inteiro
        assertTrue(e.code, e.code in setOf("bad_zip", "no_files"))
        assertEquals(0, playCount())
        assertEquals(null, db.getKv("last_import"))
    }

    @Test
    fun soOCabecalhoDeUmZip_naoGravaNada() {
        // O Android lê isso como "zip sem entradas": qualquer um dos dois avisos é correto.
        val e = importError(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 1, 2, 3, 4, 5, 6))
        assertTrue(e.code, e.code in setOf("bad_zip", "no_files"))
        assertEquals(0, playCount())
    }

    @Test
    fun jsonQuebrado_naoGravaNada_eUmArquivoBomAntesFicaGravado() {
        val bom = row("2020-01-01T10:00:00Z", 1, "Boa 1") + "," + row("2020-01-02T10:00:00Z", 2, "Boa 2")
        val quebrado = "[" + row("2020-02-01T10:00:00Z", 3, "Vai sumir") + ",{\"ts\":"
        val e = importError(
            zip(
                "Streaming_History_Audio_a.json" to "[$bom]",
                "Streaming_History_Audio_b.json" to quebrado,
            ),
        )
        assertEquals("bad_json", e.code)
        assertTrue(e.message!!, e.message!!.contains("Streaming_History_Audio_b.json"))
        assertEquals("cada arquivo é uma transação: o corrompido não deixa metade", 2, playCount())
        assertNotNull(db.one("SELECT 1 FROM plays WHERE track_id = ?", trackId(1)) { it.getInt(0) })
    }

    @Test
    fun textoQueNaoEJson_eRecusado() {
        assertEquals("bad_json", importError("isto não é json".toByteArray(), "x.json").code)
    }
}
