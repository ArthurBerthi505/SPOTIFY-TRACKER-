package app.tracker.ui

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.tracker.AppGraph
import app.tracker.core.REDIRECT_URI

/**
 * Primeira tela: o Client ID do app que você cria no painel de desenvolvedores do Spotify e o login.
 * O Client ID não é segredo (o login usa PKCE: sem client secret), então fica nas configurações comuns.
 */
@Composable
fun ConnectScreen(graph: AppGraph, onSkip: () -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val config by graph.configVersion.collectAsState()
    var clientId by remember(config) { mutableStateOf(graph.settings.clientId) }
    val loginError by graph.loginError.collectAsState()
    var message by remember { mutableStateOf<String?>(null) }
    var webUrl by remember { mutableStateOf<String?>(null) }

    if (webUrl != null) {
        LoginWebView(
            url = webUrl!!,
            onRedirect = { uri ->
                webUrl = null
                graph.handleRedirect(uri)
            },
            onCancel = { webUrl = null },
        )
        return
    }

    fun startLogin(inApp: Boolean) {
        val id = clientId.trim()
        if (id.isEmpty()) {
            message = "Cole o Client ID do seu app do Spotify."
            return
        }
        graph.settings.clientId = id
        graph.configChanged()
        graph.clearLoginError()
        message = null
        val url = try {
            graph.auth.buildLoginUrl().url
        } catch (e: Exception) {
            message = e.message ?: "Não consegui montar o endereço de login."
            return
        }
        if (inApp) {
            webUrl = url
        } else {
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (e: ActivityNotFoundException) {
                message = "Este aparelho não tem navegador. Use “Entrar aqui no app”."
            }
        }
    }

    Column(
        Modifier.fillMaxSize().statusBarsPadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Spotify Tracker", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
        Text(
            "Seus artistas, músicas e hábitos de escuta, mais um assistente que monta playlists. Tudo roda e fica guardado neste " +
                "celular: não existe servidor. O app fala direto com o Spotify e, se você quiser a IA, com um modelo que você escolhe (pode ser de graça).",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        AppCard {
            SectionTitle("1. Crie seu app no Spotify (uma vez)")
            Text(
                "O Spotify exige que cada pessoa registre o próprio app para usar a API; é de graça e leva 2 minutos.\n\n" +
                    "• Abra developer.spotify.com/dashboard e toque em “Create app”.\n" +
                    "• Em “Redirect URIs”, cadastre exatamente o endereço abaixo.\n" +
                    "• Marque “Web API” e salve.\n" +
                    "• Copie o Client ID (não precisa do Client Secret).",
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(REDIRECT_URI, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                TextButton(onClick = { clipboard.setText(AnnotatedString(REDIRECT_URI)); message = "Endereço copiado." }) { Text("Copiar") }
            }
            Muted("Se o Spotify recusar seu login, abra o app no painel, vá em “User Management” e adicione o e-mail da sua conta.")
        }

        AppCard {
            SectionTitle("2. Cole o Client ID e entre")
            OutlinedTextField(
                value = clientId,
                onValueChange = { clientId = it },
                label = { Text("Client ID") },
                singleLine = true,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Ascii),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(12.dp))
            Button(onClick = { startLogin(inApp = false) }, modifier = Modifier.fillMaxWidth()) { Text("Entrar pelo navegador") }
            Muted("Recomendado: funciona também se você entra no Spotify com Google, Facebook ou Apple.", Modifier.padding(top = 4.dp, bottom = 8.dp))
            OutlinedButton(onClick = { startLogin(inApp = true) }, modifier = Modifier.fillMaxWidth()) { Text("Entrar aqui no app") }
            Muted("Para aparelhos sem navegador. Só e-mail e senha: Google e Facebook bloqueiam login dentro de apps.", Modifier.padding(top = 4.dp))
            (loginError ?: message)?.let {
                Spacer(Modifier.height(12.dp))
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }
        }

        TextButton(onClick = onSkip, modifier = Modifier.fillMaxWidth()) { Text("Agora não: só quero importar meu histórico") }
        Muted("Sem conectar, dá para importar o histórico completo e ver as estatísticas; a coleta automática e o assistente precisam do Spotify.")
    }
}

/** O login do Spotify numa WebView interna. Intercepta o endereço de retorno antes de ele "abrir". */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun LoginWebView(url: String, onRedirect: (Uri) -> Unit, onCancel: () -> Unit) {
    var done by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = onCancel) { Text("Cancelar") }
        }
        val holder = remember { arrayOfNulls<WebView>(1) }
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                WebView(ctx).also { web ->
                    holder[0] = web
                    web.settings.javaScriptEnabled = true // a página de login do Spotify depende de JavaScript
                    web.settings.domStorageEnabled = true
                    web.settings.allowFileAccess = false
                    web.settings.allowContentAccess = false
                    web.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                            val uri = request.url
                            if (uri.scheme == "spotifytracker") {
                                if (!done) {
                                    done = true
                                    onRedirect(uri)
                                }
                                return true
                            }
                            return false
                        }
                    }
                    web.loadUrl(url)
                }
            },
        )
        DisposableEffect(Unit) { onDispose { holder[0]?.destroy() } }
    }
}
