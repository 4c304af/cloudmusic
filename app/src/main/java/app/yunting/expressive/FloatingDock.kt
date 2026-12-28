package app.yunting.expressive

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.dp

// Scroll containers reserve the dock's measured height while drawing behind its transparent margins.
internal val LocalFloatingDockPadding = staticCompositionLocalOf { 0.dp }
