package com.controlMyPhone.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable

private val WhiteLightColorScheme = lightColorScheme(
    primary = PrimaryBlue,
    onPrimary = OnPrimaryWhite,
    primaryContainer = SurfaceVariantLight,
    onPrimaryContainer = TextPrimary,
    secondary = TextSecondary,
    onSecondary = OnPrimaryWhite,
    background = PureWhite,
    onBackground = TextPrimary,
    surface = PureWhite,
    onSurface = TextPrimary,
    surfaceVariant = SurfaceVariantLight,
    onSurfaceVariant = TextSecondary,
    outline = BorderLight,
    error = ErrorRed,
    onError = OnPrimaryWhite,
    errorContainer = ErrorBg,
    onErrorContainer = ErrorRed
)

@Composable
fun ControlMyPhoneTheme(
    content: @Composable () -> Unit
) {
    // 使用浅色主题
    MaterialTheme(
        colorScheme = WhiteLightColorScheme,
        typography = Typography,
        content = content
    )
}
