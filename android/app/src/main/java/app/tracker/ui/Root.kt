package app.tracker.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import app.tracker.AppGraph
import app.tracker.core.ASSISTANT_NAME
import app.tracker.core.parseIsoOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class Route(val title: String, val label: String, val icon: ImageVector?) {
    HOME("Início", "Início", Icons.Filled.Home),
    TOP("Top", "Top", Icons.Filled.Star),
    HABITS("Hábitos", "Hábitos", Icons.Filled.DateRange),
    AI(ASSISTANT_NAME, ASSISTANT_NAME, Icons.Filled.Face),
    MORE("Mais", "Mais", Icons.Filled.Menu),
    HISTORY("Histórico", "", null),
    IMPORT("Importar histórico", "", null),
    SETTINGS("Configurações", "", null),
}

private val TABS = listOf(Route.HOME, Route.TOP, Route.HABITS, Route.AI, Route.MORE)
private val SUBROUTES = setOf(Route.HISTORY, Route.IMPORT, Route.SETTINGS)

@Composable
fun AppRoot(graph: AppGraph) {
    val auth by graph.authStatus.collectAsState()
    var skipped by rememberSaveable { mutableStateOf(false) }
    if (!auth.connected && !skipped) {
        ConnectScreen(graph, onSkip = { skipped = true })
    } else {
        MainScaffold(graph, connected = auth.connected, onConnect = { skipped = false })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainScaffold(graph: AppGraph, connected: Boolean, onConnect: () -> Unit) {
    var routeName by rememberSaveable { mutableStateOf(Route.HOME.name) }
    val route = Route.valueOf(routeName)
    val go = { r: Route -> routeName = r.name }
    val snackbar = remember { SnackbarHostState() }
    val syncing by graph.sync.running.collectAsState()

    LaunchedEffect(Unit) { graph.messages.collect { snackbar.showSnackbar(it) } }

    // Ao abrir (ou ao conectar), atualiza se a última coleta tem mais de 5 minutos.
    LaunchedEffect(connected) {
        if (!connected) return@LaunchedEffect
        val last = withContext(Dispatchers.IO) { graph.sync.status().lastSyncAt }?.let(::parseIsoOrNull)
        if (last == null || System.currentTimeMillis() - last > 5 * 60_000L) graph.syncInBackground(quiet = true)
    }

    BackHandler(enabled = route != Route.HOME) {
        go(if (route in SUBROUTES) Route.MORE else Route.HOME)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(route.title) },
                navigationIcon = {
                    if (route in SUBROUTES) {
                        IconButton(onClick = { go(Route.MORE) }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Voltar") }
                    }
                },
                actions = {
                    if (connected) {
                        IconButton(onClick = { graph.syncInBackground(force = true) }, enabled = !syncing) {
                            if (syncing) {
                                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(Icons.Filled.Refresh, contentDescription = "Atualizar agora")
                            }
                        }
                    } else {
                        TextButton(onClick = onConnect) { Text("Conectar") }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                TABS.forEach { tab ->
                    NavigationBarItem(
                        selected = route == tab || (tab == Route.MORE && route in SUBROUTES),
                        onClick = { go(tab) },
                        icon = { Icon(tab.icon!!, contentDescription = null) },
                        label = { Text(tab.label) },
                    )
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Box(Modifier.padding(padding)) {
            when (route) {
                Route.HOME -> HomeScreen(graph, onImport = { go(Route.IMPORT) })
                Route.TOP -> TopScreen(graph)
                Route.HABITS -> HabitsScreen(graph)
                Route.AI -> AssistantScreen(graph, connected = connected, onConnect = onConnect, onSettings = { go(Route.SETTINGS) })
                Route.MORE -> MoreScreen(onOpen = go)
                Route.HISTORY -> HistoryScreen(graph)
                Route.IMPORT -> ImportScreen(graph, connected = connected)
                Route.SETTINGS -> SettingsScreen(graph, connected = connected, onConnect = onConnect)
            }
        }
    }
}
