package io.screenstream.mjpeg.ui

import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color

// Keep these defaults in sync with the app module's AppTheme.kt. The app depends on this library.
internal object PreviewAppTheme {
    val lightScheme = lightColorScheme(
        primary = Color(0xFF32628D),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFCFE4FF),
        onPrimaryContainer = Color(0xFF001D34),
        secondary = Color(0xFF526070),
        onSecondary = Color(0xFFFFFFFF),
        secondaryContainer = Color(0xFFD6E4F7),
        onSecondaryContainer = Color(0xFF0F1D2A),
        tertiary = Color(0xFF695779),
        onTertiary = Color(0xFFFFFFFF),
        tertiaryContainer = Color(0xFFF0DBFF),
        onTertiaryContainer = Color(0xFF241532),
        error = Color(0xFFBA1A1A),
        onError = Color(0xFFFFFFFF),
        errorContainer = Color(0xFFFFDAD6),
        onErrorContainer = Color(0xFF410002),
        background = Color(0xFFF8F9FF),
        onBackground = Color(0xFF191C20),
        surface = Color(0xFFF8F9FF),
        onSurface = Color(0xFF191C20),
        surfaceVariant = Color(0xFFDEE3EB),
        onSurfaceVariant = Color(0xFF42474E),
        outline = Color(0xFF73777F),
        outlineVariant = Color(0xFFC2C7CF),
        scrim = Color(0xFF000000),
        inverseSurface = Color(0xFF2D3135),
        inverseOnSurface = Color(0xFFEFF1F6),
        inversePrimary = Color(0xFF9DCAFC),
        surfaceDim = Color(0xFFD8DAE0),
        surfaceBright = Color(0xFFF8F9FF),
        surfaceContainerLowest = Color(0xFFFFFFFF),
        surfaceContainerLow = Color(0xFFF2F3F9),
        surfaceContainer = Color(0xFFECEEF4),
        surfaceContainerHigh = Color(0xFFE6E8EE),
        surfaceContainerHighest = Color(0xFFE0E2E8),
    )

    val darkScheme = darkColorScheme(
        primary = Color(0xFF9DCAFC),
        onPrimary = Color(0xFF003355),
        primaryContainer = Color(0xFF144A74),
        onPrimaryContainer = Color(0xFFCFE4FF),
        secondary = Color(0xFFBAC8DA),
        onSecondary = Color(0xFF243240),
        secondaryContainer = Color(0xFF3B4857),
        onSecondaryContainer = Color(0xFFD6E4F7),
        tertiary = Color(0xFFD5BEE5),
        onTertiary = Color(0xFF3A2A48),
        tertiaryContainer = Color(0xFF514060),
        onTertiaryContainer = Color(0xFFF0DBFF),
        error = Color(0xFFFFB4AB),
        onError = Color(0xFF690005),
        errorContainer = Color(0xFF93000A),
        onErrorContainer = Color(0xFFFFDAD6),
        background = Color(0xFF101418),
        onBackground = Color(0xFFE0E2E8),
        surface = Color(0xFF101418),
        onSurface = Color(0xFFE0E2E8),
        surfaceVariant = Color(0xFF42474E),
        onSurfaceVariant = Color(0xFFC2C7CF),
        outline = Color(0xFF8C9199),
        outlineVariant = Color(0xFF42474E),
        scrim = Color(0xFF000000),
        inverseSurface = Color(0xFFE0E2E8),
        inverseOnSurface = Color(0xFF2D3135),
        inversePrimary = Color(0xFF32628D),
        surfaceDim = Color(0xFF101418),
        surfaceBright = Color(0xFF36393E),
        surfaceContainerLowest = Color(0xFF0B0E12),
        surfaceContainerLow = Color(0xFF191C20),
        surfaceContainer = Color(0xFF1D2024),
        surfaceContainerHigh = Color(0xFF272A2F),
        surfaceContainerHighest = Color(0xFF32353A),
    )

    val typography = Typography()
}
