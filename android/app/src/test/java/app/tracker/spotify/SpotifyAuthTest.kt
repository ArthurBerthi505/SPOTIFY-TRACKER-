package app.tracker.spotify

import app.tracker.core.REDIRECT_URI
import app.tracker.core.SCOPES
import app.tracker.data.Database
import app.tracker.data.MemorySecrets
import app.tracker.data.MemorySettings
import app.tracker.data.SecretKeys
import app.tracker.data.TrackerDb
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * Login e renovação de token. Roda na JVM com um servidor falso. Os caminhos que gravam o perfil no SQLite
 * (conclusão do login, token revogado) são cobertos nos testes instrumentados, que têm um SQLite de verdade.
 */
class SpotifyAuthTest {
    private lateinit var server: MockWebServer
    private lateinit var secrets: MemorySecrets
    private lateinit var settings: MemorySettings
    private lateinit var auth: SpotifyAuth
    private var clock = 1_700_000_000_000L

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        secrets = MemorySecrets()
        settings = MemorySettings(clientId = "cid-123")
        val base = server.url("/").toString().trimEnd('/')
        auth = SpotifyAuth(Database(TrackerDb(null, null)), secrets, settings, OkHttpClient(), base, base, now = { clock })
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    private fun tokenReply(access: String, expiresIn: Int = 3600) =
        MockResponse().setHeader("Content-Type", "application/json").setBody("""{"access_token":"$access","token_type":"Bearer","expires_in":$expiresIn}""")

    private fun pending(): List<String> = secrets.get(SecretKeys.SPOTIFY_PENDING)!!.split(":")

    private fun form(body: String) = body.split("&").associate { it.substringBefore("=") to it.substringAfter("=") }

    // --- Login (PKCE) ---

    @Test
    fun urlDeLogin_trazPkceEscoposEEnderecoDeRetorno() {
        val login = auth.buildLoginUrl()
        val url = login.url.toHttpUrl()

        assertEquals("/authorize", url.encodedPath)
        assertEquals("code", url.queryParameter("response_type"))
        assertEquals("cid-123", url.queryParameter("client_id"))
        assertEquals(REDIRECT_URI, url.queryParameter("redirect_uri"))
        assertEquals("S256", url.queryParameter("code_challenge_method"))
        assertEquals(SCOPES, url.queryParameter("scope")!!.split(" "))
        assertEquals(login.state, url.queryParameter("state"))
        assertNull("sem client secret: o app público usa PKCE", url.queryParameter("client_secret"))

        // O verifier fica no cofre; o challenge enviado é o SHA-256 dele em base64url, sem preenchimento.
        val (state, verifier, expires) = pending()
        assertEquals(login.state, state)
        assertTrue("verifier de ${verifier.length} caracteres", verifier.length in 43..128)
        assertTrue(verifier.all { it.isLetterOrDigit() || it == '-' || it == '_' })
        val expected = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
        assertEquals(expected, url.queryParameter("code_challenge"))
        assertEquals(clock + 10 * 60_000L, expires.toLong())
    }

    @Test
    fun cadaLoginTemStateEVerifierProprios() {
        val a = auth.buildLoginUrl()
        val verifierA = pending()[1]
        val b = auth.buildLoginUrl()
        assertNotEquals(a.state, b.state)
        assertNotEquals(verifierA, pending()[1])
    }

    @Test
    fun semClientId_naoMontaAUrl() {
        settings.clientId = "  "
        try {
            auth.buildLoginUrl()
            fail("devia ter lançado")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!, e.message!!.contains("Client ID"))
        }
    }

    @Test
    fun retornoComStateErrado_eIgnoradoENaoDerrubaOLoginEmAndamento() = runTest {
        val login = auth.buildLoginUrl()
        try {
            auth.handleCallback("code", "state-de-outro-app", null)
            fail("devia ter lançado")
        } catch (e: AuthException) {
            assertTrue(e.message!!, e.message!!.contains("inválida"))
        }
        // O login legítimo continua valendo: um app qualquer não consegue cancelá-lo mandando um state falso.
        assertEquals(login.state, pending()[0])
        assertEquals(0, server.requestCount)
    }

    @Test
    fun retornoSemState_eRecusado() = runTest {
        auth.buildLoginUrl()
        try {
            auth.handleCallback("code", null, null)
            fail("devia ter lançado")
        } catch (e: AuthException) {
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun loginExpirado_eRecusado() = runTest {
        val login = auth.buildLoginUrl()
        clock += 10 * 60_000L + 1
        try {
            auth.handleCallback("code", login.state, null)
            fail("devia ter lançado")
        } catch (e: AuthException) {
            assertTrue(e.message!!, e.message!!.contains("expirada"))
        }
    }

    @Test
    fun usuarioNegouOAcesso_mensagemClara_eOLoginEncerra() = runTest {
        val login = auth.buildLoginUrl()
        try {
            auth.handleCallback(null, login.state, "access_denied")
            fail("devia ter lançado")
        } catch (e: AuthException) {
            assertEquals("Você negou o acesso no Spotify.", e.message)
            assertEquals("access_denied", e.code)
        }
        assertNull("uso único: o state não vale uma segunda vez", secrets.get(SecretKeys.SPOTIFY_PENDING))
    }

    @Test
    fun retornoSemCodigo_eRecusado() = runTest {
        val login = auth.buildLoginUrl()
        try {
            auth.handleCallback("", login.state, null)
            fail("devia ter lançado")
        } catch (e: AuthException) {
            assertTrue(e.message!!, e.message!!.contains("código"))
        }
        assertEquals(0, server.requestCount)
    }

    // --- Renovação do token ---

    private fun logIn(access: String = "old", expiresInMs: Long = 3_600_000L) {
        secrets.put(SecretKeys.SPOTIFY_ACCESS, access)
        secrets.put(SecretKeys.SPOTIFY_REFRESH, "r1")
        secrets.put(SecretKeys.SPOTIFY_EXPIRES, (clock + expiresInMs).toString())
    }

    @Test
    fun semLogin_pedeLogin() = runTest {
        try {
            auth.accessToken()
            fail("devia ter lançado")
        } catch (e: NotAuthenticatedException) {
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun tokenValido_naoVaiARede() = runTest {
        logIn()
        assertEquals("old", auth.accessToken())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun tokenPertoDeExpirar_eRenovadoComOGrantCerto() = runTest {
        logIn(expiresInMs = 30_000) // menos de 1 min de folga
        server.enqueue(tokenReply("new"))

        assertEquals("new", auth.accessToken())

        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/api/token", req.path)
        assertEquals(mapOf("client_id" to "cid-123", "grant_type" to "refresh_token", "refresh_token" to "r1"), form(req.body.readUtf8()))
        assertEquals("new", secrets.get(SecretKeys.SPOTIFY_ACCESS))
        assertEquals("o refresh token antigo é mantido quando o Spotify não manda outro", "r1", secrets.get(SecretKeys.SPOTIFY_REFRESH))
        assertEquals((clock + 3_600_000L).toString(), secrets.get(SecretKeys.SPOTIFY_EXPIRES))
    }

    @Test
    fun spotifyPodeEntregarUmRefreshTokenNovo() = runTest {
        logIn(expiresInMs = -1)
        server.enqueue(MockResponse().setBody("""{"access_token":"new","refresh_token":"r2","expires_in":3600}"""))
        auth.accessToken()
        assertEquals("r2", secrets.get(SecretKeys.SPOTIFY_REFRESH))
    }

    @Test
    fun chamadasSimultaneasCompartilhamUmaSoRenovacao() = runTest {
        logIn(expiresInMs = -1)
        server.enqueue(tokenReply("new"))

        val results = coroutineScope { (1..8).map { async(Dispatchers.IO) { auth.accessToken() } }.awaitAll() }

        assertEquals(List(8) { "new" }, results)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun token401_forcaRenovacao_masSoSeNinguemRenovouAntes() = runTest {
        logIn("old")
        server.enqueue(tokenReply("new"))
        assertEquals("new", auth.accessToken(invalid = "old"))
        assertEquals(1, server.requestCount)

        // Outra chamada já renovou: quem chega depois com o token velho recebe o novo, sem nova ida à rede.
        assertEquals("new", auth.accessToken(invalid = "old"))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun falhaNaRenovacao_traduzAMensagemDoSpotify() = runTest {
        logIn(expiresInMs = -1)
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"invalid_client","error_description":"Invalid client"}"""))
        try {
            auth.accessToken()
            fail("devia ter lançado")
        } catch (e: AuthException) {
            assertEquals("Invalid client", e.message)
            assertEquals("invalid_client", e.code)
        }
        assertEquals("o login não é apagado por uma falha que não seja de autorização revogada", "r1", secrets.get(SecretKeys.SPOTIFY_REFRESH))
    }
}
