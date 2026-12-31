package com.atlas.app.ui.theme

import com.atlas.app.tr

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

// Colors follow the Atlas design reference in atlas-android-comps/Theme.kt.
private val AtlasTeal = Color(0xFF00697A)
private val AtlasTealContainer = Color(0xFFD7EEF2)
private val AtlasBackground = Color(0xFFF3F6F7)
private val AtlasFill = Color(0xFFE8EDEF)
private val AtlasInkMuted = Color(0xFF5F6B73)
private val AtlasDanger = Color(0xFFB3261E)
private val AtlasOutlineVariant = Color(0xFFD5DDE1)

private val AtlasLightColors = lightColorScheme(
  primary = AtlasTeal,
  onPrimary = Color.White,
  primaryContainer = AtlasTealContainer,
  onPrimaryContainer = Color(0xFF00202A),
  secondary = Color(0xFF4A6268),
  onSecondary = Color.White,
  secondaryContainer = Color(0xFFCDE7EE),
  onSecondaryContainer = Color(0xFF051F24),
  tertiary = Color(0xFF5F5A7A),
  onTertiary = Color.White,
  tertiaryContainer = Color(0xFFE6E0F4),
  onTertiaryContainer = Color(0xFF1D1838),
  background = AtlasBackground,
  onBackground = Color(0xFF14202B),
  surface = Color.White,
  onSurface = Color(0xFF14202B),
  surfaceVariant = AtlasFill,
  onSurfaceVariant = AtlasInkMuted,
  surfaceContainerLowest = Color.White,
  surfaceContainerLow = Color(0xFFF8FAFB),
  surfaceContainer = Color.White,
  surfaceContainerHigh = Color(0xFFEEF2F4),
  surfaceContainerHighest = AtlasFill,
  error = AtlasDanger,
  onError = Color.White,
  errorContainer = Color(0xFFF9DEDC),
  onErrorContainer = Color(0xFF410002),
  outline = Color(0xFF8A959B),
  outlineVariant = AtlasOutlineVariant,
  scrim = Color(0xFF000000),
)

private val AtlasDarkColors = darkColorScheme(
  primary = Color(0xFF7FD4E3),
  onPrimary = Color(0xFF00363F),
  primaryContainer = Color(0xFF00505C),
  onPrimaryContainer = Color(0xFFA6F0FA),
  secondary = Color(0xFFB2D4DB),
  onSecondary = Color(0xFF1D353B),
  secondaryContainer = Color(0xFF344C52),
  onSecondaryContainer = Color(0xFFCDE7EE),
  tertiary = Color(0xFFC9C2E8),
  onTertiary = Color(0xFF302B4E),
  tertiaryContainer = Color(0xFF474166),
  onTertiaryContainer = Color(0xFFE6E0F4),
  background = Color(0xFF0E151B),
  onBackground = Color(0xFFE2E8ED),
  surface = Color(0xFF141D24),
  onSurface = Color(0xFFE2E8ED),
  surfaceVariant = Color(0xFF1E2932),
  onSurfaceVariant = Color(0xFFB4C0C8),
  surfaceContainerLowest = Color(0xFF0A1015),
  surfaceContainerLow = Color(0xFF111920),
  surfaceContainer = Color(0xFF141D24),
  surfaceContainerHigh = Color(0xFF1A242C),
  surfaceContainerHighest = Color(0xFF1E2932),
  error = Color(0xFFFFB4AB),
  onError = Color(0xFF690005),
  errorContainer = Color(0xFF5C1512),
  onErrorContainer = Color(0xFFFFDAD6),
  outline = Color(0xFF7B868E),
  outlineVariant = Color(0xFF33414A),
  scrim = Color(0xFF000000),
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
