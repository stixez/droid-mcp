package io.droidmcp.app.ui.theme

import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.droidmcp.app.data.settings.AppSettings
import io.droidmcp.app.data.settings.ThemeMode
import kotlinx.coroutines.flow.Flow

/** [content] in the theme the user picked, with system bar icons to match. [onThemeMode] gets the choice once it's read. */
@Composable
fun ComponentActivity.ActivityTheme(settings: Flow<AppSettings>, onThemeMode: (ThemeMode) -> Unit = {}, content: @Composable () -> Unit) {
    // Null until DataStore has loaded: acting on the defaults would flip the night mode
    // (and recreate the activity) on every cold start.
    val loaded by settings.collectAsStateWithLifecycle(initialValue = null)
    val themeMode = loaded?.themeMode
    val dark = when (themeMode) {
        ThemeMode.Light -> false
        ThemeMode.Dark -> true
        ThemeMode.System, null -> isSystemInDarkTheme()
    }
    // Status and navigation bar icons must contrast with the app's theme, not the phone's.
    DisposableEffect(dark) {
        val transparent = Color.TRANSPARENT
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(transparent, transparent) { dark },
            navigationBarStyle = SystemBarStyle.auto(transparent, transparent) { dark },
        )
        onDispose {}
    }
    LaunchedEffect(themeMode) { themeMode?.let(onThemeMode) }
    DroidMcpTheme(darkTheme = dark, content = content)
}
