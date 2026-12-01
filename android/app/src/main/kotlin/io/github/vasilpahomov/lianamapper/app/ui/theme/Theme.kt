package io.github.vasilpahomov.lianamapper.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/*
 * The app is used in a dark room, with the phone at arm's length: the dark scheme is the one designed first.
 * Its surfaces are near black with a hint of blue, so that the screen adds little light to the scene and the
 * eyes stay adapted to the dark; the accent is a warm amber, the colour of a garland, bright enough to read at
 * a glance. Text keeps at least 7:1 against its background. No dynamic colour: a wallpaper-derived scheme could
 * be bright, pale or low in contrast.
 */

private val DarkColors: ColorScheme = darkColorScheme(
    primary = Color(0xFFFFB95C),
    onPrimary = Color(0xFF2E1800),
    primaryContainer = Color(0xFF5C3B00),
    onPrimaryContainer = Color(0xFFFFDDB4),
    inversePrimary = Color(0xFF875300),
    secondary = Color(0xFFB4C5FF),
    onSecondary = Color(0xFF0E2259),
    secondaryContainer = Color(0xFF26386F),
    onSecondaryContainer = Color(0xFFDCE1FF),
    tertiary = Color(0xFF8ED6A4),
    onTertiary = Color(0xFF00391C),
    tertiaryContainer = Color(0xFF00522B),
    onTertiaryContainer = Color(0xFFA9F2BE),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF0D1015),
    onBackground = Color(0xFFE6E8EC),
    surface = Color(0xFF0D1015),
    onSurface = Color(0xFFE6E8EC),
    surfaceVariant = Color(0xFF2A3039),
    onSurfaceVariant = Color(0xFFC0C7D2),
    surfaceTint = Color(0xFFFFB95C),
    inverseSurface = Color(0xFFE6E8EC),
    inverseOnSurface = Color(0xFF2B2F35),
    outline = Color(0xFF8A929D),
    outlineVariant = Color(0xFF3F4650),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFF33383F),
    surfaceDim = Color(0xFF0D1015),
    surfaceContainerLowest = Color(0xFF080A0E),
    surfaceContainerLow = Color(0xFF13171D),
    surfaceContainer = Color(0xFF181C23),
    surfaceContainerHigh = Color(0xFF1F242C),
    surfaceContainerHighest = Color(0xFF2A2F37),
)

private val LightColors: ColorScheme = lightColorScheme(
    primary = Color(0xFF7A4A00),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFFFDDB4),
    onPrimaryContainer = Color(0xFF291800),
    inversePrimary = Color(0xFFFFB95C),
    secondary = Color(0xFF3D5193),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFDCE1FF),
    onSecondaryContainer = Color(0xFF001551),
    tertiary = Color(0xFF006D3B),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFA9F2BE),
    onTertiaryContainer = Color(0xFF00210E),
    error = Color(0xFFB3261E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    background = Color(0xFFFBF8F4),
    onBackground = Color(0xFF1D1B18),
    surface = Color(0xFFFBF8F4),
    onSurface = Color(0xFF1D1B18),
    surfaceVariant = Color(0xFFEFE0CF),
    onSurfaceVariant = Color(0xFF4A4237),
    surfaceTint = Color(0xFF7A4A00),
    inverseSurface = Color(0xFF32302C),
    inverseOnSurface = Color(0xFFF6F0E9),
    outline = Color(0xFF7C7366),
    outlineVariant = Color(0xFFCFC4B5),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFFFBF8F4),
    surfaceDim = Color(0xFFDDD9D4),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF6F2EE),
    surfaceContainer = Color(0xFFF0ECE8),
    surfaceContainerHigh = Color(0xFFEAE6E2),
    surfaceContainerHighest = Color(0xFFE4E1DC),
)

/** Material 3 type, a step bolder in the titles and labels: read at arm's length in the dark. */
private val LianaTypography: Typography = Typography().let { base ->
    base.copy(
        titleLarge = base.titleLarge.copy(fontWeight = FontWeight.SemiBold),
        titleMedium = base.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        labelLarge = base.labelLarge.copy(fontWeight = FontWeight.SemiBold, fontSize = 16.sp),
        bodyLarge = base.bodyLarge.copy(fontSize = 17.sp),
    )
}

/**
 * The theme of the app. It follows the system's dark setting; the capture screen, which is used in a dark room
 * whatever the system says, may pass `darkTheme = true`.
 */
@Composable
fun LianaMapperTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        typography = LianaTypography,
        content = content,
    )
}
