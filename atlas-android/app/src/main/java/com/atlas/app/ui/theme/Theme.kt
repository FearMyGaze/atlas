package com.atlas.app.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

private val AtlasDarkColors = darkColorScheme(
  primary = Color(0xFF4DD0E1),
  onPrimary = Color(0xFF002A30),
  primaryContainer = Color(0xFF00505C),
  onPrimaryContainer = Color(0xFFA6F0FA),
  secondary = Color(0xFFB2EBF2),
  onSecondary = Color(0xFF00363D),
  background = Color(0xFF0B1220),
  onBackground = Color(0xFFE2E8F0),
  surface = Color(0xFF111A2B),
  onSurface = Color(0xFFE2E8F0),
  surfaceVariant = Color(0xFF1B283E),
  onSurfaceVariant = Color(0xFFB6C2D4),
  error = Color(0xFFFF8A80),
  onError = Color(0xFF3B0000),
  errorContainer = Color(0xFF5C1512),
  onErrorContainer = Color(0xFFFFDAD6),
  outline = Color(0xFF4A5A72),
)

private val AtlasLightColors = lightColorScheme(
  primary = Color(0xFF006A7A),
  onPrimary = Color(0xFFFFFFFF),
  primaryContainer = Color(0xFFA8EDF9),
  onPrimaryContainer = Color(0xFF00202A),
  secondary = Color(0xFF4A6268),
  onSecondary = Color(0xFFFFFFFF),
  secondaryContainer = Color(0xFFCDE7EE),
  onSecondaryContainer = Color(0xFF051F24),
  background = Color(0xFFF5FAFC),
  onBackground = Color(0xFF10191E),
  surface = Color(0xFFFFFFFF),
  onSurface = Color(0xFF10191E),
  surfaceVariant = Color(0xFFDCE7EC),
  onSurfaceVariant = Color(0xFF3F484C),
  error = Color(0xFFBA1A1A),
  onError = Color(0xFFFFFFFF),
  errorContainer = Color(0xFFFFDAD6),
  onErrorContainer = Color(0xFF410002),
  outline = Color(0xFF6F797D),
)

@Composable
fun AtlasTheme(content: @Composable () -> Unit) {
  val darkTheme = isSystemInDarkTheme()
  val colors = if (darkTheme) AtlasDarkColors else AtlasLightColors
  val view = LocalView.current
  if (!view.isInEditMode) {
    SideEffect {
      val window = (view.context as? Activity)?.window ?: return@SideEffect
      val controller = WindowCompat.getInsetsController(window, view)
      controller.isAppearanceLightStatusBars = !darkTheme
      controller.isAppearanceLightNavigationBars = !darkTheme
    }
  }
  MaterialTheme(
    colorScheme = colors,
    typography = Typography(),
    content = content,
  )
}
