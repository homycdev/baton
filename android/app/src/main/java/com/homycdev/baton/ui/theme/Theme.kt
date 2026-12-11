package com.homycdev.baton.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.homycdev.baton.data.settings.AppSettings
import com.homycdev.baton.data.settings.ThemeMode

@Composable
fun isBatonDark(settings: AppSettings): Boolean = when (settings.theme) {
    ThemeMode.System -> isSystemInDarkTheme()
    ThemeMode.Dark -> true
    ThemeMode.Light -> false
}

/**
 * Baton theme: curated Iris palette (or Material You when "Wallpaper colours" is on), expressive
 * motion, Baton shapes and type, plus [LocalBatonColors] semantic colours.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun BatonTheme(settings: AppSettings, content: @Composable () -> Unit) {
    val dark = isBatonDark(settings)
    val context = LocalContext.current
    val scheme = remember(dark, settings.dynamicColor, settings.amoled) {
        val base = when {
            settings.dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            dark -> BatonDarkScheme
            else -> BatonLightScheme
        }
        if (dark && settings.amoled) base.amoled() else base
    }
    val batonColors = remember(scheme, dark) { if (dark) batonDarkColors(scheme) else batonLightColors(scheme) }

    CompositionLocalProvider(LocalBatonColors provides batonColors) {
        MaterialExpressiveTheme(
            colorScheme = scheme,
            motionScheme = MotionScheme.expressive(),
            shapes = BatonShapes,
            typography = BatonTypography,
            content = content,
        )
    }
}
