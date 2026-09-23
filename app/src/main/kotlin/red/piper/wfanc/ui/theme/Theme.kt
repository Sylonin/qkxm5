package red.piper.wfanc.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext

/** Material You: minSdk 31 always has wallpaper-derived dynamic color, so no static fallback. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun WfancTheme(content: @Composable () -> Unit) {
  val context = LocalContext.current
  val colorScheme =
      if (isSystemInDarkTheme()) dynamicDarkColorScheme(context)
      else dynamicLightColorScheme(context)
  MaterialExpressiveTheme(
      colorScheme = colorScheme,
      motionScheme = MotionScheme.expressive(),
      content = content,
  )
}
