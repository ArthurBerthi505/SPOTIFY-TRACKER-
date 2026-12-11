package app.tracker

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.tracker.core.REDIRECT_URI
import app.tracker.data.Database
import app.tracker.data.KeystoreSecrets
import app.tracker.data.MemorySecrets
import app.tracker.data.MemorySettings
import app.tracker.data.SecretKeys
import app.tracker.spotify.AuthException
import app.tracker.spotify.NotAuthenticatedException
import app.tracker.spotify.SpotifyAuth
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AuthFlowTest {
    private lateinit var db: Database
    private lateinit var secrets: MemorySecrets
    private lateinit var settings: MemorySettings
    private lateinit var fake: FakeSpotify
    private lateinit var auth: SpotifyAuth

    @Before
    fun setUp() {
        db = TestEnv.memoryDb()
        secrets = MemorySecrets()
        settings = MemorySettings(clientId = "cid-1")
        fake = FakeSpotify()
        auth = SpotifyAuth(db, secrets, settings, fake.client())
    }

    @After
    fun tearDown() = db.close()

    private fun tokens(scope: String = "user-top-read playlist-modify-private") =
        200 to """{"access_token":"ACCESS-TOKEN-1","refresh_token":"REFRESH-TOKEN-1","expires_in":3600,"scope":"$scope","token_type":"Bearer"}"""

    private fun form(body: String) = body.split("&").associate { it.substringBefore("=") to URLDecoder.decode(it.substringAfter("="), "UTF-8") }

    @Test
    fun loginCompleto_guardaTokensNoCofre_eOPerfilNoBanco() = runBlocking {
        fake.on("POST /api/token") { tokens() }
        fake.on("GET /v1/me") { 200 to """{"id":"user1","display_name":"Fulano","images":[{"url":"http://img/u.png"}]}""" }

        val login = auth.buildLoginUrl()
        auth.handleCallback("CODE123", login.state, null)

        val st = auth.status()
        assertTrue(st.connected)
        assertEquals("user1", st.userId)
        assertEquals("Fulano", st.name)
        assertEquals("http://img/u.png", st.image)
        assertEquals("user-top-read playlist-modify-private", st.scope)
        assertEquals("ACCESS-TOKEN-1", secrets.get(SecretKeys.SPOTIFY_ACCESS))
        assertEquals("REFRESH-TOKEN-1", secrets.get(SecretKeys.SPOTIFY_REFRESH))
        assertNull("o login em andamento foi consumido", secrets.get(SecretKeys.SPOTIFY_PENDING))
        assertEquals(
            "tokens nunca vão para o banco",
            0,
            db.count("SELECT COUNT(*) FROM auth WHERE scope LIKE '%TOKEN-1%' OR user_id LIKE '%TOKEN-1%' OR display_name LIKE '%TOKEN-1%' OR image_url LIKE '%TOKEN-1%'"),
        )

        // A troca do código prova o PKCE: o verifier enviado bate com o challenge da URL de login.
        val tokenReq = fake.requests.first { it.url.encodedPath == "/api/token" }
        val f = form(tokenReq.bodyText())
        assertEquals("authorization_code", f["grant_type"])
        assertEquals("CODE123", f["code"])
        assertEquals(REDIRECT_URI, f["redirect_uri"])
        assertEquals("cid-1", f["client_id"])
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(f["code_verifier"]!!.toByteArray()))
        assertEquals(login.url.toHttpUrl().queryParameter("code_challenge"), challenge)
        assertEquals("Bearer ACCESS-TOKEN-1", fake.requests.first { it.url.encodedPath == "/v1/me" }.header("Authorization"))
    }

    @Test
    fun semNomeDeExibicao_usaOId_eSemFoto_ficaSemFoto() = runBlocking {
        fake.on("POST /api/token") { tokens() }
        fake.on("GET /v1/me") { 200 to """{"id":"user2","images":[]}""" }
        auth.handleCallback("c", auth.buildLoginUrl().state, null)
        assertEquals("user2", auth.status().name)
        assertNull(auth.status().image)
    }

    @Test
    fun entrarDuasVezes_mantemUmaSoLinhaDePerfil() = runBlocking {
        fake.on("POST /api/token") { tokens() }
        fake.on("GET /v1/me") { 200 to """{"id":"user1","display_name":"Fulano"}""" }
        auth.handleCallback("c1", auth.buildLoginUrl().state, null)
        auth.handleCallback("c2", auth.buildLoginUrl().state, null)
        assertEquals(1, db.count("SELECT COUNT(*) FROM auth"))
    }

    @Test
    fun contaNaoAutorizadaNoModoDevelopment_explicaOMotivo() = runBlocking {
        fake.on("POST /api/token") { tokens() }
        fake.on("GET /v1/me") { 403 to """{"error":{"status":403,"message":"User not registered in the Developer Dashboard"}}""" }
        try {
            auth.handleCallback("c", auth.buildLoginUrl().state, null)
            fail("devia ter lançado")
        } catch (e: AuthException) {
            assertEquals(403, e.status)
            assertTrue(e.message!!, e.message!!.contains("User not registered"))
            assertTrue(e.message!!, e.message!!.contains("Premium"))
        }
    }

    @Test
    fun codigoRecusadoPeloSpotify_viraErroComAMensagemDele() = runBlocking {
        fake.on("POST /api/token") { 400 to """{"error":"invalid_grant","error_description":"Invalid authorization code"}""" }
        try {
            auth.handleCallback("ruim", auth.buildLoginUrl().state, null)
            fail("devia ter lançado")
        } catch (e: AuthException) {
            assertEquals("Invalid authorization code", e.message)
        }
        assertFalse(auth.status().connected)
    }

    @Test
    fun autorizacaoRevogada_apagaOLoginEPedeParaConectarDeNovo() = runBlocking {
        secrets.put(SecretKeys.SPOTIFY_ACCESS, "old")
        secrets.put(SecretKeys.SPOTIFY_REFRESH, "r1")
        secrets.put(SecretKeys.SPOTIFY_EXPIRES, "0")
        db.exec("INSERT INTO auth (id, user_id, display_name) VALUES (1, 'u', 'Fulano')")
        fake.on("POST /api/token") { 400 to """{"error":"invalid_grant","error_description":"Refresh token revoked"}""" }

        try {
            auth.accessToken()
            fail("devia ter lançado")
        } catch (e: NotAuthenticatedException) {
            assertTrue(e.message!!, e.message!!.contains("revogou"))
        }
        assertNull(secrets.get(SecretKeys.SPOTIFY_REFRESH))
        assertNull(secrets.get(SecretKeys.SPOTIFY_ACCESS))
        assertEquals(0, db.count("SELECT COUNT(*) FROM auth"))
        assertFalse(auth.status().connected)
    }

    @Test
    fun logout_esquecePerfilETokens_masMantemOHistorico() = runBlocking {
        secrets.put(SecretKeys.SPOTIFY_REFRESH, "r1")
        db.exec("INSERT INTO auth (id, user_id) VALUES (1, 'u')")
        db.exec("INSERT INTO plays (played_at, track_id, track_name) VALUES ('2020-01-01T00:00:00.000Z', 't', 'Faixa')")

        auth.logout()

        assertFalse(auth.status().connected)
        assertEquals(0, db.count("SELECT COUNT(*) FROM auth"))
        assertEquals(1, db.count("SELECT COUNT(*) FROM plays"))
    }
}

@RunWith(AndroidJUnit4::class)
class KeystoreSecretsTest {
    private val secrets = KeystoreSecrets(TestEnv.context)
    private val names = listOf("test_a", "test_b", "test_unicode")

    @After
    fun cleanup() = names.forEach(secrets::remove)

    @Test
    fun guardaELeDevolta() {
        secrets.put("test_a", "sk-ant-segredo-123")
        assertEquals("sk-ant-segredo-123", secrets.get("test_a"))
        secrets.put("test_a", "outro-valor")
        assertEquals("sobrescreve", "outro-valor", secrets.get("test_a"))
    }

    @Test
    fun valorInexistenteERemovidoViramNulo() {
        assertNull(secrets.get("test_b"))
        secrets.put("test_b", "x")
        secrets.remove("test_b")
        assertNull(secrets.get("test_b"))
    }

    @Test
    fun acentosEEmojisSobrevivem() {
        val v = "chave çãõ ✓ 🎵 " + "x".repeat(2000)
        secrets.put("test_unicode", v)
        assertEquals(v, secrets.get("test_unicode"))
    }

    @Test
    fun noDiscoNaoHaTextoPuro_eCadaGravacaoUsaUmIvDiferente() {
        secrets.put("test_a", "texto-claro-bem-reconhecivel")
        val prefs = TestEnv.context.getSharedPreferences("secrets", android.content.Context.MODE_PRIVATE)
        val first = prefs.getString("test_a", null)!!
        assertFalse("o valor gravado não pode conter o segredo: $first", first.contains("texto-claro"))
        assertTrue("formato iv:dados", first.count { it == ':' } == 1)

        secrets.put("test_a", "texto-claro-bem-reconhecivel")
        assertNotEquals("o mesmo texto cifrado duas vezes tem de sair diferente (IV novo)", first, prefs.getString("test_a", null))
    }

    @Test
    fun valorAdulterado_contaComoAusente_emVezDeQuebrar() {
        secrets.put("test_a", "valor")
        val prefs = TestEnv.context.getSharedPreferences("secrets", android.content.Context.MODE_PRIVATE)
        val (iv, data) = prefs.getString("test_a", null)!!.split(":")
        val flipped = Base64.getDecoder().decode(data).also { it[0] = (it[0].toInt() xor 0x01).toByte() }
        prefs.edit().putString("test_a", iv + ":" + Base64.getEncoder().encodeToString(flipped)).commit()
        assertNull("o GCM detecta a adulteração", secrets.get("test_a"))

        prefs.edit().putString("test_a", "lixo-sem-formato").commit()
        assertNull(secrets.get("test_a"))
    }
}
