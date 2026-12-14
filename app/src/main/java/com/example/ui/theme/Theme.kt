package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

data class KotpSemanticColors(
    val verified: Color,
    val verifiedContainer: Color,
    val hairline: Color
)

val LocalKotpColors = staticCompositionLocalOf {
    KotpSemanticColors(
        verified = VerifiedPine,
        verifiedContainer = VerifiedPineContainer,
        hairline = PaperOutline
    )
}

private val EInkLightColorScheme = lightColorScheme(
    primary = InkPrimary,
    onPrimary = InkOnPrimary,
    primaryContainer = PaperSurfaceVariant,
    onPrimaryContainer = InkPrimary,
    secondary = VerifiedPine,
    onSecondary = InkOnPrimary,
    secondaryContainer = VerifiedPineContainer,
    onSecondaryContainer = VerifiedPine,
    tertiary = AlertVermilion,
    onTertiary = InkOnPrimary,
    background = PaperBackground,
    onBackground = InkPrimary,
    surface = PaperSurface,
    onSurface = InkPrimary,
    surfaceVariant = PaperSurfaceVariant,
    onSurfaceVariant = InkSecondary,
    outline = PaperOutline,
    outlineVariant = PaperOutline,
    error = AlertVermilion,
    onError = InkOnPrimary,
    errorContainer = AlertVermilionContainer,
    onErrorContainer = AlertVermilion
)

private val EInkDarkColorScheme = darkColorScheme(
    primary = NightTextPrimary,
    onPrimary = NightBackground,
    primaryContainer = NightSurfaceVariant,
    onPrimaryContainer = NightTextPrimary,
    secondary = NightVerifiedPine,
    onSecondary = NightBackground,
    secondaryContainer = NightVerifiedPineContainer,
    onSecondaryContainer = NightVerifiedPine,
    tertiary = NightAlertVermilion,
    onTertiary = NightBackground,
    background = NightBackground,
    onBackground = NightTextPrimary,
    surface = NightSurface,
    onSurface = NightTextPrimary,
    surfaceVariant = NightSurfaceVariant,
    onSurfaceVariant = NightTextSecondary,
    outline = NightOutline,
    outlineVariant = NightOutline,
    error = NightAlertVermilion,
    onError = NightBackground,
    errorContainer = NightAlertVermilionContainer,
    onErrorContainer = NightAlertVermilion
)

private val EInkShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(6.dp),
    medium = RoundedCornerShape(10.dp),
    large = RoundedCornerShape(14.dp),
    extraLarge = RoundedCornerShape(18.dp)
)

@Composable
fun KotpTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) EInkDarkColorScheme else EInkLightColorScheme
    val semantic = if (darkTheme) {
        KotpSemanticColors(
            verified = NightVerifiedPine,
            verifiedContainer = NightVerifiedPineContainer,
            hairline = NightOutline
        )
    } else {
        KotpSemanticColors(
            verified = VerifiedPine,
            verifiedContainer = VerifiedPineContainer,
            hairline = PaperOutline
        )
    }

    CompositionLocalProvider(LocalKotpColors provides semantic) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = Typography,
            shapes = EInkShapes,
            content = content
        )
    }
}
