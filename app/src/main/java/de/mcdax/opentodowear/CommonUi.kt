package de.mcdax.opentodowear

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.plus
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnItemScope
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnScope
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonColors
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ListHeaderDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight

/** Room that "Undo" takes at the bottom while it is offered; every [Page] can be scrolled out from under it. */
internal val LocalUndoRoom = compositionLocalOf { 0.dp }

/** Text at the very top starts where the round edge is still narrow. */
@Composable
internal fun topTextPadding() = if (LocalConfiguration.current.isScreenRound) 24.dp else 14.dp

/** A button that only shows its [icon]. */
internal class Action(val label: String, @param:DrawableRes val icon: Int, val onClick: () -> Unit)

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
            text, modifier.fading(transformation).padding(start = 14.dp, end = 14.dp, top = if (first) 2.dp else 12.dp, bottom = 2.dp),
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

    /** Two ways to do the same thing, side by side. */
    fun pair(key: Any, first: Action, second: Action) = entry(key) { modifier, transformation ->
        Row(modifier.fading(transformation), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for (action in listOf(first, second)) {
                Button(onClick = action.onClick, Modifier.weight(1f), colors = ButtonDefaults.filledTonalButtonColors()) {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Icon(painterResource(action.icon), action.label, Modifier.size(ButtonDefaults.LargeIconSize))
                    }
                }
            }
        }
    }

    /** [selected]: for one of several choices, whether it is the current one. [lower]: moves the whole button down. */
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
        onClick: () -> Unit,
    ) = entry(key) { modifier, transformation ->
        Button(
            onClick = onClick,
            modifier = Modifier.offset(y = lower).then(if (selected == null) modifier else modifier.semantics { this.selected = selected }),
            enabled = enabled,
            colors = colors?.invoke() ?: if (selected == true) ButtonDefaults.filledVariantButtonColors() else ButtonDefaults.filledTonalButtonColors(),
            transformation = transformation,
            icon = icon?.let {
                {
                    Icon(
                        painterResource(it), contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize),
                        tint = iconColor ?: androidx.wear.compose.material3.LocalContentColor.current,
                    )
                }
            },
            secondaryLabel = value?.let { { Text(it, maxLines = 2, overflow = TextOverflow.Ellipsis) } },
            label = {
                Text(label, Modifier.weight(1f), maxLines = 3, overflow = TextOverflow.Ellipsis)
                if (selected == true) Icon(painterResource(R.drawable.ic_check), contentDescription = null, Modifier.size(18.dp))
                if (trailing != null) {
                    Text(trailing, Modifier.padding(start = 6.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
            },
        )
    }
}

/** For what deletes or ends something, so that it does not look like the entries around it. */
@Composable
internal fun dangerColors(): ButtonColors = with(MaterialTheme.colorScheme) {
    ButtonDefaults.filledTonalButtonColors(
        containerColor = errorContainer, contentColor = onErrorContainer, secondaryContentColor = onErrorContainer, iconColor = onErrorContainer,
    )
}

@Composable
private fun Headline(text: String, modifier: Modifier, style: TextStyle, align: TextAlign, color: Color = MaterialTheme.colorScheme.onBackground) =
    Text(text, modifier.semantics { heading() }, color = color, style = style, textAlign = align, maxLines = 2, overflow = TextOverflow.Ellipsis)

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
        if (icon != null) Icon(painterResource(icon), contentDescription = label) else Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** A small dot in the colour of a project or label. */
@Composable
internal fun Dot(color: Color, modifier: Modifier = Modifier) {
    Box(modifier.size(8.dp).background(color, CircleShape))
}
