package de.mcdax.opentodowear

import android.content.pm.PackageManager
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class LookTest {
    private fun contrast(a: Color, b: Color): Float {
        val (dark, light) = listOf(a.luminance(), b.luminance()).sorted()
        return (light + 0.05f) / (dark + 0.05f)
    }

    private val looks = Accent.entries.flatMap { a -> Backdrop.entries.flatMap { b -> Buttons.entries.flatMap { c -> Strength.entries.map { Look(a, b, c, strength = it) } } } }

    @Test
    fun `text can be read in every combination of colours`() {
        for (look in looks) with(wristColors(look)) {
            for (surface in listOf(background, surfaceContainerLow, surfaceContainer, surfaceContainerHigh)) {
                assertTrue("$look text", contrast(onSurface, surface) >= 7f)
                assertTrue("$look quiet text", contrast(onSurfaceVariant, surface) >= 4.5f)
                assertTrue("$look accent", contrast(tertiary, surface) >= 4.5f)
            }
            assertTrue("$look main button", contrast(onPrimary, primary) >= 4.5f)
            assertTrue("$look current choice", contrast(onPrimaryContainer, primaryContainer) >= 4.5f)
            assertTrue("$look second button", contrast(onSecondary, secondary) >= 4.5f)
            assertTrue("$look warning", contrast(onErrorContainer, errorContainer) >= 4.5f)
            assertTrue("$look late", contrast(LateColor, surfaceContainer) >= 4.5f)
        }
    }

    @Test
    fun `icons, dots and switches can be seen on every button`() {
        val lists = listOf("#000000", "#383838", "#444444", "#22a06b", "#0000ff").map { listColor(it)!! }
        for (look in looks) with(wristColors(look)) {
            // As it is and as the current one of several choices.
            for (surface in listOf(surfaceContainer, primaryContainer)) {
                for (color in lists + (1..NO_PRIORITY).map(::priorityColor) + InboxColor + UpcomingColor + TodayColor) {
                    assertTrue("$look $color", contrast(color.seenOn(surface), surface) >= 3f)
                }
            }
            assertTrue("$look switch", contrast(tertiary, surfaceContainer) >= 3f)
            assertTrue("$look its knob", contrast(onTertiary, tertiary) >= 3f)
            assertTrue("$look button that waits", contrast(onSurfaceVariant, surfaceContainerLow) >= 4.5f)
        }
        assertEquals("a colour that can be seen stays as it is", TodayColor, TodayColor.seenOn(Color.Black))
        assertEquals("a picture is not tinted", Color.Unspecified, Color.Unspecified.seenOn(Color.Black))
    }

    @Test
    fun `a weaker accent has less colour and stays the same hue`() {
        fun colourful(c: Color) = maxOf(c.red, c.green, c.blue) - minOf(c.red, c.green, c.blue)
        fun strongest(c: Color) = listOf(c.red, c.green, c.blue).let { it.indexOf(it.max()) }
        for (accent in Accent.entries) for (pick in listOf(Look::solid, Look::light)) {
            val (vivid, muted, pale) = Strength.entries.map { pick(Look(accent, strength = it)) }
            assertTrue("$accent", colourful(vivid) * 0.7f > colourful(muted) && colourful(muted) * 0.7f > colourful(pale) && colourful(pale) > 0.05f)
            assertEquals("$accent", strongest(vivid), strongest(pale))
        }
        assertEquals(Accent.BLUE.solid, Look(Accent.BLUE).solid)
    }

    @Test
    fun `buttons stand out from every background`() {
        for (look in looks) with(wristColors(look)) { assertTrue("$look", contrast(surfaceContainer, background) >= 1.08f) }
    }

    @Test
    fun `a look is the same after a restart`() {
        val look = Look(Accent.PINK, Backdrop.NAVY, Buttons.ACCENT, Corners.SHARP, Typeface.MONO, TextSize.LARGE, Icons.FILLED, colouredIcons = true, strength = Strength.PALE)
        assertEquals(look, Look.read(look.stored()::get))
        assertEquals(Look(), Look.read(Look().stored()::get))
    }

    @Test
    fun `a new app is black with round, dark grey buttons and the font of the watch`() {
        val look = Look.read { null }
        assertEquals(listOf(Backdrop.BLACK, Buttons.GREY, Corners.ROUND, Typeface.SYSTEM), listOf(look.backdrop, look.buttons, look.corners, look.typeface))
    }

    @Test
    fun `everybody starts with the new accent whatever an earlier version had`() {
        assertEquals(Accent.GREEN, Look.read(mapOf("accent" to "BLUE")::get).accent)
        assertEquals(Accent.RED, Look.read(mapOf("accent" to "BLUE", "accentColour" to "RED")::get).accent)
    }

    @Test
    fun `an unknown choice is as in a new app`() {
        assertEquals(Look(), Look.read { "NONE_OF_THEM" })
    }

    @Test
    fun `every icon exists in both styles`() {
        val all = R.drawable::class.java.fields.filter { it.name.startsWith("ic_") }
        val lines = all.filterNot { it.name.endsWith("_filled") }
        assertTrue(lines.isNotEmpty())
        for (icon in lines) {
            val id = icon.getInt(null)
            assertEquals(id, Icons.LINE.of(id))
            assertEquals(icon.name, all.first { it.name == icon.name + "_filled" }.getInt(null), Icons.FILLED.of(id))
        }
    }

    @Test
    fun `text grows with the chosen size and digits do not`() {
        val normal = wristType(Look())
        val largest = wristType(Look(textSize = TextSize.LARGEST))
        assertEquals(normal.bodyMedium.fontSize.value * 1.25f, largest.bodyMedium.fontSize.value, 0.01f)
        assertEquals(normal.bodyMedium.lineHeight.value * 1.25f, largest.bodyMedium.lineHeight.value, 0.01f)
        assertEquals(normal.numeralMedium.fontSize, largest.numeralMedium.fontSize)
        assertFalse(wristType(Look(typeface = Typeface.LORA)).bodyMedium.fontFamily == normal.bodyMedium.fontFamily)
    }

    @Test
    fun `the manifest has an entry with its own icon for every colour and only the first choice is on`() {
        val android = "http://schemas.android.com/apk/res/android"
        val manifest = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        val nodes = manifest.getElementsByTagName("activity-alias")
        val entries = (0 until nodes.length).map { nodes.item(it) as Element }.associateBy { it.getAttributeNS(android, "name") }
        assertEquals(Accent.entries.map { ".icon.${it.name}" }.toSet(), entries.keys)
        // The manifest's short names begin with the namespace, which is the name of the app as well.
        assertEquals("de.mcdax.opentodowear.icon.RED", AppIcon.entry(BuildConfig.APPLICATION_ID, Accent.RED))
        for (colour in Accent.entries) {
            val entry = entries.getValue(".icon.${colour.name}")
            assertEquals(colour.name, (colour == Look().appIcon).toString(), entry.getAttributeNS(android, "enabled"))
            val icon = R.mipmap::class.java.getField(entry.getAttributeNS(android, "roundIcon").substringAfter('/')).getInt(null)
            assertEquals(colour.name, colour.appIcon, icon)
        }
        assertEquals(Accent.entries.size, Accent.entries.map { it.appIcon }.toSet().size)
        assertEquals(Accent.entries.size, Accent.entries.map { it.splash }.toSet().size)
    }

    @Test
    fun `exactly one entry is on for every chosen icon`() {
        for (chosen in Accent.entries) {
            val on = Accent.entries.filter { colour ->
                when (AppIcon.state(colour, chosen)) {
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED -> false
                    else -> colour == Look().appIcon
                }
            }
            assertEquals(listOf(chosen), on)
        }
    }

    @Test
    fun `a label gets only as small as its longest word needs`() {
        fun scale(width: Int, room: Int) = wholeWordScale { width * it <= room }
        assertEquals("it fits as it is", 1f, scale(100, room = 100))
        val smaller = scale(110, room = 100)!!
        assertTrue("in one piece", 110 * smaller <= 100)
        assertTrue("and no smaller than that", 110 * (smaller + 0.03f) > 100)
        assertNull("too small to read: the word is hyphenated instead", scale(200, room = 100))
    }

    @Test
    fun `the list shows through the darkening behind undo`() {
        for (backdrop in Backdrop.entries) {
            val back = wristColors(Look(backdrop = backdrop)).background
            val veil = undoVeil(back)
            assertEquals("$backdrop: no edge at the top", 0f, veil.first().alpha, 0f)
            assertEquals("$backdrop: darker, but not covered", 0.6f, veil.last().alpha, 0.01f)
            assertEquals("$backdrop: in the colour of the background", back, veil.last().copy(alpha = 1f))
        }
    }

    @Test
    fun `only what a line cannot break counts as a whole word`() {
        assertEquals(listOf("Times", "and", "reminders"), wholeWords("Times and reminders"))
        assertEquals("between any two characters", listOf("時", "間"), wholeWords("時間"))
    }
}
