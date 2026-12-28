package de.mcdax.opentodowear

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.material3.Dialog
import androidx.wear.compose.material3.Typography

/** One value of a [Aspect]: what it is called, whether it is the current one, and the look with it instead. */
private class Option(val label: String, val current: Boolean, val with: Look, val color: Color? = null, val font: FontFamily? = null, val image: Int? = null)

/** What can be chosen from a list. */
private enum class Aspect(val label: Int) {
    ACCENT(R.string.accent),
    STRENGTH(R.string.strength),
    BACKDROP(R.string.background),
    BUTTONS(R.string.buttons),
    CORNERS(R.string.corners),
    TYPEFACE(R.string.typeface),
    TEXT_SIZE(R.string.text_size),
    ICONS(R.string.icons),
    APP_ICON(R.string.app_icon),
}

@Composable
private fun options(aspect: Aspect, look: Look): List<Option> = when (aspect) {
    Aspect.ACCENT -> Accent.entries.map { Option(stringResource(it.label), it == look.accent, look.copy(accent = it), color = look.copy(accent = it).light) }
    Aspect.STRENGTH -> Strength.entries.map { Option(stringResource(it.label), it == look.strength, look.copy(strength = it), color = look.copy(strength = it).light) }
    Aspect.BACKDROP -> Backdrop.entries.map { Option(stringResource(it.label), it == look.backdrop, look.copy(backdrop = it)) }
    Aspect.BUTTONS -> Buttons.entries.map { Option(stringResource(it.label), it == look.buttons, look.copy(buttons = it)) }
    Aspect.CORNERS -> Corners.entries.map { Option(stringResource(it.label), it == look.corners, look.copy(corners = it)) }
    Aspect.TYPEFACE -> Typeface.entries.map {
        val font = it.family() ?: remember { Typography().labelMedium.fontFamily }
        Option(it.label ?: stringResource(R.string.system_font), it == look.typeface, look.copy(typeface = it), font = font)
    }
    Aspect.TEXT_SIZE -> TextSize.entries.map { Option(stringResource(it.label), it == look.textSize, look.copy(textSize = it)) }
    Aspect.ICONS -> Icons.entries.map { Option(stringResource(it.label), it == look.icons, look.copy(icons = it)) }
    Aspect.APP_ICON -> Accent.entries.map { Option(stringResource(it.label), it == look.appIcon, look.copy(appIcon = it), Color.Unspecified, image = it.appIcon) }
}

/** Colours, shapes and type. Every choice shows at once, so its list stays open until it is swiped away. */
@Composable
internal fun LookScreen(session: Session, list: TransformingLazyColumnState) {
    val settings by session.settings.flow.collectAsState()
    val look = settings.look
    var aspect by rememberSaveable { mutableStateOf<Aspect?>(null) }
    // Session updates the tiles when the settings change.
    fun use(look: Look) = session.settings.update { it.copy(look = look) }

    val title = stringResource(R.string.look)
    val coloured = stringResource(R.string.coloured_icons)
    val reset = stringResource(R.string.look_reset)
    val rows = Aspect.entries.map { Triple(it, stringResource(it.label), options(it, look).first(Option::current).label) }
    Page(list) {
        title(title)
        rows.forEach { (which, label, value) -> button(label, key = which, value = value) { aspect = which } }
        switch(coloured, "coloured icons", look.colouredIcons) { on -> use(look.copy(colouredIcons = on)) }
        if (look != Look()) button(reset, icon = R.drawable.ic_undo) { use(Look()) }
    }
    // Kept while the dialog fades out.
    var shown by remember { mutableStateOf(Aspect.ACCENT) }
    aspect?.let { shown = it }
    Dialog(visible = aspect != null, onDismissRequest = { aspect = null }) {
        val label = stringResource(shown.label)
        val options = options(shown, look)
        Page {
            title(label)
            options.forEach { option ->
                button(
                    option.label, icon = option.image ?: R.drawable.ic_palette.takeIf { option.color != null }, iconColor = option.color,
                    selected = option.current, font = option.font,
                ) { use(option.with) }
            }
        }
    }
}
