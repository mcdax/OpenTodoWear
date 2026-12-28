package de.mcdax.opentodowear

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.material3.Dialog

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
        else pair("input", Action("$comment: $speak", R.drawable.ic_mic) { s(add) }, Action("$comment: $type", R.drawable.ic_keyboard) { write() })
        when {
            comments.isEmpty() -> note(if (known) none else if (failed) offline else loading, "state", live = true)
            !known && failed -> note(offline, "state", live = true)
        }
        for (c in comments) {
            val own = c.authorId == data.userId && c.body != UNREADABLE
            val author = if (c.authorId == data.userId) you else data.members[c.authorId]?.takeIf { it.isNotBlank() } ?: someone
            card(
                "$author · ${texts.moment(c.createdAt, clock)}", plainText(c.body), c.id,
                hint = listOfNotNull(reply.takeIf { c.parentId != null }, edited.takeIf { c.editedAt != null }).joinToString(" · ").ifEmpty { null },
                clickLabel = change, onClick = if (own) { { chosen = c.id; writing = Writing.CHOICE } } else null,
            )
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
