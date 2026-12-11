package app.tracker.spotify

import app.tracker.core.REDIRECT_URI
import app.tracker.core.SCOPES
import app.tracker.core.AppJson
import app.tracker.core.get
import app.tracker.core.long
import app.tracker.core.str
import app.tracker.data.Database
import app.tracker.data.SecretKeys
import app.tracker.data.Secrets
import app.tracker.data.Settings
import app.tracker.data.str
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

class NotAuthenticatedException(message: String = "Não conectado ao Spotify. Faça login.") : Exception(message)

/** Erro do fluxo de login (code = o campo "error" do Spotify, quando houver). */
class AuthException(message: String, val status: Int = 400, val code: String? = null) : Exception(message)

class SpotifyException(val status: Int, message: String, val path: String? = null) : Exception(message)

data class LoginRequest(val url: String, val state: String)

data class AuthStatus(
    val connected: Boolean,
    val userId: String? = null,
    val name: String? = null,
    val image: String? = null,
    val scope: String? = null,
)

/** Quem entrega um token de acesso válido. É uma interface para o cliente do Spotify poder ser testado sem login de verdade. */
interface TokenSource {
    suspend fun accessToken(invalid: String? = null): String
}

/**
 * Login no Spotify (Authorization Code + PKCE, sem client secret) e guarda dos tokens.
 * Os tokens ficam no cofre criptografado; só o perfil (nome, foto) vai para o banco.
 */
class SpotifyAuth(
    private val db: Database,
    private val secrets: Secrets,
    private val settings: Settings,
    private val http: OkHttpClient,
    private val accountsBase: String = "https://accounts.spotify.com",
    private val apiBase: String = "https://api.spotify.com/v1",
    private val now: () -> Long = System::currentTimeMillis,
) : TokenSource {
    private class Pending(val state: String, val verifier: String, val expires: Long)

    // O login em andamento (state + verifier PKCE) fica no cofre, não na memória: no login pelo navegador o Android pode
    // encerrar o app enquanto você digita a senha, e ao voltar o processo é novo. Só vale o último login iniciado.
    private fun savePending(p: Pending) = secrets.put(SecretKeys.SPOTIFY_PENDING, "${p.state}:${p.verifier}:${p.expires}")

    private fun peekPending(): Pending? {
        val raw = secrets.get(SecretKeys.SPOTIFY_PENDING) ?: return null
        val parts = raw.split(":")
        if (parts.size != 3) return null
        return Pending(parts[0], parts[1], parts[2].toLongOrNull() ?: return null)
    }

    private val refreshLock = Mutex()
    private val random = SecureRandom()
    private val b64 = Base64.getUrlEncoder().withoutPadding()

    private fun randomB64(bytes: Int): String = b64.encodeToString(ByteArray(bytes).also(random::nextBytes))

    /** Monta o endereço da página de login (aberto no navegador do aparelho ou numa WebView do app). */
    fun buildLoginUrl(): LoginRequest {
        val clientId = settings.clientId
        check(clientId.isNotBlank()) { "Informe o Client ID do Spotify nas configurações." }
        val t = now()

        val verifier = randomB64(64)
        val challenge = b64.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
        val state = randomB64(16)
        savePending(Pending(state, verifier, t + PENDING_TTL_MS))

        val url = "$accountsBase/authorize".toHttpUrl().newBuilder()
            .addQueryParameter("response_type", "code")
            .addQueryParameter("client_id", clientId)
            .addQueryParameter("scope", SCOPES.joinToString(" "))
            .addQueryParameter("redirect_uri", REDIRECT_URI)
            .addQueryParameter("state", state)
            .addQueryParameter("code_challenge_method", "S256")
            .addQueryParameter("code_challenge", challenge)
            .build()
            .toString()
        return LoginRequest(url, state)
    }

    private suspend fun tokenRequest(vararg fields: Pair<String, String>): JsonElement {
        val form = FormBody.Builder().add("client_id", settings.clientId)
        fields.forEach { (k, v) -> form.add(k, v) }
        val request = Request.Builder().url("$accountsBase/api/token").post(form.build()).build()
        return withContext(Dispatchers.IO) {
            http.newCall(request).execute().use { res ->
                val text = res.body?.string().orEmpty()
                val json = runCatching { AppJson.parseToJsonElement(text) }.getOrNull()
                if (!res.isSuccessful) {
                    throw AuthException(
                        json["error_description"].str() ?: json["error"].str() ?: "Erro ${res.code} no login do Spotify",
                        res.code,
                        json["error"].str(),
                    )
                }
                json ?: throw AuthException("Resposta inesperada do Spotify no login.", res.code)
            }
        }
    }

    private fun saveTokens(t: JsonElement) {
        val access = t["access_token"].str() ?: throw AuthException("O Spotify não devolveu o token de acesso.", 502)
        secrets.put(SecretKeys.SPOTIFY_ACCESS, access)
        t["refresh_token"].str()?.let { secrets.put(SecretKeys.SPOTIFY_REFRESH, it) } // na renovação nem sempre vem um novo
        secrets.put(SecretKeys.SPOTIFY_EXPIRES, (now() + (t["expires_in"].long() ?: 3600L) * 1000).toString())
        t["scope"].str()?.let { scope ->
            db.exec("INSERT OR IGNORE INTO auth (id) VALUES (1)")
            db.exec("UPDATE auth SET scope = ? WHERE id = 1", scope)
        }
    }

    /** Conclui o login: troca o code por tokens e guarda o perfil. */
    suspend fun handleCallback(code: String?, state: String?, error: String?) {
        // O "state" volta idêntico ao enviado; é o que impede outro app de injetar um código de login alheio. Só um
        // retorno com o state certo encerra o login em andamento: uma chamada com state errado é ignorada e não o derruba.
        val entry = peekPending()?.takeIf { state != null && it.state == state }
        if (entry == null || entry.expires < now()) {
            throw AuthException("Sessão de login inválida ou expirada. Tente conectar de novo.")
        }
        secrets.remove(SecretKeys.SPOTIFY_PENDING) // uso único
        if (error != null) {
            throw AuthException(if (error == "access_denied") "Você negou o acesso no Spotify." else "Spotify: $error", 400, error)
        }
        if (code.isNullOrBlank()) throw AuthException("Resposta do Spotify sem código de autorização.")

        val tokens = tokenRequest(
            "grant_type" to "authorization_code",
            "code" to code,
            "redirect_uri" to REDIRECT_URI,
            "code_verifier" to entry.verifier,
        )
        saveTokens(tokens)

        val me = withContext(Dispatchers.IO) {
            val req = Request.Builder().url("$apiBase/me").header("Authorization", "Bearer ${tokens["access_token"].str()}").build()
            http.newCall(req).execute().use { res ->
                val text = res.body?.string().orEmpty()
                val json = runCatching { AppJson.parseToJsonElement(text) }.getOrNull()
                if (!res.isSuccessful) {
                    throw AuthException(
                        "Login feito, mas o Spotify recusou ler seu perfil (${res.code}): ${json["error"]["message"].str() ?: res.message}. " +
                            "No modo Development é preciso conta Premium e estar entre os usuários autorizados do app.",
                        res.code,
                    )
                }
                json
            }
        }
        db.exec("INSERT OR IGNORE INTO auth (id) VALUES (1)")
        val id = me["id"].str()
        db.exec(
            "UPDATE auth SET user_id = ?, display_name = ?, image_url = ? WHERE id = 1",
            id,
            me["display_name"].str() ?: id,
            me["images"][0]["url"].str(),
        )
    }

    /**
     * Devolve um access token válido, renovando se estiver perto de expirar.
     * [invalid]: um token que o Spotify acabou de recusar (401); força a renovação, a menos que outra chamada já a tenha feito.
     */
    override suspend fun accessToken(invalid: String?): String {
        if (secrets.get(SecretKeys.SPOTIFY_REFRESH) == null) throw NotAuthenticatedException()

        fun usable(): String? {
            val access = secrets.get(SecretKeys.SPOTIFY_ACCESS) ?: return null
            if (access == invalid) return null
            if (invalid != null) return access // já foi renovado por outra chamada
            val expires = secrets.get(SecretKeys.SPOTIFY_EXPIRES)?.toLongOrNull() ?: 0L
            return access.takeIf { expires - now() > EXPIRY_MARGIN_MS }
        }
        usable()?.let { return it }

        // Várias chamadas simultâneas compartilham a mesma renovação.
        return refreshLock.withLock {
            usable()?.let { return@withLock it }
            val refresh = secrets.get(SecretKeys.SPOTIFY_REFRESH) ?: throw NotAuthenticatedException()
            try {
                val t = tokenRequest("grant_type" to "refresh_token", "refresh_token" to refresh)
                saveTokens(t)
                t["access_token"].str() ?: throw AuthException("O Spotify não devolveu o token de acesso.", 502)
            } catch (e: AuthException) {
                if (e.code == "invalid_grant") {
                    logout() // autorização revogada: força novo login
                    throw NotAuthenticatedException("O Spotify revogou o acesso. Conecte novamente.")
                }
                throw e
            }
        }
    }

    fun status(): AuthStatus {
        if (secrets.get(SecretKeys.SPOTIFY_REFRESH) == null) return AuthStatus(connected = false)
        return db.one("SELECT user_id, display_name, image_url, scope FROM auth WHERE id = 1") {
            AuthStatus(true, it.str(0), it.str(1), it.str(2), it.str(3))
        } ?: AuthStatus(connected = true)
    }

    /** Esquece os tokens e o perfil (o histórico coletado é mantido). */
    fun logout() {
        secrets.remove(SecretKeys.SPOTIFY_ACCESS)
        secrets.remove(SecretKeys.SPOTIFY_REFRESH)
        secrets.remove(SecretKeys.SPOTIFY_EXPIRES)
        secrets.remove(SecretKeys.SPOTIFY_PENDING)
        db.exec("DELETE FROM auth")
    }

    private companion object {
        const val PENDING_TTL_MS = 10 * 60_000L
        const val EXPIRY_MARGIN_MS = 60_000L
    }
}
