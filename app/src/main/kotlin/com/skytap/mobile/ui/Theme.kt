package com.skytap.mobile.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val SkyCyan = Color(0xFF38BDF8)
val SkyCyanDeep = Color(0xFF0284C7)
val DeepSlate = Color(0xFF0B1120)
val SurfaceSlate = Color(0xFF111A2E)
val CardSlate = Color(0xFF18243D)
val EmeraldOk = Color(0xFF10B981)
val AmberWarn = Color(0xFFF59E0B)
val VioletGuide = Color(0xFFA855F7)
val RoseDanger = Color(0xFFF43F5E)

val SkyTapDarkScheme = darkColorScheme(
    primary = SkyCyan,
    onPrimary = Color(0xFF062033),
    primaryContainer = Color(0xFF0C4A6E),
    onPrimaryContainer = Color(0xFFE0F2FE),
    secondary = VioletGuide,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFF3B0764),
    onSecondaryContainer = Color(0xFFF3E8FF),
    tertiary = EmeraldOk,
    onTertiary = Color(0xFF022C22),
    background = DeepSlate,
    onBackground = Color(0xFFF1F5F9),
    surface = SurfaceSlate,
    onSurface = Color(0xFFF1F5F9),
    surfaceVariant = CardSlate,
    onSurfaceVariant = Color(0xFFCBD5E1),
    outline = Color(0xFF475569),
    outlineVariant = Color(0xFF1E293B),
    error = RoseDanger,
    onError = Color.White,
    errorContainer = Color(0xFF4C0519),
    onErrorContainer = Color(0xFFFFE4E6)
)

val SkyTapLightScheme = lightColorScheme(
    primary = SkyCyanDeep,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE0F2FE),
    onPrimaryContainer = Color(0xFF0C4A6E),
    secondary = Color(0xFF7C3AED),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFF3E8FF),
    onSecondaryContainer = Color(0xFF4C1D95),
    tertiary = Color(0xFF059669),
    onTertiary = Color.White,
    background = Color(0xFFF8FAFC),
    onBackground = Color(0xFF0F172A),
    surface = Color.White,
    onSurface = Color(0xFF0F172A),
    surfaceVariant = Color(0xFFE2E8F0),
    onSurfaceVariant = Color(0xFF334155),
    outline = Color(0xFF64748B),
    outlineVariant = Color(0xFFCBD5E1),
    error = Color(0xFFE11D48),
    onError = Color.White,
    errorContainer = Color(0xFFFFE4E6),
    onErrorContainer = Color(0xFF881337)
)

/**
 * SkyTap Material 3 theme supporting "light", "dark", and "system" (default) modes.
 */
@Composable
fun SkyTapTheme(
    themeMode: String = "system",
    content: @Composable () -> Unit
) {
    val useDark = when (themeMode.trim().lowercase()) {
        "dark" -> true
        "light" -> false
        else -> isSystemInDarkTheme()
    }
    MaterialTheme(
        colorScheme = if (useDark) SkyTapDarkScheme else SkyTapLightScheme,
        content = content
    )
}
