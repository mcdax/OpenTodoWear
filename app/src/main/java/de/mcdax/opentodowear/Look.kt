package de.mcdax.opentodowear

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.annotation.StyleRes
import androidx.compose.ui.graphics.Color

/** What the user can choose about how the app looks; the choices are names in the settings, so do not rename them. */
data class Look(
    val accent: Accent = Accent.GREEN,
    val backdrop: Backdrop = Backdrop.BLACK,
    val buttons: Buttons = Buttons.GREY,
    val corners: Corners = Corners.ROUND,
    val typeface: Typeface = Typeface.SYSTEM,
    val textSize: TextSize = TextSize.NORMAL,
    val icons: Icons = Icons.LINE,
    val colouredIcons: Boolean = false,
    val appIcon: Accent = Accent.GREEN,
    val strength: Strength = Strength.VIVID,
) {
    /** The colours of [accent] in the chosen [strength]. */
    val solid: Color get() = accent.solid.muted(strength.share)
    val light: Color get() = accent.light.muted(strength.share)

    /** Name and value of each choice, for the settings. */
    fun stored(): Map<String, String> = mapOf(
        ACCENT to accent.name, "backdrop" to backdrop.name, "buttons" to buttons.name, "corners" to corners.name,
        "typeface" to typeface.name, "textSize" to textSize.name, "icons" to icons.name, "colouredIcons" to colouredIcons.toString(),
        "appIcon" to appIcon.name, "strength" to strength.name,
    )

    companion object {
        /** Not "accent": that is what versions before 0.4.0 wrote, whose colours were others. Everybody starts with the new look. */
        private const val ACCENT = "accentColour"

        /** The opposite of [stored]; what is missing or unknown is as in a new app. */
        fun read(value: (String) -> String?): Look {
            val new = Look()
            return Look(
                accent = choice(value(ACCENT), new.accent),
                backdrop = choice(value("backdrop"), new.backdrop),
                buttons = choice(value("buttons"), new.buttons),
                corners = choice(value("corners"), new.corners),
                typeface = choice(value("typeface"), new.typeface),
                textSize = choice(value("textSize"), new.textSize),
                icons = choice(value("icons"), new.icons),
                colouredIcons = value("colouredIcons")?.toBooleanStrictOrNull() ?: new.colouredIcons,
                appIcon = choice(value("appIcon"), new.appIcon),
                strength = choice(value("strength"), new.strength),
            )
        }

        private inline fun <reified E : Enum<E>> choice(name: String?, default: E): E = enumValues<E>().firstOrNull { it.name == name } ?: default
    }
}

/**
 * [solid] is the surface of a main button and carries white text; [light] is for text and icons on a dark surface.
 * [appIcon] and [splash] are the app's own icon in this colour (docs/make_icon.py) and the start screen with it.
 */
enum class Accent(
    @param:StringRes val label: Int, val solid: Color, val light: Color, @param:DrawableRes val appIcon: Int, @param:StyleRes val splash: Int,
) {
    GREEN(R.string.green, Color(0xFF047857), Color(0xFF41D69A), R.mipmap.ic_launcher_round, R.style.AppTheme_Starting),
    TEAL(R.string.teal, Color(0xFF0E7490), Color(0xFF22D3EE), R.mipmap.ic_launcher_teal, R.style.AppTheme_Starting_Teal),
    BLUE(R.string.blue, Color(0xFF1D4ED8), Color(0xFF7DB0FF), R.mipmap.ic_launcher_blue, R.style.AppTheme_Starting_Blue),
    PURPLE(R.string.purple, Color(0xFF6D28D9), Color(0xFFB79DFF), R.mipmap.ic_launcher_purple, R.style.AppTheme_Starting_Purple),
    PINK(R.string.pink, Color(0xFFBE185D), Color(0xFFF57EBB), R.mipmap.ic_launcher_pink, R.style.AppTheme_Starting_Pink),
    RED(R.string.red, Color(0xFFB91C1C), Color(0xFFFF8A8A), R.mipmap.ic_launcher_red, R.style.AppTheme_Starting_Red),
    ORANGE(R.string.orange, Color(0xFFB9410C), Color(0xFFFF9D57), R.mipmap.ic_launcher_orange, R.style.AppTheme_Starting_Orange),
    YELLOW(R.string.yellow, Color(0xFF92600A), Color(0xFFFACC15), R.mipmap.ic_launcher_yellow, R.style.AppTheme_Starting_Yellow),
}

/** How much of the accent's colour is left; the rest is a grey just as light, so that it is as easy to read. */
enum class Strength(@param:StringRes val label: Int, val share: Float) {
    VIVID(R.string.strength_vivid, 1f),
    MUTED(R.string.strength_muted, 0.6f),
    PALE(R.string.strength_pale, 0.3f),
}

enum class Backdrop(@param:StringRes val label: Int, val color: Color) {
    BLACK(R.string.black, Color.Black),
    NAVY(R.string.dark_blue, Color(0xFF080D1D)),
    GREY(R.string.dark_grey, Color(0xFF111214)),
}

enum class Buttons(@param:StringRes val label: Int) {
    NAVY(R.string.dark_blue),
    GREY(R.string.dark_grey),
    ACCENT(R.string.like_accent),
}

enum class Corners(@param:StringRes val label: Int, val dp: Int) {
    ROUND(R.string.corners_round, 26),
    SOFT(R.string.corners_soft, 16),
    SHARP(R.string.corners_sharp, 6),
}

/** [label]: the name of the font, or null for the watch's own. [scale] makes them equally large to the eye. */
enum class Typeface(val label: String?, val scale: Float = 1f) {
    INTER("Inter"),
    SYSTEM(null),
    NUNITO("Nunito", 1.04f),
    LORA("Lora", 1.02f),
    MONO("JetBrains Mono", 0.92f),
}

/** On top of the size set on the watch. */
enum class TextSize(@param:StringRes val label: Int, val scale: Float) {
    SMALL(R.string.size_small, 0.9f),
    NORMAL(R.string.size_normal, 1f),
    LARGE(R.string.size_large, 1.12f),
    LARGEST(R.string.size_largest, 1.25f),
}

enum class Icons(@param:StringRes val label: Int) {
    LINE(R.string.icons_line),
    FILLED(R.string.icons_filled);

    /** [icon] is always the one drawn in lines; the app's own icon has only one form. */
    @DrawableRes
    fun of(@DrawableRes icon: Int): Int = if (this == FILLED) filled[icon] ?: icon else icon
}

private val filled = mapOf(
    R.drawable.ic_add to R.drawable.ic_add_filled,
    R.drawable.ic_bell to R.drawable.ic_bell_filled,
    R.drawable.ic_break to R.drawable.ic_break_filled,
    R.drawable.ic_check to R.drawable.ic_check_filled,
    R.drawable.ic_circle to R.drawable.ic_circle_filled,
    R.drawable.ic_clear to R.drawable.ic_clear_filled,
    R.drawable.ic_comment to R.drawable.ic_comment_filled,
    R.drawable.ic_deadline to R.drawable.ic_deadline_filled,
    R.drawable.ic_delete to R.drawable.ic_delete_filled,
    R.drawable.ic_edit to R.drawable.ic_edit_filled,
    R.drawable.ic_expand to R.drawable.ic_expand_filled,
    R.drawable.ic_filter to R.drawable.ic_filter_filled,
    R.drawable.ic_flag to R.drawable.ic_flag_filled,
    R.drawable.ic_goal to R.drawable.ic_goal_filled,
    R.drawable.ic_habit to R.drawable.ic_habit_filled,
    R.drawable.ic_inbox to R.drawable.ic_inbox_filled,
    R.drawable.ic_key to R.drawable.ic_key_filled,
    R.drawable.ic_keyboard to R.drawable.ic_keyboard_filled,
    R.drawable.ic_label to R.drawable.ic_label_filled,
    R.drawable.ic_lock to R.drawable.ic_lock_filled,
    R.drawable.ic_logout to R.drawable.ic_logout_filled,
    R.drawable.ic_mail to R.drawable.ic_mail_filled,
    R.drawable.ic_menu to R.drawable.ic_menu_filled,
    R.drawable.ic_mic to R.drawable.ic_mic_filled,
    R.drawable.ic_next to R.drawable.ic_next_filled,
    R.drawable.ic_notes to R.drawable.ic_notes_filled,
    R.drawable.ic_palette to R.drawable.ic_palette_filled,
    R.drawable.ic_pause to R.drawable.ic_pause_filled,
    R.drawable.ic_phone to R.drawable.ic_phone_filled,
    R.drawable.ic_play to R.drawable.ic_play_filled,
    R.drawable.ic_project to R.drawable.ic_project_filled,
    R.drawable.ic_remove to R.drawable.ic_remove_filled,
    R.drawable.ic_repeat to R.drawable.ic_repeat_filled,
    R.drawable.ic_server to R.drawable.ic_server_filled,
    R.drawable.ic_stop to R.drawable.ic_stop_filled,
    R.drawable.ic_subtask to R.drawable.ic_subtask_filled,
    R.drawable.ic_sync to R.drawable.ic_sync_filled,
    R.drawable.ic_timer to R.drawable.ic_timer_filled,
    R.drawable.ic_today to R.drawable.ic_today_filled,
    R.drawable.ic_tune to R.drawable.ic_tune_filled,
    R.drawable.ic_undo to R.drawable.ic_undo_filled,
    R.drawable.ic_upcoming to R.drawable.ic_upcoming_filled,
)
