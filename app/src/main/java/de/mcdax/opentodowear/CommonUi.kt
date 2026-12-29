package de.mcdax.opentodowear

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.plus
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnItemScope
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnScope
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonColors
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.CompactButton
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ListHeaderDefaults
import androidx.wear.compose.material3.LocalTextStyle
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import java.text.BreakIterator

/** Room that "Undo" takes at the bottom while it is offered; every [Page] can be scrolled out from under it. */
internal val LocalUndoRoom = compositionLocalOf { 0.dp }

/** So large that second lines and big headings leave no room for what matters. */
@Composable
internal fun largeText() = LocalConfiguration.current.fontScale * LocalLook.current.textSize.scale > 1.15f

/** Text at the very top starts where the round edge is still narrow. */
@Composable
internal fun topTextPadding() = if (LocalConfiguration.current.isScreenRound) 24.dp else 14.dp

/** A button that only shows its [icon]. */
internal class Action(val label: String, @param:DrawableRes val icon: Int, val onClick: () -> Unit)

/** Like the library's compact button: lower than what a finger needs, which its surroundings make up for. */
@Composable
private fun pairHeight() = if (largeText()) 36.dp else 44.dp

/** Adds the entries of a [Page]; every entry shrinks towards the round edge like the system's own lists. */
internal class PageScope(private val scope: TransformingLazyColumnScope, val spec: TransformationSpec) {
    fun entry(key: Any? = null, content: @Composable TransformingLazyColumnItemScope.(Modifier, SurfaceTransformation) -> Unit) {
        scope.item(key = key) {
            // Only counts for the first and last entry: enough room that the round edge does not cut a wide button.
            val room = ButtonDefaults.minimumVerticalListContentPadding
            content(Modifier.fillMaxWidth().minimumVerticalContentPadding(room).transformedHeight(this, spec), SurfaceTransformation(spec))
        }
    }

    /** Narrow and centred, so it may sit higher than other entries. */
    fun title(text: String) = scope.item(key = "title") {
        val modifier = Modifier.fillMaxWidth()
            .minimumVerticalContentPadding(ListHeaderDefaults.minimumTopListContentPadding, 0.dp)
            .transformedHeight(this, spec)
        // Lower than the library's ListHeader, whose height would cost a task on the first display.
        Headline(text, modifier.fading(SurfaceTransformation(spec)).padding(start = topTextPadding(), end = topTextPadding(), bottom = 6.dp), MaterialTheme.typography.titleMedium, TextAlign.Center)
    }

    /** Free text at the top of a screen; like [title], it needs less distance from the edge than a button. */
    fun head(content: @Composable (Modifier) -> Unit) = scope.item(key = "head") {
        content(
            Modifier.fillMaxWidth()
                .minimumVerticalContentPadding(ListHeaderDefaults.minimumTopListContentPadding, 0.dp)
                .transformedHeight(this, spec)
                .fading(SurfaceTransformation(spec)),
        )
    }

    /** [first]: directly below the title, which brings enough distance of its own. */
    fun heading(text: String, key: Any = "heading $text", first: Boolean = false) = entry(key) { modifier, transformation ->
        Headline(
            text, modifier.fading(transformation).padding(start = 14.dp, end = 14.dp, top = if (first) 0.dp else 12.dp, bottom = 2.dp),
            MaterialTheme.typography.labelMedium, plainTextAlign(), MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    /** Explanation or message, centred. [live]: read out by TalkBack when it appears or changes. */
    fun note(text: String, key: Any = "note $text", color: Color? = null, live: Boolean = false) = entry(key) { modifier, transformation ->
        Box(modifier.fading(transformation).padding(horizontal = 14.dp, vertical = 4.dp), contentAlignment = Alignment.Center) {
            Text(
                text,
                if (live) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier,
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.bodySmall,
                color = color ?: MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    /** What can be done with the list below: narrow, so that it does not look like one of its entries. [top]: the first entry of the page, which may sit higher. */
    fun chip(label: String, @DrawableRes icon: Int, top: Boolean = false, onClick: () -> Unit) {
        val content: @Composable (Modifier) -> Unit = { modifier ->
            Box(modifier, contentAlignment = Alignment.Center) {
                CompactButton(
                    onClick = onClick,
                    shape = cardShape(),
                    icon = { Icon(iconPainter(icon), contentDescription = null, Modifier.size(ButtonDefaults.ExtraSmallIconSize)) },
                ) { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
        }
        if (top) head(content) else entry("chip") { modifier, transformation -> content(modifier.fading(transformation)) }
    }

    /** Two ways to do the same thing, side by side; lower than other buttons, for it stands above what the page is about. */
    fun pair(key: Any, first: Action, second: Action) = entry(key) { modifier, transformation ->
        Row(modifier.fading(transformation), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for (action in listOf(first, second)) {
                Button(onClick = action.onClick, Modifier.weight(1f).height(pairHeight()), shape = cardShape(), colors = quietColors()) {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Icon(iconPainter(action.icon), action.label, Modifier.size(ButtonDefaults.LargeIconSize))
                    }
                }
            }
        }
    }

    /** On or off; neutral, since the accent may be a red like that of [dangerColors]. */
    fun switch(label: String, key: Any, checked: Boolean, onChange: (Boolean) -> Unit) = entry(key) { modifier, transformation ->
        SwitchButton(
            checked = checked, onCheckedChange = onChange, modifier = modifier, transformation = transformation,
            colors = switchColors(),
        ) { Text(label) }
    }

    /** A text of any length under a small [header]; can be tapped to change it if [onClick] is given. */
    fun card(header: String, text: String, key: Any, hint: String? = null, clickLabel: String? = null, onClick: (() -> Unit)? = null) = entry(key) { modifier, transformation ->
        Column(
            modifier.fading(transformation).clip(cardShape()).background(MaterialTheme.colorScheme.surfaceContainer)
                .then(if (onClick != null) Modifier.clickable(onClickLabel = clickLabel, onClick = onClick) else Modifier)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            val quiet = MaterialTheme.colorScheme.onSurfaceVariant
            if (onClick != null) EditableText(header, MaterialTheme.typography.labelSmall, color = quiet)
            else Text(header, style = MaterialTheme.typography.labelSmall, color = quiet)
            if (hint != null) Text(hint, style = MaterialTheme.typography.labelSmall, color = quiet)
            Text(text, style = MaterialTheme.typography.bodyMedium)
        }
    }

    /** [selected]: for one of several choices, whether it is the current one. [lower]: moves the whole button down. [font]: of the label, instead of the chosen one. */
    fun button(
        label: String,
        key: Any = label,
        @DrawableRes icon: Int? = null,
        iconColor: Color? = null,
        value: String? = null,
        trailing: String? = null,
        colors: (@Composable () -> ButtonColors)? = null,
        enabled: Boolean = true,
        selected: Boolean? = null,
        lower: Dp = 0.dp,
        font: FontFamily? = null,
        onClick: () -> Unit,
    ) = entry(key) { modifier, transformation ->
        val look = colors?.invoke() ?: if (selected == true) ButtonDefaults.filledVariantButtonColors() else quietColors()
        Button(
            onClick = onClick,
            modifier = Modifier.offset(y = lower).then(if (selected == null) modifier else modifier.semantics { this.selected = selected }),
            enabled = enabled,
            shape = cardShape(),
            colors = look,
            transformation = transformation,
            icon = icon?.let {
                {
                    Icon(
                        iconPainter(it), contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize),
                        tint = iconColor?.seenOn(look.containerColor) ?: androidx.wear.compose.material3.LocalContentColor.current,
                    )
                }
            },
            secondaryLabel = value?.let { { Text(it, maxLines = 4, overflow = TextOverflow.Ellipsis) } },
            label = {
                WholeWords(label, Modifier.weight(1f), LocalTextStyle.current.let { if (font == null) it else it.copy(fontFamily = font) }, maxLines = 3)
                if (selected == true) Icon(iconPainter(R.drawable.ic_check), contentDescription = null, Modifier.size(18.dp))
                if (trailing != null) {
                    Text(trailing, Modifier.padding(start = 6.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
            },
        )
    }
}

/** The size of a label whose words all stay in one piece, as a share of the usual one. [fit]: whether they do in a given size. */
internal fun wholeWordScale(fit: (Float) -> Boolean): Float? = generateSequence(1f) { it - 0.02f }.takeWhile { it >= 0.7f }.firstOrNull(fit)

/** What has to stay on one line in [text]: its words, or single characters in a language that breaks lines between them. */
internal fun wholeWords(text: String): List<String> {
    val breaks = BreakIterator.getLineInstance().apply { setText(text) }
    return generateSequence(breaks.first()) { breaks.next().takeIf { it != BreakIterator.DONE } }
        .zipWithNext { from, to -> text.substring(from, to).trim() }.toList()
}

/** A label or heading that gets smaller rather than break in the middle of a word, on a small watch with a large font. */
@Composable
private fun WholeWords(text: String, modifier: Modifier, style: TextStyle, maxLines: Int) = BoxWithConstraints(modifier, propagateMinConstraints = true) {
    val measurer = rememberTextMeasurer()
    val room = constraints.maxWidth
    val scale = remember(text, style, room, measurer) {
        // Measured at every size: the font size set on the watch does not enlarge all sizes alike.
        wholeWordScale { scale ->
            wholeWords(text).all { measurer.measure(it, style.copy(fontSize = style.fontSize * scale), softWrap = false, maxLines = 1).size.width <= room }
        }
    }
    Text(
        text, maxLines = maxLines, overflow = TextOverflow.Ellipsis,
        style = if (scale == null) style.copy(hyphens = Hyphens.Auto) else style.copy(fontSize = style.fontSize * scale),
    )
}

private const val PENCIL = "pencil"

/** [text] with a small pencil behind its last word: it can be tapped to change it. */
@Composable
internal fun EditableText(text: String, style: TextStyle, modifier: Modifier = Modifier, align: TextAlign? = null, color: Color = Color.Unspecified) = Text(
    buildAnnotatedString {
        append(text)
        append('\u00A0')
        appendInlineContent(PENCIL)
    },
    // Without the pencil, which nobody wants to have read out.
    modifier.clearAndSetSemantics { this.text = AnnotatedString(text) },
    style = style, textAlign = align, color = color,
    inlineContent = mapOf(PENCIL to InlineTextContent(Placeholder(0.8.em, 0.8.em, PlaceholderVerticalAlign.TextCenter)) {
        Icon(iconPainter(R.drawable.ic_edit), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }),
)

/** For what deletes or ends something, so that it does not look like the entries around it. */
@Composable
internal fun dangerColors(): ButtonColors = with(MaterialTheme.colorScheme) {
    ButtonDefaults.filledTonalButtonColors(
        containerColor = errorContainer, contentColor = onErrorContainer, secondaryContentColor = onErrorContainer, iconColor = onErrorContainer,
    )
}

@Composable
private fun Headline(text: String, modifier: Modifier, style: TextStyle, align: TextAlign, color: Color = MaterialTheme.colorScheme.onBackground) =
    WholeWords(text, modifier.semantics(mergeDescendants = true) { heading() }, style.copy(color = color, textAlign = align), maxLines = 2)

/** Text without a surface: centred where the round edge would otherwise cut off its beginning. */
@Composable
internal fun plainTextAlign() = if (LocalConfiguration.current.isScreenRound) TextAlign.Center else TextAlign.Start

/** Text without a surface of its own shrinks and fades at the edge like the buttons around it. */
internal fun Modifier.fading(transformation: SurfaceTransformation) = graphicsLayer {
    with(transformation) {
        applyContainerTransformation()
        applyContentTransformation()
    }
}

/** A scrolling screen: list, scroll indicator, crown, and optionally the main action at the bottom edge. */
@Composable
internal fun Page(
    state: TransformingLazyColumnState = rememberTransformingLazyColumnState(),
    edge: (@Composable BoxScope.() -> Unit)? = null,
    content: PageScope.() -> Unit,
) {
    val spec = rememberTransformationSpec()
    if (edge == null) {
        val room by animateDpAsState(LocalUndoRoom.current, label = "undo")
        ScreenScaffold(scrollState = state) { padding ->
            TransformingLazyColumn(state = state, contentPadding = padding + PaddingValues(bottom = room)) { PageScope(this, spec).content() }
        }
    } else {
        ScreenScaffold(scrollState = state, edgeButton = edge) { padding ->
            TransformingLazyColumn(state = state, contentPadding = padding) { PageScope(this, spec).content() }
        }
    }
}

@Composable
internal fun EdgeAction(label: String, @DrawableRes icon: Int? = null, enabled: Boolean = true, onClick: () -> Unit) {
    EdgeButton(onClick = onClick, buttonSize = EdgeButtonSize.Medium, enabled = enabled) {
        if (icon != null) Icon(iconPainter(icon), contentDescription = label) else Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** A small dot in the colour of a project or label. */
@Composable
internal fun Dot(color: Color, modifier: Modifier = Modifier) {
    Box(modifier.size(8.dp).background(color.seenOn(MaterialTheme.colorScheme.surfaceContainer), CircleShape))
}
