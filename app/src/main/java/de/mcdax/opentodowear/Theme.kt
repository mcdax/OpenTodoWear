package de.mcdax.opentodowear

import androidx.annotation.DrawableRes
import androidx.annotation.FontRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.ColorScheme
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Shapes
import androidx.wear.compose.material3.SwitchButtonDefaults
import androidx.wear.compose.material3.Typography
import java.time.LocalDate

private fun Color.on(background: Color, share: Float) = copy(alpha = share).compositeOver(background)

/** Low, middle and high surface, and the quiet text on them. */
private class Surface(val low: Color, val middle: Color, val high: Color, val quiet: Color, val line: Color) {
    fun lifted(share: Float): Surface = Surface(Color.White.on(low, share), Color.White.on(middle, share), Color.White.on(high, share), quiet, line)
}

private fun surface(look: Look) = when (look.buttons) {
    Buttons.NAVY -> Surface(Color(0xFF0F1425), Color(0xFF13192C), Color(0xFF1F263C), Color(0xFFA3ABBF), Color(0xFF232B42))
    Buttons.GREY -> Surface(Color(0xFF17181A), Color(0xFF212327), Color(0xFF2E3035), Color(0xFFB9BDC5), Color(0xFF44474D))
    Buttons.ACCENT -> {
        // Darkened first: that way it is as dark in every strength.
        fun hue(share: Float) = look.accent.solid.on(Color.Black, share).muted(look.strength.share)
        Surface(hue(0.26f), hue(0.36f), hue(0.5f), look.light.on(Color(0xFFC4C8D0), 0.2f), hue(0.6f))
    }
}

/** The colours of the OpenTodo app in its dark theme, as far as [look] does not ask for others. */
internal fun wristColors(look: Look): ColorScheme {
    val (solid, light) = look.solid to look.light
    // On black a surface needs little light of its own to be seen.
    val surface = surface(look).let { if (look.backdrop == Backdrop.BLACK) it else it.lifted(0.05f) }
    val text = Color(0xFFEEF1F7)
    val soft = light.on(surface.middle, 0.2f)
    val onLight = light.on(Color.Black, 0.14f)
    val onSoft = light.on(Color.White, 0.6f)
    return ColorScheme(
        primary = solid,
        primaryDim = solid.on(Color.Black, 0.85f),
        primaryContainer = soft,
        onPrimary = Color.White,
        onPrimaryContainer = onSoft,
        secondary = light,
        secondaryDim = light,
        secondaryContainer = surface.high,
        onSecondary = onLight,
        onSecondaryContainer = text,
        tertiary = light,
        tertiaryDim = light,
        tertiaryContainer = soft,
        onTertiary = onLight,
        onTertiaryContainer = onSoft,
        surfaceContainerLow = surface.low,
        surfaceContainer = surface.middle,
        surfaceContainerHigh = surface.high,
        onSurface = text,
        onSurfaceVariant = surface.quiet,
        outline = Color(0xFF7B808D),
        outlineVariant = surface.line,
        background = look.backdrop.color,
        onBackground = text,
        error = Color(0xFFF0716D),
        errorDim = Color(0xFFF0716D),
        errorContainer = Color(0xFF450A0A),
        onError = Color(0xFF450A0A),
        onErrorContainer = Color(0xFFFCA5A5),
    )
}

@OptIn(ExperimentalTextApi::class)
private fun family(@FontRes font: Int) = FontFamily(listOf(400, 500, 600, 700).map {
    Font(font, FontWeight(it), variationSettings = FontVariation.Settings(FontVariation.weight(it)))
})

private val families = mapOf(
    Typeface.INTER to family(R.font.inter),
    Typeface.NUNITO to family(R.font.nunito),
    Typeface.LORA to family(R.font.lora),
    Typeface.MONO to family(R.font.jetbrains_mono),
)

/** Null for the watch's own font. */
internal fun Typeface.family(): FontFamily? = families[this]

internal fun wristType(look: Look): Typography {
    val family = look.typeface.family()
    val scale = look.textSize.scale * look.typeface.scale
    fun TextStyle.sized() = if (scale == 1f) this else copy(fontSize = fontSize * scale, lineHeight = lineHeight * scale)
    fun TextStyle.own(weight: Int) =
        (if (family == null) this else copy(fontFamily = family, fontWeight = FontWeight(weight), letterSpacing = TextUnit.Unspecified, fontFeatureSettings = null)).sized()
    // Digits of equal width: they count down. Their size depends on the display alone.
    fun TextStyle.digits() = if (family == null) this else copy(fontFamily = family, fontWeight = FontWeight(600), letterSpacing = TextUnit.Unspecified, fontFeatureSettings = "tnum")
    return Typography().let { t ->
        t.copy(
            displayLarge = t.displayLarge.own(700), displayMedium = t.displayMedium.own(700), displaySmall = t.displaySmall.own(700),
            titleLarge = t.titleLarge.own(700), titleMedium = t.titleMedium.own(700), titleSmall = t.titleSmall.own(600),
            labelLarge = t.labelLarge.own(600), labelMedium = t.labelMedium.own(500), labelSmall = t.labelSmall.own(400),
            bodyLarge = t.bodyLarge.own(400), bodyMedium = t.bodyMedium.own(400), bodySmall = t.bodySmall.own(400), bodyExtraSmall = t.bodyExtraSmall.own(400),
            numeralExtraLarge = t.numeralExtraLarge.digits(), numeralLarge = t.numeralLarge.digits(), numeralMedium = t.numeralMedium.digits(),
            numeralSmall = t.numeralSmall.digits(), numeralExtraSmall = t.numeralExtraSmall.digits(),
        )
    }
}

/** The look of everything inside [WristTheme]. */
internal val LocalLook = staticCompositionLocalOf { Look() }

@Composable
internal fun iconPainter(@DrawableRes icon: Int): Painter = painterResource(LocalLook.current.icons.of(icon))

/** Of cards and of buttons, whose own shape does not follow the theme. */
@Composable
internal fun cardShape() = RoundedCornerShape(LocalLook.current.corners.dp.dp)

/** An ordinary button. */
@Composable
internal fun quietColors() = ButtonDefaults.filledTonalButtonColors(
    iconColor = if (LocalLook.current.colouredIcons) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
    // Still to be read while it waits for something.
    disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    disabledSecondaryContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    disabledIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
)

/** The ring of a task's checkbox: the usual colours for priority 1 to 3, grey for none. */
internal fun priorityColor(priority: Int): Color = when (priority) {
    1 -> Color(0xFFF87171)
    2 -> Color(0xFFFB923C)
    3 -> Color(0xFF60A5FA)
    else -> Color(0xFF8B93A5)
}

/** Dates: late, today, later. */
internal val LateColor = Color(0xFFF0716D)
internal val TodayColor = Color(0xFF41D69A)

internal fun dateColor(moment: Moment, clock: Clock): Color? = when {
    overdue(moment, clock) -> LateColor
    moment.date == clock.today -> TodayColor
    else -> null
}

/** A deadline is only missed once its day is over. */
internal fun deadlineColor(deadline: LocalDate, today: LocalDate): Color? = when {
    deadline < today -> LateColor
    deadline == today -> TodayColor
    else -> null
}

/** The lists that have no colour of their own in the account. */
internal val InboxColor = Color(0xFF8AB8FF)
internal val UpcomingColor = Color(0xFFC9AAFF)
internal val HabitsColor = Color(0xFFFFB169)

/** What icons and dots need at least to be seen on a button. */
private const val MIN_CONTRAST = 3f

private fun contrast(light: Color, dark: Color) = (light.luminance() + 0.05f) / (dark.luminance() + 0.05f)

/** A project's or label's colour ("#22a06b"), a little lighter than in the browser. See [seenOn]. */
internal fun listColor(hex: String): Color? {
    val rgb = hex.removePrefix("#").takeIf { it.length == 6 }?.toLongOrNull(16) ?: return null
    return Color(0xFF000000 or rgb).on(Color.White, 0.78f)
}

/** This colour with only [share] of its colourfulness and exactly as light as before. */
internal fun Color.muted(share: Float): Color {
    if (share >= 1f) return this
    val grey = luminance() * (1 - share)
    return with(convert(ColorSpaces.LinearSrgb)) { Color(red * share + grey, green * share + grey, blue * share + grey, alpha, colorSpace) }.convert(ColorSpaces.Srgb)
}

/** This colour of an icon or a dot, lightened as far as it takes to recognise it on the dark [surface]. None stays none: a picture has its own. */
internal fun Color.seenOn(surface: Color): Color = if (this == Color.Unspecified) this else
    generateSequence(1f) { it - 0.05f }.takeWhile { it > 0f }.map { on(Color.White, it) }.firstOrNull { contrast(it, surface) >= MIN_CONTRAST } ?: Color.White

/** On is the light accent with a dark knob: the accent of a main button would hardly stand out from the entry. */
@Composable
internal fun switchColors() = with(MaterialTheme.colorScheme) {
    SwitchButtonDefaults.switchButtonColors(
        checkedContainerColor = surfaceContainer,
        checkedContentColor = onSurface,
        checkedThumbColor = onTertiary,
        checkedThumbIconColor = tertiary,
        checkedTrackColor = tertiary,
        checkedTrackBorderColor = tertiary,
    )
}

@Composable
fun WristTheme(look: Look, content: @Composable () -> Unit) {
    val colors = remember(look) { wristColors(look) }
    val type = remember(look) { wristType(look) }
    val shapes = remember(look) {
        if (look.corners == Corners.ROUND) Shapes() else RoundedCornerShape(look.corners.dp.dp).let { Shapes(medium = it, large = it, extraLarge = it) }
    }
    CompositionLocalProvider(LocalLook provides look) {
        MaterialTheme(colorScheme = colors, typography = type, shapes = shapes) {
            Box(Modifier.fillMaxSize().background(colors.background)) { content() }
        }
    }
}
