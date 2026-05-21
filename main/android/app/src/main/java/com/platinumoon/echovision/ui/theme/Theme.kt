package com.platinumoon.echovision.ui.theme

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

// ═══════════════════════════════════════════════════════════════════════════════
// EchoVision Theme — Custom dark-first design with premium color palette
// ═══════════════════════════════════════════════════════════════════════════════

private val DarkColorScheme = darkColorScheme(
    primary              = EchoPrimary,
    onPrimary            = EchoOnPrimary,
    primaryContainer     = EchoPrimaryContainer,
    onPrimaryContainer   = EchoPrimaryLight,
    secondary            = EchoSecondary,
    onSecondary          = Color.White,
    secondaryContainer   = EchoSecondaryContainer,
    onSecondaryContainer = EchoSecondaryLight,
    tertiary             = EchoTertiary,
    onTertiary           = Color.Black,
    tertiaryContainer    = Color(0xFF3D2E00),
    onTertiaryContainer  = EchoTertiaryLight,
    error                = EchoError,
    onError              = Color.White,
    errorContainer       = Color(0xFF450A0A),
    onErrorContainer     = EchoErrorLight,
    background           = EchoBgDark,
    onBackground         = EchoTextPrimary,
    surface              = EchoBgDarkElevated,
    onSurface            = EchoTextPrimary,
    surfaceVariant       = EchoBgDarkSurface,
    onSurfaceVariant     = EchoTextSecondary,
    outline              = EchoDivider,
    outlineVariant       = Color(0xFF1E293B),
    inverseSurface       = Color(0xFFE2E8F0),
    inverseOnSurface     = Color(0xFF1E293B),
    inversePrimary       = EchoPrimaryDark,
    surfaceTint          = EchoPrimary,
)

private val LightColorScheme = lightColorScheme(
    primary              = EchoPrimaryDark,
    onPrimary            = Color.White,
    primaryContainer     = EchoPrimaryContainerLight,
    onPrimaryContainer   = EchoPrimaryDark,
    secondary            = EchoSecondaryDark,
    onSecondary          = Color.White,
    secondaryContainer   = EchoSecondaryContainerLight,
    onSecondaryContainer = EchoSecondaryDark,
    tertiary             = EchoTertiaryDark,
    onTertiary           = Color.White,
    tertiaryContainer    = Color(0xFFFFF7ED),
    onTertiaryContainer  = Color(0xFF78350F),
    error                = EchoErrorDark,
    onError              = Color.White,
    errorContainer       = Color(0xFFFEE2E2),
    onErrorContainer     = Color(0xFF7F1D1D),
    background           = EchoBgLight,
    onBackground         = EchoTextPrimaryLight,
    surface              = EchoBgLightElevated,
    onSurface            = EchoTextPrimaryLight,
    surfaceVariant       = EchoBgLightSurface,
    onSurfaceVariant     = EchoTextSecondaryLight,
    outline              = EchoDividerLight,
    outlineVariant       = Color(0xFFE2E8F0),
    inverseSurface       = Color(0xFF1E293B),
    inverseOnSurface     = Color(0xFFF8FAFC),
    inversePrimary       = EchoPrimaryLight,
    surfaceTint          = EchoPrimaryDark,
)

@Composable
fun EchoVisionTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    // Disabled dynamic color to use our custom premium palette consistently
    dynamicColor: Boolean = false,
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

    // Tint the status bar to match our theme
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as Activity).window
            window.statusBarColor = colorScheme.background.toArgb()
            WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = !darkTheme
        }
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = Typography,
        content = content
    )
}