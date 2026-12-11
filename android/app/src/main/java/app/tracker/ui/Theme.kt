package app.tracker.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// Verde do Spotify como único destaque; o resto é neutro. Todos os "containers" são definidos de propósito: os padrões do
// Material 3 são roxos e vazariam nos cartões, na barra de navegação e nos chips.
private val Dark = darkColorScheme(
    primary = Color(0xFF1ED760),
    onPrimary = Color(0xFF04210F),
    primaryContainer = Color(0xFF14532D),
    onPrimaryContainer = Color(0xFFD6F5E0),
    secondaryContainer = Color(0xFF1F3B2A),
    onSecondaryContainer = Color(0xFFD6F5E0),
    background = Color(0xFF121417),
    onBackground = Color(0xFFE8EAED),
    surface = Color(0xFF121417),
    onSurface = Color(0xFFE8EAED),
    surfaceVariant = Color(0xFF1C2025),
    onSurfaceVariant = Color(0xFFA9B0B8),
    surfaceContainerLowest = Color(0xFF0E1013),
    surfaceContainerLow = Color(0xFF171A1E),
    surfaceContainer = Color(0xFF1A1E23),
    surfaceContainerHigh = Color(0xFF1F2429),
    surfaceContainerHighest = Color(0xFF252A30),
    outline = Color(0xFF3A4048),
    outlineVariant = Color(0xFF2C3238),
    error = Color(0xFFFF8A80),
    onError = Color(0xFF3B0A06),
)

private val Light = lightColorScheme(
    primary = Color(0xFF14833B),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD3F2DD),
    onPrimaryContainer = Color(0xFF05301A),
    secondaryContainer = Color(0xFFDDF3E4),
    onSecondaryContainer = Color(0xFF05301A),
    background = Color(0xFFF6F7F8),
    onBackground = Color(0xFF14171A),
    surface = Color(0xFFF6F7F8),
    onSurface = Color(0xFF14171A),
    surfaceVariant = Color(0xFFFFFFFF),
    onSurfaceVariant = Color(0xFF5B636B),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF0F2F3),
    surfaceContainer = Color(0xFFEAEDEF),
    surfaceContainerHigh = Color(0xFFE4E8EA),
    surfaceContainerHighest = Color(0xFFDFE3E6),
    outline = Color(0xFF8A929A),
    outlineVariant = Color(0xFFD2D7DB),
    error = Color(0xFFB3261E),
    onError = Color(0xFFFFFFFF),
)

@Composable
fun TrackerTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (dark) Dark else Light, content = content)
}
