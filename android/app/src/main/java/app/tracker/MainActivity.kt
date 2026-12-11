package app.tracker

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import app.tracker.ui.AppRoot
import app.tracker.ui.TrackerTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Só na abertura "de verdade": ao restaurar o app, a mesma intent voltaria e o código de login seria usado duas vezes.
        if (savedInstanceState == null) handle(intent)
        setContent { TrackerTheme { AppRoot(graph) } }
    }

    // O navegador devolve o usuário aqui (launchMode singleTask) depois do login no Spotify.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent?) {
        val uri = intent?.data ?: return
        if (uri.scheme == "spotifytracker" && uri.host == "callback") {
            graph.handleRedirect(uri)
            intent.data = null // consumido
        }
    }
}
