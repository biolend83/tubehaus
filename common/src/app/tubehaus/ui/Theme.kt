package app.tubehaus.ui

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.sp

// The look of the TubeHaus web app 1.0 (web/y/app.css, "Flow look"): one calm background, soft grey
// boxes instead of lines, big round corners, pill buttons and tabs, a soft teal for "you are here",
// bolder titles, and the Pretendard font.
val Red = Color(0xFFFF0033)
val Blue = Color(0xFF065FD4)
/** the TubeHaus teal (the house in the logo); on a TV it marks what the remote has selected */
val Teal = Color(0xFF2DD4BF)

/** the teal of "you are here" and of switches that are on: deeper on a light page, as on the web (--acc) */
val accent: Color
    @Composable @ReadOnlyComposable get() = when {
        LocalLook.current == 3 -> if (MaterialTheme.colorScheme.background.luminance() < 0.5f) Color(0xFF3EA6FF) else Color(0xFF065FD4)
        LocalLook.current == 4 -> YouTubeRed
        MaterialTheme.colorScheme.background.luminance() < 0.5f -> Teal
        else -> Color(0xFF0D9488)
    }

/** the blue of links in descriptions, comments and posts, as on YouTube: deeper on a light page (#579) */
val linkBlue: Color
    @Composable @ReadOnlyComposable get() = if (MaterialTheme.colorScheme.background.luminance() < 0.5f) Color(0xFF3EA6FF) else Blue

/** the soft teal behind the open tab and the chosen section (--acc-soft) */
val accentSoft: Color
    @Composable @ReadOnlyComposable get() = when {
        LocalLook.current == 3 -> if (MaterialTheme.colorScheme.background.luminance() < 0.5f) Color.White.copy(alpha = 0.14f) else Color.Black.copy(alpha = 0.07f)
        LocalLook.current == 4 -> YouTubeRed.copy(alpha = if (MaterialTheme.colorScheme.background.luminance() < 0.5f) 0.2f else 0.12f)
        MaterialTheme.colorScheme.background.luminance() < 0.5f -> Teal.copy(alpha = 0.18f)
        else -> Color(0xFF14B8A6).copy(alpha = 0.16f)
    }

/** Settings → Design: 0 classic, 3 TubeHaus 1.5, 4 YouTube (1 and 2 were the big cards and glass looks, now shown as 3) */
val LocalLook = androidx.compose.runtime.compositionLocalOf { 0 }

// TubeHaus 1.5: YouTube's own greys, a near-black night (dark) or plain white (light), with YouTube's
// blue for "you are here" (it was a blue-tinted night with periwinkle, which looked unlike YouTube)
private val auroraDark by lazy { dark.copy(
    background = Color(0xFF0F0F0F), surface = Color(0xFF0F0F0F), surfaceContainerLowest = Color(0xFF0F0F0F),
    surfaceContainerLow = Color(0xFF161616), surfaceContainer = Color(0xFF1E1E1E), surfaceContainerHigh = Color(0xFF272727),
    surfaceContainerHighest = Color(0xFF3A3A3A), surfaceVariant = Color(0xFF272727), onSurfaceVariant = Color(0xFFAAAAAA),
    outline = Color(0xFF303030), outlineVariant = Color(0xFF303030), secondaryContainer = Color(0x333EA6FF),
    secondary = Color(0xFF3EA6FF),
) }
private val auroraLight by lazy { light.copy(
    background = Color.White, surface = Color.White, surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF9F9F9), surfaceContainer = Color(0xFFF2F2F2), surfaceContainerHigh = Color.White,
    surfaceContainerHighest = Color(0xFFE5E5E5), surfaceVariant = Color(0xFFF2F2F2), onSurfaceVariant = Color(0xFF606060),
    outline = Color(0xFFE5E5E5), outlineVariant = Color(0xFFE5E5E5), secondaryContainer = Color(0x29065FD4),
    secondary = Color(0xFF065FD4),
) }

/** the YouTube look's red: the colour of YouTube's logo, its progress bar and Subscribe */
private val YouTubeRed = Color(0xFFFF0033)

// the YouTube look: YouTube's own greys (as TubeHaus 1.5), with its red where that one has blue
private val youtubeDark by lazy { auroraDark.copy(secondary = YouTubeRed, secondaryContainer = YouTubeRed.copy(alpha = 0.2f)) }
private val youtubeLight by lazy { auroraLight.copy(secondary = YouTubeRed, secondaryContainer = YouTubeRed.copy(alpha = 0.12f)) }

// surfaceVariant: chips, pills, picture placeholders (--chip); surfaceContainer: the boxes that hold
// rows, settings and descriptions (--box); surfaceContainerHigh: what sits on a box, such as the circle
// behind a row's icon (--box2); secondaryContainer: the pill behind the open tab (--acc-soft)
private val light = lightColorScheme(
    primary = Color(0xFF0F0F0F), onPrimary = Color.White,
    secondary = Blue, onSecondary = Color.White,
    secondaryContainer = Color(0x2914B8A6), onSecondaryContainer = Color(0xFF0F0F0F),
    background = Color.White, onBackground = Color(0xFF0F0F0F),
    surface = Color.White, onSurface = Color(0xFF0F0F0F),
    surfaceVariant = Color(0xFFEEF0F2), onSurfaceVariant = Color(0xFF5F6368),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFF7F8F9),
    surfaceContainer = Color(0xFFF2F3F5), surfaceContainerHigh = Color.White, surfaceContainerHighest = Color(0xFFE1E4E8),
    outline = Color(0xFFE6E8EB), outlineVariant = Color(0xFFE6E8EB), error = Color(0xFFCC0000),
)

private val dark = darkColorScheme(
    primary = Color(0xFFF1F1F1), onPrimary = Color(0xFF0F0F0F),
    secondary = Color(0xFF3EA6FF), onSecondary = Color(0xFF0F0F0F),
    secondaryContainer = Color(0x2E2DD4BF), onSecondaryContainer = Color(0xFFF1F1F1),
    background = Color(0xFF0F0F0F), onBackground = Color(0xFFF1F1F1),
    surface = Color(0xFF0F0F0F), onSurface = Color(0xFFF1F1F1),
    surfaceVariant = Color(0xFF232428), onSurfaceVariant = Color(0xFFA7ABB2),
    surfaceContainerLowest = Color(0xFF0F0F0F), surfaceContainerLow = Color(0xFF16171A),
    surfaceContainer = Color(0xFF1C1D20), surfaceContainerHigh = Color(0xFF2B2D31), surfaceContainerHighest = Color(0xFF303237),
    outline = Color(0xFF2A2C30), outlineVariant = Color(0xFF2A2C30), error = Color(0xFFFF4E45),
)

/** a design's dark side with pure black behind everything: the pixels of an AMOLED screen switch off, the design's colours stay */
private fun blackOf(d: ColorScheme) = d.copy(
    background = Color.Black, surface = Color.Black, surfaceContainerLowest = Color.Black, surfaceContainerLow = Color(0xFF0B0B0C),
    surfaceVariant = Color(0xFF1C1D20), surfaceContainer = Color(0xFF141517), surfaceContainerHigh = Color(0xFF232428),
)
private val black by lazy { blackOf(dark) }
private val auroraBlack by lazy { blackOf(auroraDark) }
private val youtubeBlack by lazy { blackOf(youtubeDark) }

/** the web's type: bold titles drawn a touch tighter, quiet details */
private fun type(f: FontFamily?): Typography {
    val d = Typography()
    fun TextStyle.f() = if (f != null) copy(fontFamily = f) else this
    return Typography(
        displayLarge = d.displayLarge.f(), displayMedium = d.displayMedium.f(), displaySmall = d.displaySmall.f(),
        headlineLarge = d.headlineLarge.copy(fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.6).sp).f(),
        headlineMedium = d.headlineMedium.copy(fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.5).sp).f(),
        headlineSmall = d.headlineSmall.copy(fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.4).sp).f(),
        titleLarge = TextStyle(fontSize = 21.sp, fontWeight = FontWeight.ExtraBold, lineHeight = 28.sp, letterSpacing = (-0.4).sp).f(),
        titleMedium = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.SemiBold, lineHeight = 22.sp, letterSpacing = (-0.1).sp).f(),
        titleSmall = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.SemiBold, lineHeight = 21.sp, letterSpacing = (-0.1).sp).f(),
        bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 23.sp).f(),
        bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp).f(),
        bodySmall = TextStyle(fontSize = 13.sp, lineHeight = 18.sp).f(),
        labelLarge = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold).f(),
        labelMedium = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold, lineHeight = 16.sp).f(),
        labelSmall = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Medium, lineHeight = 14.sp).f(),
    )
}

/**
 * Settings → Display → Corners: every rounded corner in the app times [k], from square (0) to
 * twice as round (2); a pill (50%) stays a pill unless the corners are square.
 */
object Corners {
    var k by androidx.compose.runtime.mutableFloatStateOf(1f)
}

fun Round(size: Dp): RoundedCornerShape = RoundedCornerShape(size * Corners.k)
fun Round(percent: Int): RoundedCornerShape = RoundedCornerShape(if (Corners.k == 0f) 0 else percent)
fun Round(topStart: Dp = 0.dp, topEnd: Dp = 0.dp, bottomEnd: Dp = 0.dp, bottomStart: Dp = 0.dp): RoundedCornerShape {
    val k = Corners.k
    return RoundedCornerShape(topStart * k, topEnd * k, bottomEnd * k, bottomStart * k)
}

/** rounder everything: menus 16, cards 18, sheets and dialogs 24 */
private fun shapes() = Shapes(
    extraSmall = Round(12.dp),
    small = Round(14.dp),
    medium = Round(18.dp),
    large = Round(24.dp),
    extraLarge = Round(24.dp),
)

/**
 * How things move (the Material 3 motion tokens): short for presses and small things, medium for
 * pages, long for big surfaces. Pages arrive on the emphasized curve: quick out, a soft landing.
 */
object Motion {
    const val SHORT = 150
    const val MEDIUM = 250
    const val LONG = 350
    val standard = CubicBezierEasing(0.2f, 0f, 0f, 1f)
    val emphasizedIn = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)
    val emphasizedOut = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)
    /** the web's --e-out: things that arrive (pages, cards) */
    val out = CubicBezierEasing(0.2f, 0.8f, 0.2f, 1f)
}

@Composable
fun TubeTheme(mode: Int, wallpaper: ((Boolean) -> ColorScheme?)? = null, font: FontFamily? = null, look: Int = 0, night: Int = 2,
              corners: Int = 100, content: @Composable () -> Unit) {
    (corners.coerceIn(0, 200) / 100f).let { if (Corners.k != it) Corners.k = it }
    // 0 follow the system, 1 light, 2 dark, 3 black (pure black for AMOLED screens),
    // 4 the wallpaper's colours (Material You, Android 12+), light or dark with the system
    val darkOn = when (mode) { 1 -> false; 2, 3 -> true; else -> isSystemInDarkTheme() }
    // black keeps the design's colours (the bar's accent among them)
    val blackFor = when (look) { 3 -> auroraBlack; 4 -> youtubeBlack; else -> black }
    val scheme = when {
        mode == 3 -> blackFor
        // following the system, its dark side can be the black one (#78)
        mode == 0 && darkOn && night == 3 -> blackFor
        mode == 4 -> wallpaper?.invoke(darkOn) ?: if (darkOn) dark else light
        look == 3 -> if (darkOn) auroraDark else auroraLight
        look == 4 -> if (darkOn) youtubeDark else youtubeLight
        darkOn -> dark
        else -> light
    }
    val typography = androidx.compose.runtime.remember(font) { type(font) }
    androidx.compose.runtime.CompositionLocalProvider(LocalLook provides look) {
        val shapes = androidx.compose.runtime.remember(Corners.k) { shapes() }
        MaterialTheme(colorScheme = scheme, typography = typography, shapes = shapes, content = content)
    }
}
