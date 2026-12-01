package com.bettercallsoul.call

import android.content.Context
import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import com.bettercallsoul.ThemeChoice
import com.bettercallsoul.container

/** The call screens' colours: [ink] for text and icons, [soft] for the quieter lines, [fill] behind small buttons. */
@Immutable
class CallPalette(
    val dark: Boolean,
    /** What the window shows before the screen is drawn, and the top corner of [backdrop]. */
    val window: Color,
    val backdrop: Brush,
    /** The middle of [backdrop], where the answer's green circle settles. */
    val tone: Color,
    val ink: Color,
    val soft: Color,
    val fill: Color,
    /** A switch that is on: a solid face with the icon cut out of it. */
    val activeFill: Color,
    val activeInk: Color,
)

internal val DarkCall = CallPalette(
    dark = true,
    window = Color(0xFF2B3036),
    backdrop = Brush.linearGradient(listOf(Color(0xFF2B3036), Color(0xFF14181C), Color(0xFF3A4046))),
    tone = Color(0xFF14181C),
    ink = Color.White,
    soft = Color(0xFFC9CDD2),
    fill = Color.White.copy(alpha = 0.15f),
    activeFill = Color.White,
    activeInk = Color.Black,
)

internal val LightCall = CallPalette(
    dark = false,
    window = Color(0xFFF5F6F8),
    backdrop = Brush.linearGradient(listOf(Color(0xFFF5F6F8), Color(0xFFE2E5E9), Color(0xFFF8F9FB))),
    tone = Color(0xFFE2E5E9),
    ink = Color(0xFF111316),
    soft = Color(0xFF575D64),
    fill = Color.Black.copy(alpha = 0.07f),
    activeFill = Color(0xFF111316),
    activeInk = Color.White,
)

val LocalCallPalette = staticCompositionLocalOf { DarkCall }

internal val Ink: Color
    @Composable @ReadOnlyComposable get() = LocalCallPalette.current.ink

internal val Soft: Color
    @Composable @ReadOnlyComposable get() = LocalCallPalette.current.soft

/** The call screens follow the app's theme, like every other screen. */
fun callScreenDark(context: Context): Boolean = when (context.container.themeChoice) {
    ThemeChoice.System -> context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    ThemeChoice.Light -> false
    ThemeChoice.Dark -> true
}

fun callPalette(context: Context): CallPalette = if (callScreenDark(context)) DarkCall else LightCall
