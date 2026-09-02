package red.piper.wfanc.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColors =
    lightColorScheme(
        primary = Color(0xFF1F6F5C),
        secondary = Color(0xFF4C6359),
        tertiary = Color(0xFF3D6373),
    )

private val DarkColors =
    darkColorScheme(
        primary = Color(0xFF96D5BE),
        secondary = Color(0xFFB2CCC1),
        tertiary = Color(0xFFA6CCDE),
    )

@Composable
fun WfancTheme(content: @Composable () -> Unit) {
  val colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors
  MaterialTheme(colorScheme = colorScheme, content = content)
}
