package com.example.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat

@Immutable
data class BoltColors(
    val wifi: Color,
    val wifiContainer: Color,
    val cellular: Color,
    val cellularContainer: Color,
    val success: Color,
    val successContainer: Color,
    val errorSoft: Color,
    val border: Color,
    val surfaceElevated: Color,
    val isDark: Boolean,
)

val LocalBoltColors = staticCompositionLocalOf {
    BoltColors(
        wifi = CyanWifi,
        wifiContainer = CyanContainerDark,
        cellular = AmberCellular,
        cellularContainer = AmberContainerDark,
        success = EmeraldDone,
        successContainer = EmeraldContainerDark,
        errorSoft = RoseContainerDark,
        border = HairlineBorder,
        surfaceElevated = SlateSurfaceElevated,
        isDark = true,
    )
}

private val DarkColorScheme = darkColorScheme(
    primary = CyanWifi,
    onPrimary = Color(0xFF042028),
    primaryContainer = CyanContainerDark,
    onPrimaryContainer = CyanWifi,
    secondary = AmberCellular,
    onSecondary = Color(0xFF281800),
    secondaryContainer = AmberContainerDark,
    onSecondaryContainer = AmberCellular,
    tertiary = EmeraldDone,
    onTertiary = Color(0xFF022117),
    tertiaryContainer = EmeraldContainerDark,
    onTertiaryContainer = EmeraldDone,
    background = ObsidianBg,
    onBackground = TextPrimaryDark,
    surface = SlateSurface,
    onSurface = TextPrimaryDark,
    surfaceVariant = SlateSurfaceElevated,
    onSurfaceVariant = TextSecondaryDark,
    surfaceContainerLowest = ObsidianBg,
    surfaceContainerLow = SlateSurface,
    surfaceContainer = SlateSurfaceElevated,
    surfaceContainerHigh = SlateSurfaceHigh,
    surfaceContainerHighest = Color(0xFF29364A),
    outline = HairlineBorder,
    outlineVariant = Color(0xFF1D2636),
    error = RoseError,
    onError = Color.White,
    errorContainer = RoseContainerDark,
    onErrorContainer = RoseError,
)

private val LightColorScheme = lightColorScheme(
    primary = CyanWifiDark,
    onPrimary = Color.White,
    primaryContainer = CyanContainerLight,
    onPrimaryContainer = Color(0xFF064E63),
    secondary = AmberCellularDark,
    onSecondary = Color.White,
    secondaryContainer = AmberContainerLight,
    onSecondaryContainer = Color(0xFF78350F),
    tertiary = EmeraldDoneDark,
    onTertiary = Color.White,
    tertiaryContainer = EmeraldContainerLight,
    onTertiaryContainer = Color(0xFF064E3B),
    background = PaperBg,
    onBackground = TextPrimaryLight,
    surface = PaperSurface,
    onSurface = TextPrimaryLight,
    surfaceVariant = PaperSurfaceElevated,
    onSurfaceVariant = TextSecondaryLight,
    surfaceContainerLowest = PaperSurface,
    surfaceContainerLow = PaperBg,
    surfaceContainer = PaperSurfaceElevated,
    surfaceContainerHigh = PaperSurfaceHigh,
    surfaceContainerHighest = Color(0xFFD5DFEA),
    outline = HairlineBorderLight,
    outlineVariant = Color(0xFFE5ECF3),
    error = RoseError,
    onError = Color.White,
    errorContainer = RoseContainerLight,
    onErrorContainer = Color(0xFF9F1239),
)

val BoltShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(26.dp),
)

enum class ThemeMode { DARK, LIGHT, SYSTEM }

@Composable
fun BoltFetchTheme(
    themeMode: ThemeMode = ThemeMode.DARK,
    content: @Composable () -> Unit,
) {
    val darkTheme = when (themeMode) {
        ThemeMode.DARK -> true
        ThemeMode.LIGHT -> false
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme
    val boltColors = if (darkTheme) {
        BoltColors(
            wifi = CyanWifi,
            wifiContainer = CyanContainerDark,
            cellular = AmberCellular,
            cellularContainer = AmberContainerDark,
            success = EmeraldDone,
            successContainer = EmeraldContainerDark,
            errorSoft = RoseContainerDark,
            border = HairlineBorder,
            surfaceElevated = SlateSurfaceElevated,
            isDark = true,
        )
    } else {
        BoltColors(
            wifi = CyanWifiDark,
            wifiContainer = CyanContainerLight,
            cellular = AmberCellularDark,
            cellularContainer = AmberContainerLight,
            success = EmeraldDoneDark,
            successContainer = EmeraldContainerLight,
            errorSoft = RoseContainerLight,
            border = HairlineBorderLight,
            surfaceElevated = PaperSurfaceElevated,
            isDark = false,
        )
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !darkTheme
                isAppearanceLightNavigationBars = !darkTheme
            }
        }
    }

    CompositionLocalProvider(LocalBoltColors provides boltColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = BoltFetchTypography,
            shapes = BoltShapes,
            content = content,
        )
    }
}
