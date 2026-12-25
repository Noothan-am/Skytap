package com.skytap.mobile.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val SkyCyan = Color(0xFF38BDF8)
val DeepSlate = Color(0xFF0B1120)
val SurfaceSlate = Color(0xFF111A2E)
val CardSlate = Color(0xFF18243D)
val EmeraldOk = Color(0xFF10B981)
val AmberWarn = Color(0xFFF59E0B)
val VioletGuide = Color(0xFFA855F7)
val RoseDanger = Color(0xFFF43F5E)

private val SkyTapDarkScheme = darkColorScheme(
    primary = SkyCyan,
    onPrimary = Color(0xFF062033),
    secondary = VioletGuide,
    onSecondary = Color.White,
    tertiary = EmeraldOk,
    background = DeepSlate,
    onBackground = Color(0xFFF1F5F9),
    surface = SurfaceSlate,
    onSurface = Color(0xFFF1F5F9),
    surfaceVariant = CardSlate,
    onSurfaceVariant = Color(0xFFCBD5E1),
    error = RoseDanger,
    onError = Color.White
)

@Composable
fun SkyTapTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = SkyTapDarkScheme,
        content = content
    )
}
