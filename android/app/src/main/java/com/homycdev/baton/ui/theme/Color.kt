package com.homycdev.baton.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.Risk
import com.homycdev.baton.data.protocol.SessionStatus

// ------------------------------------------------------------------ Baton dark (default) — docs/DESIGN.md §2.1

val BatonDarkScheme: ColorScheme = darkColorScheme(
    primary = Color(0xFFB4A8FF),
    onPrimary = Color(0xFF22146B),
    primaryContainer = Color(0xFF3B2F8F),
    onPrimaryContainer = Color(0xFFE5E0FF),
    inversePrimary = Color(0xFF5847D8),
    secondary = Color(0xFFC9C4DD),
    onSecondary = Color(0xFF312E42),
    secondaryContainer = Color(0xFF2E2B3D),
    onSecondaryContainer = Color(0xFFE5E0F9),
    tertiary = Color(0xFFFFC46B),
    onTertiary = Color(0xFF442B00),
    tertiaryContainer = Color(0xFF5C3D00),
    onTertiaryContainer = Color(0xFFFFDDB0),
    background = Color(0xFF0B0B10),
    onBackground = Color(0xFFECEAF4),
    surface = Color(0xFF0B0B10),
    onSurface = Color(0xFFECEAF4),
    surfaceVariant = Color(0xFF24242F),
    onSurfaceVariant = Color(0xFFA6A3B5),
    surfaceTint = Color(0xFFB4A8FF),
    inverseSurface = Color(0xFFECEAF4),
    inverseOnSurface = Color(0xFF16161F),
    error = Color(0xFFFF8A80),
    onError = Color(0xFF5F0E0B),
    errorContainer = Color(0xFF7A1B16),
    onErrorContainer = Color(0xFFFFDAD5),
    outline = Color(0xFF45424F),
    outlineVariant = Color(0xFF2A2833),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFF2A2A36),
    surfaceDim = Color(0xFF0B0B10),
    surfaceContainer = Color(0xFF16161F),
    surfaceContainerHigh = Color(0xFF1C1C27),
    surfaceContainerHighest = Color(0xFF24242F),
    surfaceContainerLow = Color(0xFF111118),
    surfaceContainerLowest = Color(0xFF07070A),
)

/** Pure-black variant for OLED panels. */
fun ColorScheme.amoled(): ColorScheme = copy(
    background = Color.Black,
    surface = Color.Black,
    surfaceDim = Color.Black,
    surfaceContainerLowest = Color.Black,
    surfaceContainerLow = Color(0xFF09090D),
    surfaceContainer = Color(0xFF101017),
    surfaceContainerHigh = Color(0xFF16161F),
    surfaceContainerHighest = Color(0xFF1E1E28),
)

// ------------------------------------------------------------------ Baton light — docs/DESIGN.md §2.2

val BatonLightScheme: ColorScheme = lightColorScheme(
    primary = Color(0xFF5847D8),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE5E0FF),
    onPrimaryContainer = Color(0xFF1B0E66),
    inversePrimary = Color(0xFFB4A8FF),
    secondary = Color(0xFF5E5A72),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE3DEF7),
    onSecondaryContainer = Color(0xFF1B182B),
    tertiary = Color(0xFF8A5A00),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFFDDB0),
    onTertiaryContainer = Color(0xFF2C1A00),
    background = Color(0xFFFBF9FF),
    onBackground = Color(0xFF1B1A22),
    surface = Color(0xFFFBF9FF),
    onSurface = Color(0xFF1B1A22),
    surfaceVariant = Color(0xFFE3E0EC),
    onSurfaceVariant = Color(0xFF5D5A6B),
    surfaceTint = Color(0xFF5847D8),
    inverseSurface = Color(0xFF302F38),
    inverseOnSurface = Color(0xFFF3F0FA),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    outline = Color(0xFF8B8899),
    outlineVariant = Color(0xFFCBC7D6),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFFFBF9FF),
    surfaceDim = Color(0xFFDCD9E3),
    surfaceContainer = Color(0xFFEFECF7),
    surfaceContainerHigh = Color(0xFFE9E6F2),
    surfaceContainerHighest = Color(0xFFE3E0EC),
    surfaceContainerLow = Color(0xFFF5F2FC),
    surfaceContainerLowest = Color(0xFFFFFFFF),
)

// ------------------------------------------------------------------ semantic colours — docs/DESIGN.md §2.3

@Immutable
data class BatonColors(
    val claude: Color,
    val claudeContainer: Color,
    val codex: Color,
    val codexContainer: Color,
    val running: Color,
    val waiting: Color,
    val waitingContainer: Color,
    val idle: Color,
    val error: Color,
    val ended: Color,
    val riskLow: Color,
    val riskMedium: Color,
    val riskHigh: Color,
    val diffAddBg: Color,
    val diffAddFg: Color,
    val diffDelBg: Color,
    val diffDelFg: Color,
    val diffHunk: Color,
    val codeBg: Color,
    val isDark: Boolean,
) {
    fun agent(agent: Agent): Color = if (agent == Agent.Claude) claude else codex
    fun agentContainer(agent: Agent): Color = if (agent == Agent.Claude) claudeContainer else codexContainer

    fun status(status: SessionStatus): Color = when (status) {
        SessionStatus.Running -> running
        SessionStatus.Waiting -> waiting
        SessionStatus.Idle -> idle
        SessionStatus.Error -> error
        SessionStatus.Ended -> ended
    }

    fun risk(risk: Risk): Color = when (risk) {
        Risk.Low -> riskLow
        Risk.Medium -> riskMedium
        Risk.High -> riskHigh
    }
}

fun batonDarkColors(scheme: ColorScheme): BatonColors = BatonColors(
    claude = Color(0xFFF0936B),
    claudeContainer = Color(0xFF3D2016),
    codex = Color(0xFF7AD7FF),
    codexContainer = Color(0xFF0F2B3A),
    running = scheme.primary,
    waiting = Color(0xFFFFC46B),
    waitingContainer = Color(0xFF3A2A0C),
    idle = Color(0xFF7FE0A9),
    error = Color(0xFFFF8A80),
    ended = scheme.onSurfaceVariant,
    riskLow = Color(0xFF7FE0A9),
    riskMedium = Color(0xFFFFC46B),
    riskHigh = Color(0xFFFF8A80),
    diffAddBg = Color(0xFF12301F),
    diffAddFg = Color(0xFF9BEBB9),
    diffDelBg = Color(0xFF3A1515),
    diffDelFg = Color(0xFFFFB3AB),
    diffHunk = scheme.primary.copy(alpha = 0.7f),
    codeBg = Color(0xFF121219),
    isDark = true,
)

fun batonLightColors(scheme: ColorScheme): BatonColors = BatonColors(
    claude = Color(0xFFB8532C),
    claudeContainer = Color(0xFFFFE2D6),
    codex = Color(0xFF0A6F9E),
    codexContainer = Color(0xFFD6F1FF),
    running = scheme.primary,
    waiting = Color(0xFF8A5A00),
    waitingContainer = Color(0xFFFFEFD6),
    idle = Color(0xFF1F7A4B),
    error = Color(0xFFBA1A1A),
    ended = scheme.onSurfaceVariant,
    riskLow = Color(0xFF1F7A4B),
    riskMedium = Color(0xFF8A5A00),
    riskHigh = Color(0xFFBA1A1A),
    diffAddBg = Color(0xFFDDF6E6),
    diffAddFg = Color(0xFF14532D),
    diffDelBg = Color(0xFFFDE2E0),
    diffDelFg = Color(0xFF7F1D1D),
    diffHunk = scheme.primary,
    codeBg = Color(0xFFF1EEF8),
    isDark = false,
)

val LocalBatonColors = staticCompositionLocalOf { batonDarkColors(BatonDarkScheme) }
