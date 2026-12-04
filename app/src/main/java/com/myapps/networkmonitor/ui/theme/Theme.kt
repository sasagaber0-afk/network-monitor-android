package com.myapps.networkmonitor.ui.theme

import android.app.Activity
import android.os.Build
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

val EmeraldGreen = Color(0xFF10B981)
val ElectricBlue = Color(0xFF3B82F6)
val AmberWarning = Color(0xFFF59E0B)
val CrimsonAlert = Color(0xFFEF4444)
val CyanAccent = Color(0xFF06B6D4)

val TabularNumberStyle = TextStyle(
    fontFeatureSettings = "tnum",
    fontWeight = FontWeight.SemiBold,
)

private val AppTypography = Typography(
    titleLarge = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.Bold),
    titleMedium = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
    bodyMedium = TextStyle(fontSize = 14.sp),
    labelMedium = TextStyle(fontSize = 12.sp, fontFeatureSettings = "tnum"),
)

private fun resolveDarkPalette(paletteId: String): ColorScheme = when (paletteId) {
    "emerald" -> darkColorScheme(
        primary = Color(0xFF22D38B),
        onPrimary = Color(0xFF002112),
        secondary = Color(0xFF60A5FA),
        onSecondary = Color(0xFF082038),
        tertiary = CyanAccent,
        background = Color(0xFF081411),
        surface = Color(0xFF0F201B),
        surfaceVariant = Color(0xFF183029),
        onBackground = Color(0xFFECFDF5),
        onSurface = Color(0xFFECFDF5),
        onSurfaceVariant = Color(0xFF9FBBAE),
        error = CrimsonAlert,
    )
    "sunset" -> darkColorScheme(
        primary = Color(0xFFFB923C),
        onPrimary = Color(0xFF2B1100),
        secondary = Color(0xFFFACC15),
        onSecondary = Color(0xFF261E00),
        tertiary = Color(0xFFF472B6),
        background = Color(0xFF180F0C),
        surface = Color(0xFF241713),
        surfaceVariant = Color(0xFF35231D),
        onBackground = Color(0xFFFFF7ED),
        onSurface = Color(0xFFFFF7ED),
        onSurfaceVariant = Color(0xFFD6B5A7),
        error = CrimsonAlert,
    )
    "violet" -> darkColorScheme(
        primary = Color(0xFFA78BFA),
        onPrimary = Color(0xFF1E1042),
        secondary = Color(0xFF34D399),
        onSecondary = Color(0xFF032318),
        tertiary = CyanAccent,
        background = Color(0xFF100C1D),
        surface = Color(0xFF19142B),
        surfaceVariant = Color(0xFF272042),
        onBackground = Color(0xFFF5F3FF),
        onSurface = Color(0xFFF5F3FF),
        onSurfaceVariant = Color(0xFFB7AED1),
        error = CrimsonAlert,
    )
    "rose" -> darkColorScheme(
        primary = Color(0xFFFB7185),
        onPrimary = Color(0xFF360511),
        secondary = Color(0xFF38BDF8),
        onSecondary = Color(0xFF062333),
        tertiary = AmberWarning,
        background = Color(0xFF1A0D12),
        surface = Color(0xFF27141C),
        surfaceVariant = Color(0xFF3B1F2B),
        onBackground = Color(0xFFFFF1F2),
        onSurface = Color(0xFFFFF1F2),
        onSurfaceVariant = Color(0xFFD7ABB7),
        error = Color(0xFFFF6B6B),
    )
    "gold" -> darkColorScheme(
        primary = Color(0xFFFBBF24),
        onPrimary = Color(0xFF2B1C00),
        secondary = Color(0xFF34D399),
        onSecondary = Color(0xFF042117),
        tertiary = Color(0xFF60A5FA),
        background = Color(0xFF141109),
        surface = Color(0xFF201B0F),
        surfaceVariant = Color(0xFF312918),
        onBackground = Color(0xFFFFFBEB),
        onSurface = Color(0xFFFFFBEB),
        onSurfaceVariant = Color(0xFFCFC29B),
        error = CrimsonAlert,
    )
    "graphite" -> darkColorScheme(
        primary = Color(0xFFCBD5E1),
        onPrimary = Color(0xFF0F172A),
        secondary = EmeraldGreen,
        onSecondary = Color.Black,
        tertiary = Color(0xFF94A3B8),
        background = Color(0xFF0F1115),
        surface = Color(0xFF171A21),
        surfaceVariant = Color(0xFF242933),
        onBackground = Color(0xFFF8FAFC),
        onSurface = Color(0xFFF8FAFC),
        onSurfaceVariant = Color(0xFF9CA3AF),
        error = CrimsonAlert,
    )
    else -> darkColorScheme(
        primary = ElectricBlue,
        onPrimary = Color.White,
        secondary = EmeraldGreen,
        onSecondary = Color.Black,
        tertiary = CyanAccent,
        background = Color(0xFF0B1120),
        surface = Color(0xFF111827),
        surfaceVariant = Color(0xFF1E293B),
        onBackground = Color(0xFFF1F5F9),
        onSurface = Color(0xFFF1F5F9),
        onSurfaceVariant = Color(0xFF94A3B8),
        error = CrimsonAlert,
    )
}

private fun resolveLightPalette(paletteId: String): ColorScheme = when (paletteId) {
    "emerald" -> lightColorScheme(
        primary = Color(0xFF047857),
        onPrimary = Color.White,
        secondary = Color(0xFF1D4ED8),
        onSecondary = Color.White,
        tertiary = Color(0xFF0E7490),
        background = Color(0xFFF2FBF7),
        surface = Color.White,
        surfaceVariant = Color(0xFFD1FAE5),
        onBackground = Color(0xFF06281E),
        onSurface = Color(0xFF06281E),
        onSurfaceVariant = Color(0xFF355E50),
        error = Color(0xFFDC2626),
    )
    "sunset" -> lightColorScheme(
        primary = Color(0xFFC2410C),
        onPrimary = Color.White,
        secondary = Color(0xFFB45309),
        onSecondary = Color.White,
        tertiary = Color(0xFFBE185D),
        background = Color(0xFFFFF8F3),
        surface = Color.White,
        surfaceVariant = Color(0xFFFED7AA),
        onBackground = Color(0xFF291307),
        onSurface = Color(0xFF291307),
        onSurfaceVariant = Color(0xFF6B4230),
        error = Color(0xFFDC2626),
    )
    "violet" -> lightColorScheme(
        primary = Color(0xFF6D28D9),
        onPrimary = Color.White,
        secondary = Color(0xFF059669),
        onSecondary = Color.White,
        tertiary = Color(0xFF0891B2),
        background = Color(0xFFF9F7FF),
        surface = Color.White,
        surfaceVariant = Color(0xFFEDE9FE),
        onBackground = Color(0xFF1D1038),
        onSurface = Color(0xFF1D1038),
        onSurfaceVariant = Color(0xFF53457A),
        error = Color(0xFFDC2626),
    )
    "rose" -> lightColorScheme(
        primary = Color(0xFFBE123C),
        onPrimary = Color.White,
        secondary = Color(0xFF0284C7),
        onSecondary = Color.White,
        tertiary = Color(0xFFD97706),
        background = Color(0xFFFFF5F7),
        surface = Color.White,
        surfaceVariant = Color(0xFFFFE4E6),
        onBackground = Color(0xFF2E0B16),
        onSurface = Color(0xFF2E0B16),
        onSurfaceVariant = Color(0xFF6E3B4A),
        error = Color(0xFFDC2626),
    )
    "gold" -> lightColorScheme(
        primary = Color(0xFFB45309),
        onPrimary = Color.White,
        secondary = Color(0xFF059669),
        onSecondary = Color.White,
        tertiary = Color(0xFF1D4ED8),
        background = Color(0xFFFFFCF0),
        surface = Color.White,
        surfaceVariant = Color(0xFFFEF3C7),
        onBackground = Color(0xFF281D05),
        onSurface = Color(0xFF281D05),
        onSurfaceVariant = Color(0xFF66532B),
        error = Color(0xFFDC2626),
    )
    "graphite" -> lightColorScheme(
        primary = Color(0xFF334155),
        onPrimary = Color.White,
        secondary = Color(0xFF059669),
        onSecondary = Color.White,
        tertiary = Color(0xFF475569),
        background = Color(0xFFF8FAFC),
        surface = Color.White,
        surfaceVariant = Color(0xFFE2E8F0),
        onBackground = Color(0xFF0F172A),
        onSurface = Color(0xFF0F172A),
        onSurfaceVariant = Color(0xFF475569),
        error = Color(0xFFDC2626),
    )
    else -> lightColorScheme(
        primary = Color(0xFF1D4ED8),
        onPrimary = Color.White,
        secondary = Color(0xFF059669),
        onSecondary = Color.White,
        tertiary = Color(0xFF0891B2),
        background = Color(0xFFF8FAFC),
        surface = Color.White,
        surfaceVariant = Color(0xFFE2E8F0),
        onBackground = Color(0xFF0F172A),
        onSurface = Color(0xFF0F172A),
        onSurfaceVariant = Color(0xFF475569),
        error = Color(0xFFDC2626),
    )
}

private fun applyAmoledBlack(scheme: ColorScheme): ColorScheme = scheme.copy(
    background = Color.Black,
    surface = lerp(scheme.surface, Color.Black, 0.55f),
    surfaceVariant = lerp(scheme.surfaceVariant, Color.Black, 0.35f),
)

@Composable
private fun animateColorScheme(target: ColorScheme): ColorScheme {
    val spec = tween<Color>(durationMillis = 360)
    return target.copy(
        primary = animateColorAsState(target.primary, spec, label = "primary").value,
        onPrimary = animateColorAsState(target.onPrimary, spec, label = "onPrimary").value,
        secondary = animateColorAsState(target.secondary, spec, label = "secondary").value,
        onSecondary = animateColorAsState(target.onSecondary, spec, label = "onSecondary").value,
        tertiary = animateColorAsState(target.tertiary, spec, label = "tertiary").value,
        background = animateColorAsState(target.background, spec, label = "background").value,
        surface = animateColorAsState(target.surface, spec, label = "surface").value,
        surfaceVariant = animateColorAsState(target.surfaceVariant, spec, label = "surfaceVariant").value,
        onBackground = animateColorAsState(target.onBackground, spec, label = "onBackground").value,
        onSurface = animateColorAsState(target.onSurface, spec, label = "onSurface").value,
        onSurfaceVariant = animateColorAsState(target.onSurfaceVariant, spec, label = "onSurfaceVariant").value,
        error = animateColorAsState(target.error, spec, label = "error").value,
    )
}

@Composable
fun NetworkMonitorTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    themeMode: String = "system",
    colorPalette: String = "ocean",
    amoledBlack: Boolean = false,
    content: @Composable () -> Unit,
) {
    val isDark = when (themeMode) {
        "dark" -> true
        "light" -> false
        else -> darkTheme
    }
    val context = LocalContext.current
    val baseScheme = when {
        colorPalette == "dynamic" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (isDark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        isDark -> resolveDarkPalette(colorPalette)
        else -> resolveLightPalette(colorPalette)
    }
    val adjusted = if (isDark && amoledBlack) applyAmoledBlack(baseScheme) else baseScheme
    val animated = animateColorScheme(adjusted)

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val activity = view.context as? Activity
            if (activity != null) {
                runCatching {
                    val controller = WindowCompat.getInsetsController(activity.window, view)
                    controller.isAppearanceLightStatusBars = !isDark
                    controller.isAppearanceLightNavigationBars = !isDark
                }
            }
        }
    }

    MaterialTheme(
        colorScheme = animated,
        typography = AppTypography,
        content = content,
    )
}
