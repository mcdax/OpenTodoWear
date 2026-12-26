package de.mcdax.wristlist

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

/** Why the last sync did not get through. */
enum class Problem { OFFLINE, SERVER, SIGNED_OUT }

/** A change the server refused for good; the user should know that it is gone. */
data class Refused(val id: String, val title: String)

/** A task just ticked off, while it can still be taken back. */
data class Undo(val opIds: List<String>, val title: String, val taskId: String)

data class AppState(
    /** What the user sees: the server's last answer with the watch's own changes on top. */
    val data: Snapshot = Snapshot(),
    /** False until the files are read. */
    val loaded: Boolean = false,
    val syncing: Boolean = false,
    val problem: Problem? = null,
    /** Changes that still have to be sent. */
    val pending: Int = 0,
    val undo: Undo? = null,
    /** The task "Undo" just brought back, until a list has scrolled to it. */
    val restored: String? = null,
    val refused: Refused? = null,
)

/** How long "Undo" is offered; the change is only sent afterwards. */
internal const val UNDO_MS = 7_000L

/** Lists that rarely change (projects, labels, filters, preferences) are loaded at most this often. */
private const val FULL_LOAD_MS = 5 * 60_000L

/** At most this many pages of the change log per sync; the rest follows with the next one. */
private const val MAX_CHANGE_PAGES = 20

/** Filters among the favourites that are kept up to date for their number in the menu. */
private const val MAX_VIEWS = 8

/**
 * All data of the app. Every change is applied to the local state and written to the queue at once, so the app is
 * equally fast on- and offline; [sync] sends the queue and then loads the current state.
 *
 * Two locks: [stateLock] guards [base] and [ops] and is only held briefly, never during a request; [syncLock] lets
 * one sync run at a time.
 */
class Repository(
    private val store: Store,
    private val backend: Backend,
    private val device: String,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val locale: () -> Locale = Locale::getDefault,
    /** After every change of the data: tiles and complications show it too. */
    private val onChanged: () -> Unit = {},
    /** Where files are read and written. */
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val stateLock = Mutex()
    private val syncLock = Mutex()
    private var base = Snapshot()
    private var ops: List<Op> = emptyList()
    @Volatile private var sending: String? = null
    private var fullLoadAt = 0L
    private var later: Job? = null
    private var undoTimer: Job? = null

    private val mutable = MutableStateFlow(AppState())
    val state: StateFlow<AppState> = mutable

    fun now(): Clock = clockAt(FixedTime.on(clock(), zone()), zone(), base.prefs.dayStart)

    /** Reads the files; everything else waits for it. */
    suspend fun load() = stateLock.withLock {
        if (mutable.value.loaded) return@withLock
        withContext(io) {
            base = store.snapshot() ?: Snapshot()
            ops = store.queue()
        }
        mutable.update { it.copy(loaded = true) }
        publish()
    }

    private fun publish() {
        val data = overlay(base, ops)
        mutable.update { it.copy(data = data, pending = ops.size) }
        onChanged()
    }

    /** Changes [ops] (and [base]) and writes them down before anybody sees the result. */
    private suspend fun change(saveBase: Boolean = false, block: () -> Unit) = withContext(NonCancellable) {
        stateLock.withLock {
            val before = ops
            block()
            withContext(io) {
                // The base first: a crash in between then repeats a change (the server recognises it) instead of losing it.
                if (saveBase) store.save(base)
                if (ops !== before) store.saveQueue(ops)
            }
            publish()
        }
    }

    // --- What the user does ---

    /** Adds a task whose fields are known; [newLabels]: names of labels that are created with it. */
    suspend fun add(task: Task, newLabels: List<String> = emptyList()) {
        load()
        val temp = "new-${UUID.randomUUID()}"
        val op = Op.Create(UUID.randomUUID().toString(), temp, task.copy(id = temp, position = clock().toDouble(), createdAt = clock()), newLabels)
        change { ops = ops + op }
        syncSoon()
    }

    /** Adds a task from a line that only the server can read; used while it cannot be reached. */
    suspend fun addLine(line: String, defaults: Task) {
        load()
        val temp = "new-${UUID.randomUUID()}"
        val (today, now) = lineTime()
        val op = Op.AddLine(
            UUID.randomUUID().toString(), temp, line, today, now,
            defaults.copy(id = temp, title = line, position = clock().toDouble(), createdAt = clock()),
        )
        change { ops = ops + op }
        syncSoon()
    }

    /** Reads a line with the server; IOException while it cannot be reached. */
    suspend fun parse(line: String): Parsed {
        val (today, now) = lineTime()
        return backend.parse(line, today, now)
    }

    private fun lineTime(): Pair<String, String> {
        val c = now()
        return c.today.toString() to c.now.toLocalTime().format(DateTimeFormatter.ofPattern("HH:mm"))
    }

    suspend fun edit(taskId: String, fields: Set<Field>, change: (Task) -> Task) {
        load()
        change {
            val task = overlay(base, ops).tasks.firstOrNull { it.id == taskId } ?: return@change
            val changed = change(task)
            val waiting = ops.firstOrNull { it is Op.Create && it.tempId == taskId && it.opId != sending } as? Op.Create
            ops = if (waiting != null) {
                // Not sent yet: simply a different new task.
                ops.map { if (it === waiting) waiting.copy(task = waiting.task.with(fields, changed)) else it }
            } else {
                ops + Op.Patch(UUID.randomUUID().toString(), taskId, fields, changed)
            }
        }
        syncSoon()
    }

    /** Moves a repeating task on to its next date. */
    suspend fun skip(taskId: String) {
        load()
        change {
            val task = overlay(base, ops).tasks.firstOrNull { it.id == taskId } ?: return@change
            val date = task.due?.date?.takeIf { task.recurrence != null } ?: return@change
            ops = ops + Op.Skip(UUID.randomUUID().toString(), taskId, date)
        }
        syncSoon()
    }

    /**
     * Ticks a task off, with its open sub-tasks unless the account wants to keep those. A repeating task only
     * finishes its current date; its sub-tasks stay for the next one.
     */
    suspend fun complete(taskId: String) {
        load()
        val now = clock()
        var undo: Undo? = null
        change {
            val tasks = overlay(base, ops).tasks
            val task = tasks.firstOrNull { it.id == taskId } ?: return@change
            val below = if (task.recurrence != null || base.keepOpenSubtasks) emptyList() else descendants(tasks, taskId)
            // Sub-tasks first: if something fails in between, the parent is still there and shows what is left.
            val new = (below.reversed() + task).map { t ->
                Op.Complete(UUID.randomUUID().toString(), t.id, t.due?.date?.takeIf { t.recurrence != null }, now, now + UNDO_MS)
            }
            ops = ops + new
            undo = Undo(new.map { it.opId }, task.title, taskId)
        }
        val offered = undo ?: return
        mutable.update { it.copy(undo = offered) }
        undoTimer?.cancel()
        undoTimer = scope.launch {
            delay(UNDO_MS)
            mutable.update { if (it.undo == offered) it.copy(undo = null) else it }
        }
        syncSoon(UNDO_MS + 200)
    }

    /** Takes back what [AppState.undo] offers, unless it is already on its way. */
    suspend fun undo() {
        val undo = mutable.value.undo ?: return
        var restored: String? = null
        change {
            if (sending !in undo.opIds && ops.any { it.opId in undo.opIds }) {
                ops = ops.filterNot { it.opId in undo.opIds }
                restored = undo.taskId
            }
        }
        mutable.update { it.copy(undo = it.undo.takeIf { now -> now != undo }, restored = restored) }
    }

    fun seenRestored() = mutable.update { it.copy(restored = null) }

    /** Runs [block] even if the screen that asked for it is gone. */
    fun launch(block: suspend () -> Unit) {
        scope.launch { block() }
    }

    fun seenRefused() = mutable.update { it.copy(refused = null) }

    /** Syncs in the background after [wait] ms; a later call replaces an earlier one that has not started. */
    fun syncSoon(wait: Long = 0) {
        later?.cancel()
        later = scope.launch {
            delay(wait)
            // From here on not to be stopped by the next call: it waits for the lock and sends what is new.
            scope.launch { sync() }
        }
    }

    // --- Sync ---

    /** Sends the queue, then loads. [full]: also everything that rarely changes. True if all of it worked. */
    suspend fun sync(full: Boolean = false): Boolean {
        load()
        if (BuildConfig.DEBUG && SyncOff.on) return true
        return syncLock.withLock {
            mutable.update { it.copy(syncing = true) }
            var problem: Problem? = null
            try {
                push()
                pull(full || base.syncedAt == 0L || clock() - fullLoadAt >= FULL_LOAD_MS)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problem = problemOf(e)
                log("Sync failed: $problem", e)
            } finally {
                mutable.update { it.copy(syncing = false, problem = problem) }
            }
            // Ticked off a moment ago: not sent yet so that "Undo" still works.
            val waiting = ops.filter { it.notBefore > clock() }.minOfOrNull { it.notBefore }
            if (problem == null && waiting != null) syncSoon(waiting - clock() + 200)
            problem == null
        }
    }

    private suspend fun push() {
        val tried = HashSet<String>()
        while (true) {
            var op: Op? = null
            stateLock.withLock {
                op = ops.firstOrNull { it.notBefore <= clock() && it.opId !in tried }
                sending = op?.opId
            }
            val next = op ?: return
            try {
                send(next)
            } catch (e: ApiError) {
                if (e.signedOut || e.temporary) throw e
                log("Refused: ${next::class.simpleName} ${e.code}", e)
                refuse(next)
            } finally {
                sending = null
            }
            tried += next.opId
        }
    }

    private suspend fun send(op: Op) {
        when (op) {
            is Op.Create -> create(op, op.tempId, op.task, op.newLabels)
            is Op.AddLine -> {
                val draft = draft(op.line, backend.parse(op.line, op.today, op.now), op.task)
                create(op, op.tempId, draft.task, draft.newLabels)
            }
            is Op.Skip -> {
                try {
                    backend.skipOccurrence(op.taskId, op.date)
                } catch (e: ApiError) {
                    // Already moved on: an answer got lost, or it was done elsewhere.
                    if (e.code != "not_an_occurrence") throw e
                }
                sent(op)
            }
            is Op.Patch -> {
                backend.patch(op.taskId, op.fields, op.task)
                sent(op)
            }
            is Op.Complete -> {
                if (op.date == null) backend.complete(op.taskId, op.at) else completeDate(op, op.date)
                sent(op)
            }
        }
    }

    private suspend fun completeDate(op: Op.Complete, date: String) {
        try {
            backend.completeOccurrence(op.taskId, date, op.at)
        } catch (e: ApiError) {
            if (e.code != "not_an_occurrence") throw e
            // Already done (an answer got lost), or a rule that counts from completion, which has no dates of its own.
            val task = backend.task(op.taskId)
            if (task.completedAt == null && task.deletedAt == null && task.due?.date == date) backend.complete(op.taskId, op.at)
        }
    }

    private suspend fun create(op: Op, temp: String, task: Task, newLabels: List<String>) {
        val labels = newLabels.map { name -> labelId(name) }
        val created = backend.create(task.copy(labels = (task.labels + labels).distinct()), op.opId)
        change(saveBase = true) {
            base = base.copy(tasks = base.tasks.filterNot { it.id == created.id } + created)
            ops = replaceId(ops.filterNot { it.opId == op.opId }, temp, created.id)
            moved = moved + (temp to created.id)
        }
    }

    private suspend fun labelId(name: String): String {
        base.labels.firstOrNull { it.name.equals(name, ignoreCase = true) }?.let { return it.id }
        val id = backend.createLabel(name)
        change(saveBase = true) { base = base.copy(labels = base.labels + Label(id, name)) }
        return id
    }

    /** Temporary ids and what became of them, for a screen that still shows a task under its old one. */
    @Volatile private var moved: Map<String, String> = emptyMap()
    fun currentId(id: String): String = moved[id] ?: id

    private suspend fun sent(op: Op) = change(saveBase = true) {
        base = overlay(base, listOf(op))
        ops = ops.filterNot { it.opId == op.opId }
    }

    /** Drops a change the server will never accept, with everything that builds on it. */
    private suspend fun refuse(op: Op) {
        val title = when (op) {
            is Op.Create -> op.task.title
            is Op.AddLine -> op.line
            is Op.Patch -> op.task.title
            is Op.Complete -> titleOf(op.taskId)
            is Op.Skip -> titleOf(op.taskId)
        }
        change { ops = without(ops, op) }
        mutable.update { it.copy(refused = Refused(op.opId, title)) }
    }

    private fun titleOf(taskId: String) = base.tasks.firstOrNull { it.id == taskId }?.title.orEmpty()

    private suspend fun pull(full: Boolean) {
        val at = clock()
        val c = now()
        // Enough for this week whatever day it starts on, plus a day for the account's day start.
        val since = c.today.minusDays(8).toString()
        val (tasks, done, rest) = coroutineScope {
            val tasks = async { backend.openTasks() }
            val done = async { backend.doneSince(since, c.zone.id) }
            val rest = async { if (full) loadRest() else null }
            Triple(tasks.await(), done.await(), rest.await())
        }
        change(saveBase = true) {
            base = (rest?.invoke(base) ?: base).copy(
                tasks = tasks.filter { it.completedAt == null && it.deletedAt == null },
                done = done,
                syncedAt = at,
            )
        }
        if (full) {
            pullPrefs()
            fullLoadAt = at
        }
        refreshViews()
    }

    /** What rarely changes, as a change to the snapshot. */
    private suspend fun loadRest(): (Snapshot) -> Snapshot = coroutineScope {
        val me = async { backend.me() }
        val projects = async { backend.projects() }
        val sections = async { backend.sections() }
        val labels = async { backend.labels() }
        val views = async { backend.views() }
        val user = me.await()
        val lists = Snapshot(projects = projects.await(), sections = sections.await(), labels = labels.await(), views = views.await());
        { old ->
            old.copy(
                projects = lists.projects,
                sections = lists.sections,
                labels = lists.labels,
                views = lists.views,
                userId = user.id,
                userName = user.name,
                keepOpenSubtasks = user.keepOpenSubtasks,
                encrypted = user.encrypted,
            )
        }
    }

    /** Favourites, day start and week start exist only in the account's change log; read on from where we were. */
    private suspend fun pullPrefs() {
        repeat(MAX_CHANGE_PAGES) {
            val page = backend.changes(device, base.cursor)
            if (base.generation.isNotEmpty() && page.generation != base.generation && base.cursor != 0L) {
                // The server was restored from a backup and counts from the start again.
                change(saveBase = true) { base = base.copy(cursor = 0, generation = page.generation, prefs = AccountPrefs()) }
                return@repeat
            }
            change(saveBase = true) {
                base = base.copy(
                    cursor = page.cursor,
                    generation = page.generation,
                    prefs = base.prefs.copy(
                        favourites = page.prefs["favourites"] ?: base.prefs.favourites,
                        dayStart = page.prefs["day_start"] ?: base.prefs.dayStart,
                        weekStart = page.prefs["week_start"] ?: base.prefs.weekStart,
                    ),
                )
            }
            if (!page.hasMore) return
        }
    }

    private suspend fun refreshViews() {
        val wanted = favourites(base).filter { it.kind == ListKind.VIEW }.map { it.id }.take(MAX_VIEWS)
        val open = openView?.let(::listOf).orEmpty()
        val results = (open + wanted).distinct().mapNotNull { id -> viewResult(id)?.let { id to it } }
        val known = base.views.mapTo(HashSet()) { it.id }
        if (results.isEmpty() && base.viewTasks.keys.all { it in known }) return
        change(saveBase = true) { base = base.copy(viewTasks = (base.viewTasks + results).filterKeys { it in known }) }
    }

    /** Null if the server cannot evaluate this one (e.g. a broken filter); the others still count. */
    private suspend fun viewResult(id: String): List<String>? = try {
        backend.viewTasks(id).map { it.id }
    } catch (e: ApiError) {
        if (e.signedOut || e.temporary) throw e
        log("Filter $id: ${e.code}", e)
        null
    }

    /** The filter on screen; its result is loaded with every sync. */
    @Volatile var openView: String? = null

    fun progress(): Progress = progress(mutable.value.data, now(), locale())
}

internal fun problemOf(e: Throwable): Problem = when {
    e is ApiError && e.signedOut -> Problem.SIGNED_OUT
    // A captive portal or a proxy answers instead of the server: as good as offline.
    e is IOException || e is NotOpenTodo -> Problem.OFFLINE
    else -> Problem.SERVER
}

/** A task about to be added, with the names of labels that do not exist yet. */
@kotlinx.serialization.Serializable
data class Draft(val task: Task, val newLabels: List<String> = emptyList())

/** A new task from what the server read in [line]; [defaults] are the fields the list it was added to asks for. */
internal fun draft(line: String, parsed: Parsed, defaults: Task): Draft {
    val f = parsed.fields
    val otherProject = f.projectId != null && f.projectId != defaults.projectId
    val task = defaults.copy(
        title = parsed.title.ifBlank { line },
        due = f.due ?: defaults.due,
        recurrence = f.recurrence ?: defaults.recurrence,
        priority = f.priority ?: defaults.priority,
        projectId = f.projectId ?: defaults.projectId,
        sectionId = defaults.sectionId.takeUnless { otherProject },
        labels = (defaults.labels + f.labels.mapNotNull { it.id }).distinct(),
    )
    return Draft(task, f.labels.filter { it.id == null }.map { it.name }.distinct())
}

/** Fields a new task takes over from the list it is added to. */
internal fun defaultsFor(ref: ListRef, today: java.time.LocalDate): Task = Task(id = "").let {
    when (ref.kind) {
        ListKind.TODAY -> it.copy(due = Due(today.toString()))
        ListKind.PROJECT -> it.copy(projectId = ref.id)
        ListKind.LABEL -> it.copy(labels = listOf(ref.id))
        else -> it
    }
}

internal fun log(text: String, e: Throwable? = null) {
    // Not available in unit tests.
    runCatching { android.util.Log.w(LOG, text, e) }
}
