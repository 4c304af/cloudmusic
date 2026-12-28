package app.yunting.expressive

import androidx.compose.material3.adaptive.WindowAdaptiveInfo
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.window.core.layout.WindowSizeClass

/**
 * Provides the official Google Material 3 [WindowAdaptiveInfo] (including Large & Extra-Large
 * width breakpoints and foldable [WindowAdaptiveInfo.windowPosture]) across the app tree.
 *
 * Official breakpoints (dp):
 * - Width: Compact (< 600), Medium (600..839), Expanded (840..1199), Large (1200..1599), Extra-Large (>= 1600)
 * - Height: Compact (< 480), Medium (480..899), Expanded (>= 900)
 */
internal val LocalWindowAdaptiveInfo = compositionLocalOf<WindowAdaptiveInfo> {
    error("LocalWindowAdaptiveInfo not provided")
}

@Composable
internal fun rememberAdaptiveInfo(): WindowAdaptiveInfo =
    currentWindowAdaptiveInfo(supportLargeAndXLargeWidth = true)

internal enum class AdaptiveNavType {
    Bar,
    Rail,
    PermanentDrawer,
}

internal val WindowAdaptiveInfo.isMediumWidthOrLarger: Boolean
    get() = windowSizeClass.isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_MEDIUM_LOWER_BOUND)

internal val WindowAdaptiveInfo.isExpandedWidthOrLarger: Boolean
    get() = windowSizeClass.isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_EXPANDED_LOWER_BOUND)

internal val WindowAdaptiveInfo.isLargeWidthOrLarger: Boolean
    get() = windowSizeClass.isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_LARGE_LOWER_BOUND)

internal val WindowAdaptiveInfo.isExtraLargeWidth: Boolean
    get() = windowSizeClass.isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_EXTRA_LARGE_LOWER_BOUND)

internal val WindowAdaptiveInfo.isCompactHeight: Boolean
    get() = !windowSizeClass.isHeightAtLeastBreakpoint(WindowSizeClass.HEIGHT_DP_MEDIUM_LOWER_BOUND)

internal val WindowAdaptiveInfo.isExpandedHeightOrLarger: Boolean
    get() = windowSizeClass.isHeightAtLeastBreakpoint(WindowSizeClass.HEIGHT_DP_EXPANDED_LOWER_BOUND)

internal val WindowAdaptiveInfo.isTabletopPosture: Boolean
    get() = windowPosture.isTabletop

internal val WindowAdaptiveInfo.navType: AdaptiveNavType
    get() = when {
        isLargeWidthOrLarger -> AdaptiveNavType.PermanentDrawer
        isMediumWidthOrLarger || isCompactHeight -> AdaptiveNavType.Rail
        else -> AdaptiveNavType.Bar
    }

/** Material 3 canonical horizontal margin: 16dp Compact, 24dp Medium+. */
internal val WindowAdaptiveInfo.horizontalMargin: Dp
    get() = if (isMediumWidthOrLarger) 24.dp else 16.dp

/** Material 3 canonical spacing between adjacent panes: 24dp on Medium+. */
internal val WindowAdaptiveInfo.paneSpacing: Dp
    get() = if (isMediumWidthOrLarger) 24.dp else 16.dp

/** Material 3 readable content container width based on official width size class. */
internal val WindowAdaptiveInfo.contentMaxWidth: Dp
    get() = when {
        isExtraLargeWidth -> 1440.dp
        isLargeWidthOrLarger -> 1200.dp
        isExpandedWidthOrLarger -> 1040.dp
        isMediumWidthOrLarger -> 840.dp
        else -> 720.dp
    }

/** True when canonical two-pane (list-detail / supporting pane) layout should be used. */
internal val WindowAdaptiveInfo.supportsTwoPane: Boolean
    get() = isExpandedWidthOrLarger || windowPosture.isTabletop
