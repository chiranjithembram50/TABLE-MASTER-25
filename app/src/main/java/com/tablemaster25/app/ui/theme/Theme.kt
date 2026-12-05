package com.tablemaster25.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

val ElectricCyan = Color(0xFF4CC9F0)
val NeonViolet = Color(0xFF7209B7)
val ArcadeBlue = Color(0xFF4361EE)
val MintEmerald = Color(0xFF06D6A0)
val SolarGold = Color(0xFFFFD166)
val CoralFlame = Color(0xFFFF6B6B)
val DeepSpace = Color(0xFF0B1026)
val SpaceCard = Color(0xFF151E3F)
val SpaceElevated = Color(0xFF1E2952)

private val GameDarkColors = darkColorScheme(
    primary = ElectricCyan,
    onPrimary = Color(0xFF051329),
    secondary = SolarGold,
    onSecondary = Color(0xFF281B00),
    tertiary = MintEmerald,
    onTertiary = Color(0xFF002116),
    background = DeepSpace,
    onBackground = Color(0xFFF3F6FF),
    surface = SpaceCard,
    onSurface = Color(0xFFF3F6FF),
    surfaceVariant = SpaceElevated,
    onSurfaceVariant = Color(0xFFB9C4E8),
    error = CoralFlame,
    onError = Color.White
)

private val GameLightColors = lightColorScheme(
    primary = Color(0xFF2B4EFF),
    onPrimary = Color.White,
    secondary = Color(0xFFFF9F1C),
    onSecondary = Color(0xFF2A1600),
    tertiary = Color(0xFF00A878),
    onTertiary = Color.White,
    background = Color(0xFFF3F6FF),
    onBackground = Color(0xFF101935),
    surface = Color.White,
    onSurface = Color(0xFF101935),
    surfaceVariant = Color(0xFFE6ECFF),
    onSurfaceVariant = Color(0xFF49567A),
    error = Color(0xFFD90429),
    onError = Color.White
)

private val GameTypography = Typography(
    headlineLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 28.sp,
        letterSpacing = (-0.5).sp
    ),
    headlineMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 22.sp
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 18.sp
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 13.sp
    )
)

@Composable
fun TableMasterTheme(
    themeMode: String = "DARK",
    themeSkinId: String = "theme_arcade",
    content: @Composable () -> Unit
) {
    val useDark = when (themeMode) {
        "LIGHT" -> false
        "DARK" -> true
        else -> isSystemInDarkTheme()
    }

    val baseScheme = if (useDark) GameDarkColors else GameLightColors
    val adjustedScheme = if (useDark) {
        when (themeSkinId) {
            "theme_emerald" -> baseScheme.copy(background = Color(0xFF071E18), surface = Color(0xFF0E2F26), surfaceVariant = Color(0xFF164336), primary = MintEmerald)
            "theme_sunset" -> baseScheme.copy(background = Color(0xFF1F0E24), surface = Color(0xFF2E1635), surfaceVariant = Color(0xFF40204A), primary = SolarGold)
            "theme_royal" -> baseScheme.copy(background = Color(0xFF12101A), surface = Color(0xFF1D192B), surfaceVariant = Color(0xFF2B243D), primary = Color(0xFFFFD166))
            else -> baseScheme
        }
    } else baseScheme

    MaterialTheme(
        colorScheme = adjustedScheme,
        typography = GameTypography,
        content = content
    )
}
