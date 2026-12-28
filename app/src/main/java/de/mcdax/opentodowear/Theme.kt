package de.mcdax.opentodowear

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.wear.compose.material3.ColorScheme
import androidx.wear.compose.material3.MaterialTheme
import java.time.LocalDate

/** Accent colours to choose from. All are light enough for black text on them and for text on black. */
enum class Accent(val color: Color) {
    RED(Color(0xFFFF8A7B)),
    ORANGE(Color(0xFFFFB45E)),
    GREEN(Color(0xFF7FD69A)),
    BLUE(Color(0xFF8AB8FF)),
    PURPLE(Color(0xFFC9AAFF)),
}

private fun Color.on(background: Color, share: Float) = copy(alpha = share).compositeOver(background)

/** Black background (OLED), neutral surfaces, one accent. */
internal fun wristColors(accent: Accent): ColorScheme {
    val hue = accent.color
    val onHue = hue.on(Color.Black, 0.14f)
    return ColorScheme(
        primary = hue,
        primaryDim = hue.on(Color.Black, 0.82f),
        primaryContainer = hue.on(Color.Black, 0.28f),
        onPrimary = onHue,
        onPrimaryContainer = hue.on(Color.White, 0.45f),
        secondary = Color(0xFFD5D7DC),
        secondaryDim = Color(0xFFB4B7BD),
        secondaryContainer = Color(0xFF35373C),
        onSecondary = Color(0xFF1B1C1F),
        onSecondaryContainer = Color(0xFFE6E8EC),
        tertiary = hue,
        tertiaryDim = hue.on(Color.Black, 0.82f),
        tertiaryContainer = hue.on(Color.Black, 0.28f),
        onTertiary = onHue,
        onTertiaryContainer = hue.on(Color.White, 0.45f),
        surfaceContainerLow = Color(0xFF17181A),
        surfaceContainer = Color(0xFF212327),
        surfaceContainerHigh = Color(0xFF2E3035),
        onSurface = Color(0xFFF1F2F4),
        onSurfaceVariant = Color(0xFFB9BDC5),
        outline = Color(0xFF8B8F97),
        outlineVariant = Color(0xFF44474D),
        background = Color.Black,
        onBackground = Color.White,
        error = Color(0xFFFF8178),
        errorDim = Color(0xFFE0675F),
        errorContainer = Color(0xFF5C1F1B),
        onError = Color(0xFF2B0705),
        onErrorContainer = Color(0xFFFFDAD6),
    )
}

/** The ring of a task's checkbox: the usual colours for priority 1 to 3, grey for none. */
internal fun priorityColor(priority: Int): Color = when (priority) {
    1 -> Color(0xFFFF7066)
    2 -> Color(0xFFFFA63D)
    3 -> Color(0xFF75AEFF)
    else -> Color(0xFFA6ABB3)
}

/** Dates: late, today, later. */
internal val LateColor = Color(0xFFFF8178)
internal val TodayColor = Color(0xFF7FD69A)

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

/** What icons and dots need at least to be seen on a button. */
private const val MIN_CONTRAST = 3f
private val ButtonSurface = Color(0xFF212327)

private fun contrast(light: Color, dark: Color) = (light.luminance() + 0.05f) / (dark.luminance() + 0.05f)

/** A project's or label's colour ("#22a06b"), lightened as far as it takes to recognise it on a dark surface. */
internal fun listColor(hex: String): Color? {
    val rgb = hex.removePrefix("#").takeIf { it.length == 6 }?.toLongOrNull(16) ?: return null
    val color = Color(0xFF000000 or rgb)
    return generateSequence(0.78f) { it - 0.08f }.map { color.copy(alpha = it).compositeOver(Color.White) }
        .first { contrast(it, ButtonSurface) >= MIN_CONTRAST }
}

@Composable
fun WristTheme(accent: Accent, content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = wristColors(accent), content = content)
}
