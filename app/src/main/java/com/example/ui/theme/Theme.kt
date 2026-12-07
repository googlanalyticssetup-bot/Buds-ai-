package com.example.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

enum class AppThemeMode(val storageKey: String, val label: String) {
    SYSTEM("system", "Auto"),
    LIGHT("light", "Light"),
    DARK("dark", "Dark");

    companion object {
        fun fromKey(key: String?): AppThemeMode =
            entries.firstOrNull { it.storageKey.equals(key, ignoreCase = true) } ?: SYSTEM
    }
}

private val DarkColorScheme = darkColorScheme(
    primary = OmniBlueDark,
    onPrimary = OmniOnBlueDark,
    primaryContainer = OmniBlueContainerDark,
    onPrimaryContainer = OmniOnBlueContainerDark,
    secondary = OmniTealDark,
    onSecondary = OmniOnTealDark,
    secondaryContainer = OmniTealContainerDark,
    onSecondaryContainer = OmniOnTealContainerDark,
    tertiary = OmniVioletDark,
    onTertiary = OmniOnVioletDark,
    tertiaryContainer = OmniVioletContainerDark,
    onTertiaryContainer = OmniOnVioletContainerDark,
    background = OmniBackgroundDark,
    onBackground = OmniOnSurfaceDark,
    surface = OmniSurfaceDark,
    onSurface = OmniOnSurfaceDark,
    surfaceVariant = OmniSurfaceVariantDark,
    onSurfaceVariant = OmniOnSurfaceVariantDark,
    outline = OmniOutlineDark,
    error = OmniErrorDark,
    onError = OmniOnErrorDark,
    errorContainer = OmniErrorContainerDark,
    onErrorContainer = OmniOnErrorContainerDark
)

private val LightColorScheme = lightColorScheme(
    primary = OmniBlueLight,
    onPrimary = OmniOnBlueLight,
    primaryContainer = OmniBlueContainerLight,
    onPrimaryContainer = OmniOnBlueContainerLight,
    secondary = OmniTealLight,
    onSecondary = OmniOnTealLight,
    secondaryContainer = OmniTealContainerLight,
    onSecondaryContainer = OmniOnTealContainerLight,
    tertiary = OmniVioletLight,
    onTertiary = OmniOnVioletLight,
    tertiaryContainer = OmniVioletContainerLight,
    onTertiaryContainer = OmniOnVioletContainerLight,
    background = OmniBackgroundLight,
    onBackground = OmniOnSurfaceLight,
    surface = OmniSurfaceLight,
    onSurface = OmniOnSurfaceLight,
    surfaceVariant = OmniSurfaceVariantLight,
    onSurfaceVariant = OmniOnSurfaceVariantLight,
    outline = OmniOutlineLight,
    error = OmniErrorLight,
    onError = OmniOnErrorLight,
    errorContainer = OmniErrorContainerLight,
    onErrorContainer = OmniOnErrorContainerLight
)

@Immutable
data class OmniExtendedColors(
    val isDark: Boolean,
    val readyAccent: Color,
    val readyContainer: Color,
    val safetyAccent: Color,
    val safetyContainer: Color,
    val glassSurface: Color,
    val glassSurfaceTop: Color,
    val glassSurfaceBottom: Color,
    val glassInnerCard: Color,
    val glassBorder: Color,
    val glassBorderHighlight: Color,
    val glassBorderEdge: Color,
    val glassScrim: Color,
    val glassGlowPrimary: Color,
    val glassGlowSecondary: Color
)

val LocalOmniColors = staticCompositionLocalOf {
    OmniExtendedColors(
        isDark = false,
        readyAccent = ReadyEmeraldLight,
        readyContainer = ReadyEmeraldContainerLight,
        safetyAccent = SafetyAmberLight,
        safetyContainer = SafetyAmberContainerLight,
        glassSurface = Color(0xCCFFFFFF),
        glassSurfaceTop = Color(0xD9FFFFFF),
        glassSurfaceBottom = Color(0xBFF0F6FF),
        glassInnerCard = Color(0x99E7EDF6),
        glassBorder = Color(0x88FFFFFF),
        glassBorderHighlight = Color(0xCCFFFFFF),
        glassBorderEdge = Color(0x4D1D4ED8),
        glassScrim = Color(0x400F172A),
        glassGlowPrimary = Color(0x331D4ED8),
        glassGlowSecondary = Color(0x2E0F766E)
    )
}

private val OmniShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun OmniVoiceTheme(
    themeMode: AppThemeMode = AppThemeMode.SYSTEM,
    darkTheme: Boolean = when (themeMode) {
        AppThemeMode.SYSTEM -> isSystemInDarkTheme()
        AppThemeMode.LIGHT -> false
        AppThemeMode.DARK -> true
    },
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkColorScheme
        else -> LightColorScheme
    }

    val extendedColors = if (darkTheme) {
        OmniExtendedColors(
            isDark = true,
            readyAccent = ReadyEmeraldDark,
            readyContainer = ReadyEmeraldContainerDark,
            safetyAccent = SafetyAmberDark,
            safetyContainer = SafetyAmberContainerDark,
            glassSurface = colorScheme.surface.copy(alpha = 0.78f),
            glassSurfaceTop = colorScheme.surfaceVariant.copy(alpha = 0.80f),
            glassSurfaceBottom = colorScheme.background.copy(alpha = 0.86f),
            glassInnerCard = colorScheme.surfaceVariant.copy(alpha = 0.56f),
            glassBorder = colorScheme.primary.copy(alpha = 0.42f),
            glassBorderHighlight = Color.White.copy(alpha = 0.30f),
            glassBorderEdge = colorScheme.primary.copy(alpha = 0.24f),
            glassScrim = Color(0x52050811),
            glassGlowPrimary = colorScheme.primary.copy(alpha = 0.26f),
            glassGlowSecondary = colorScheme.secondary.copy(alpha = 0.22f)
        )
    } else {
        OmniExtendedColors(
            isDark = false,
            readyAccent = ReadyEmeraldLight,
            readyContainer = ReadyEmeraldContainerLight,
            safetyAccent = SafetyAmberLight,
            safetyContainer = SafetyAmberContainerLight,
            glassSurface = colorScheme.surface.copy(alpha = 0.80f),
            glassSurfaceTop = Color.White.copy(alpha = 0.86f),
            glassSurfaceBottom = colorScheme.surfaceVariant.copy(alpha = 0.76f),
            glassInnerCard = colorScheme.surface.copy(alpha = 0.62f),
            glassBorder = colorScheme.primary.copy(alpha = 0.32f),
            glassBorderHighlight = Color.White.copy(alpha = 0.92f),
            glassBorderEdge = colorScheme.primary.copy(alpha = 0.28f),
            glassScrim = Color(0x380F172A),
            glassGlowPrimary = colorScheme.primary.copy(alpha = 0.18f),
            glassGlowSecondary = colorScheme.secondary.copy(alpha = 0.16f)
        )
    }

    CompositionLocalProvider(LocalOmniColors provides extendedColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = Typography,
            shapes = OmniShapes,
            content = content
        )
    }
}
