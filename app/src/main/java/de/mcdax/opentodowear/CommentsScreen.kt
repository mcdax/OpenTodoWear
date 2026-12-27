package de.mcdax.opentodowear

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.material3.Dialog
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text

/** What is open above the comments. */
private enum class Writing { NEW, CHOICE, EDIT, DELETE }

/** The comments of a task, the latest first: read them, say or type one, change and delete one's own. */
@Composable
internal fun CommentsScreen(repo: Repository, state: AppState, id: String, list: TransformingLazyColumnState, onGone: () -> Unit) {
    val texts = rememberTexts()
    val clock = rememberClock(repo, state)
    val data = state.data
    val taskId = repo.currentId(id)
    val found = data.tasks.any { it.id == taskId }
    if (state.loaded && !found) LaunchedEffect(Unit) { onGone() }
    val comments = remember(data.comments, taskId) { data.comments.filter { it.taskId == taskId }.sortedByDescending { it.createdAt } }

    var failed by remember { mutableStateOf(false) }
    DisposableEffect(taskId) {
        repo.openComments = taskId
        onDispose { if (repo.openComments == taskId) repo.openComments = null }
    }
    LaunchedEffect(taskId) { failed = !repo.loadComments(taskId) }

    var writing by rememberSaveable { mutableStateOf<Writing?>(null) }
    var text by rememberSaveable { mutableStateOf("") }
    var chosen by rememberSaveable { mutableStateOf("") }

    val title = stringResource(R.string.comments)
    val add = stringResource(R.string.add_comment)
    val speak = stringResource(R.string.speak)
    val type = stringResource(R.string.type)
    val none = stringResource(R.string.no_comments)
    val loading = stringResource(R.string.loading)
    val offline = stringResource(R.string.comments_offline)
    val you = stringResource(R.string.you)
    val someone = stringResource(R.string.someone)
    val edited = stringResource(R.string.edited)
    val reply = stringResource(R.string.reply)
    val edit = stringResource(R.string.edit)
    val delete = stringResource(R.string.delete)
    val comment = stringResource(R.string.comment)
    val change = stringResource(R.string.edit_or_delete)

    // What was understood is shown before it is sent, as for a new task.
    val input = rememberTextInput { text = it; writing = Writing.NEW }
    fun write() {
        text = ""
        writing = Writing.NEW
    }

    // A task that waits to be sent cannot have comments of others.
    val known = taskId in data.commentsOf || taskId.startsWith("new-")
    Page(list) {
        title(title)
        val s = input.speak
        if (s == null) button(add, icon = R.drawable.ic_keyboard) { write() }
        else pair("input", Action(speak, R.drawable.ic_mic) { s(add) }, Action(type, R.drawable.ic_keyboard) { write() })
        when {
            comments.isEmpty() -> note(if (known) none else if (failed) offline else loading, "state", live = true)
            !known && failed -> note(offline, "state", live = true)
        }
        for (c in comments) entry(c.id) { modifier, transformation ->
            val own = c.authorId == data.userId && c.body != UNREADABLE
            val shape = RoundedCornerShape(26.dp)
            Column(
                modifier.fading(transformation).clip(shape).background(MaterialTheme.colorScheme.surfaceContainer)
                    .then(if (own) Modifier.clickable(onClickLabel = change) { chosen = c.id; writing = Writing.CHOICE } else Modifier)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                val author = if (c.authorId == data.userId) you else data.members[c.authorId]?.takeIf { it.isNotBlank() } ?: someone
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        listOfNotNull(author, texts.moment(c.createdAt, clock), reply.takeIf { c.parentId != null }, edited.takeIf { c.editedAt != null }).joinToString(" · "),
                        Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    // Shows which ones can be tapped.
                    if (own) Icon(painterResource(R.drawable.ic_edit), contentDescription = null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(plainText(c.body), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }

    TextDialog(writing == Writing.NEW, { writing = null }, add, text, required = true) { t -> repo.launch { repo.postComment(taskId, t) } }
    Dialog(visible = writing == Writing.CHOICE || writing == Writing.DELETE, onDismissRequest = { writing = null }) {
        Page {
            title(comment)
            button(edit, icon = R.drawable.ic_edit) {
                text = comments.firstOrNull { it.id == chosen }?.body.orEmpty()
                writing = Writing.EDIT.takeIf { text.isNotEmpty() }
            }
            button(delete, icon = R.drawable.ic_delete, colors = { dangerColors() }) { writing = Writing.DELETE }
        }
    }
    DeleteDialog(
        writing == Writing.DELETE, { writing = Writing.CHOICE }, stringResource(R.string.delete_comment),
        plainText(comments.firstOrNull { it.id == chosen }?.body.orEmpty()),
    ) {
        repo.launch { repo.deleteComment(chosen) }
        writing = null
    }
    TextDialog(writing == Writing.EDIT, { writing = null }, stringResource(R.string.edit_comment), text, required = true) { t ->
        if (t != text) repo.launch { repo.editComment(chosen, t) }
    }
}
