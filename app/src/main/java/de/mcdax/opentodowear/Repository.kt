package de.mcdax.opentodowear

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
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Why the last sync did not get through. */
enum class Problem { OFFLINE, SERVER, SIGNED_OUT }

/** A task just ticked off or [deleted], while it can still be taken back. */
data class Undo(val opIds: List<String>, val title: String, val taskId: String, val deleted: Boolean = false)

internal enum class SyncStatus { SYNCING, SIGNED_OUT, LOCKED, PENDING, OFFLINE, SERVER, LOADING, CURRENT }

internal fun syncStatus(state: AppState): SyncStatus = when {
    state.problem == Problem.SIGNED_OUT -> SyncStatus.SIGNED_OUT
    state.halted -> SyncStatus.LOCKED
    state.syncing -> SyncStatus.SYNCING
    state.pending > 0 -> SyncStatus.PENDING
    state.problem == Problem.OFFLINE -> SyncStatus.OFFLINE
    state.problem == Problem.SERVER -> SyncStatus.SERVER
    state.data.syncedAt == 0L -> SyncStatus.LOADING
    else -> SyncStatus.CURRENT
}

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
    /** A change of the last moments could not be written to the watch's storage and was dropped. */
    val notSaved: Boolean = false,
    /** Changes from before the last start cannot be read and are therefore not sent. */
    val unreadable: Boolean = false,
    /** The watch has the key of an encrypted account. */
    val hasKey: Boolean = false,
    /**
     * The server says that the account is no longer encrypted. It could also claim that to get at the texts, so
     * nothing is loaded or sent until the user agrees, see [Repository.goOnUnencrypted].
     */
    val encryptionOff: Boolean = false,
) {
    /** An encrypted account whose passphrase the watch needs first. */
    val locked: Boolean get() = data.encrypted && !hasKey

    /** Changes wait, and another try may get them to the server without the user's help. */
    val canSendLater: Boolean get() = pending > 0 && problem != Problem.SIGNED_OUT && !halted

    /** Syncing leads nowhere before the user has done something. */
    val halted: Boolean get() = locked || encryptionOff

    /** A change the server refused for good; the user should know that it is gone. */
    val refused: Refused? get() = data.refused.firstOrNull()
}

/** How long "Undo" is offered; the change is only sent afterwards. */
internal const val UNDO_MS = 7_000L

/** How long a habit waits for a second tap before it is sent. */
private const val HABIT_MS = 2_000L

/** How many provisional ids are remembered beyond a restart; only a screen that is restored then needs them. */
private const val MAX_MOVED = 500

/** Of how many tasks the comments are kept to be read offline. */
private const val MAX_COMMENTED = 20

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
    /** Something new has to be sent, even if the app is closed now. */
    private val onWaiting: () -> Unit = {},
    /** How long "Undo" is offered; some people need more time and tell the system so. */
    private val undoMs: () -> Long = { UNDO_MS },
    /** Where files are read and written. */
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val keys: KeyStorage = NoKeys,
) {
    /** Of an encrypted account that is unlocked. */
    @Volatile private var key: AccountKey? = null
    @Volatile private var opened: SealedBackend? = null

    /** What all content goes through. */
    private val content: Backend get() = opened ?: backend

    private val stateLock = Mutex()
    private val syncLock = Mutex()
    private var base = Snapshot()
    private var ops: List<Op> = emptyList()
    @Volatile private var sending: String? = null
    /** Refused for now by the last sync, and what builds on it: tried again with the next one. */
    @Volatile private var heldIds: Set<String> = emptySet()
    /** Just ticked off, but still shown in its list until the tick has been seen. */
    private var lingering: Set<String> = emptySet()
    private var fullLoadAt = 0L
    private var later: Job? = null
    private var undoTimer: Job? = null

    /** Every provisional id since the start, for screens that are still open. */
    private val moved = ConcurrentHashMap<String, String>()

    private val mutable = MutableStateFlow(AppState())
    val state: StateFlow<AppState> = mutable

    fun now(): Clock = clockAt(FixedTime.on(clock(), zone()), zone(), base.prefs.dayStart)

    /** The moment itself, unlike the local time in [now] also in the hour that a clock change repeats. */
    fun instant(): ZonedDateTime = Instant.ofEpochMilli(FixedTime.on(clock(), zone())).atZone(zone())

    /** Reads the files; everything else waits for it. */
    suspend fun load() = stateLock.withLock {
        if (mutable.value.loaded) return@withLock
        var unreadable = false
        withContext(io) {
            base = store.snapshot() ?: Snapshot()
            ops = try {
                store.queue()
            } catch (e: IOException) {
                log("Queue not read", e)
                unreadable = true
                emptyList()
            }
            use(keys.loadKey())
        }
        // Together with the data: whether the account is locked has to be known as soon as it counts as loaded.
        mutable.update { it.copy(data = overlay(base, ops, zone()), loaded = true, unreadable = unreadable) }
        publish()
    }

    private fun use(new: AccountKey?) {
        key = new
        opened = new?.let { SealedBackend(backend, Vault(it.bytes), it.mark, device, { base }, ::serverNow, locale) }
        mutable.update { it.copy(hasKey = new != null) }
    }

    private fun publish() {
        val data = overlay(base, ops.filterNot { it.opId in lingering }, zone())
        mutable.update { it.copy(data = data, pending = ops.size) }
        onChanged()
    }

    /**
     * Changes [ops] (and [base]) and writes them down before anybody sees the result. If they cannot be written,
     * nothing has changed and the caller gets the exception. [opsFirst]: [base] says that something has been done which
     * only [ops] will do; after a crash in between it is done again.
     */
    private suspend fun change(saveBase: Boolean = false, opsFirst: Boolean = false, block: () -> Unit) = withContext(NonCancellable) {
        val more = stateLock.withLock {
            val oldOps = ops
            val oldBase = base
            try {
                block()
                withContext(io) {
                    val saveOps = { if (ops !== oldOps) store.saveQueue(ops) }
                    if (opsFirst) saveOps()
                    // Else the base first: a crash in between then repeats a change (the server recognises it) instead of losing it.
                    if (saveBase) store.save(base)
                    if (!opsFirst) saveOps()
                }
            } catch (e: Exception) {
                ops = oldOps
                base = oldBase
                throw e
            }
            publish()
            ops.size > oldOps.size
        }
        if (more) onWaiting()
    }

    // --- What the user does ---

    /**
     * Adds a task whose fields are known; [newLabels]: names of labels that are created with it, [reminders]: instead
     * of the one the account gives every task with a date; [exactly]: none means none.
     */
    suspend fun add(task: Task, newLabels: List<String> = emptyList(), reminders: List<Reminder> = emptyList(), exactly: Boolean = false) {
        load()
        val temp = "new-${UUID.randomUUID()}"
        val new = task.copy(id = temp, position = clock().toDouble(), createdAt = clock())
        change {
            ops = ops + Op.Create(UUID.randomUUID().toString(), temp, new.copy(parentId = new.parentId?.let(::currentId)), newLabels)
            remind(new, reminders, exactly)
        }
        syncSoon()
    }

    /** The first reminders of the new [task]: those that were [said] with it, else the account's own; only within [change]. */
    private fun remind(task: Task, said: List<Reminder>, exactly: Boolean = false) {
        val data = overlay(base, ops, zone())
        // Its date may have been changed since.
        val now = data.tasks.firstOrNull { it.id == task.id } ?: task
        val new = said.ifEmpty {
            if (exactly || data.reminders.any { it.taskId == now.id && it.kind == RELATIVE }) emptyList() else listOfNotNull(data.prefs.defaultReminder(now.due))
        }.filter { it.dueAt(now, zone()) != null }
        if (new.isNotEmpty()) stamp { for (reminder in new) addReminder(now, reminder, zone()) }
    }

    /** Adds a task from a line that was not read yet, because the server does that and cannot be reached. */
    suspend fun addLine(line: String, defaults: Task) {
        load()
        val temp = "new-${UUID.randomUUID()}"
        val (today, now) = lineTime()
        val op = Op.AddLine(
            UUID.randomUUID().toString(), temp, line, today, now,
            defaults.copy(id = temp, title = line, position = clock().toDouble(), createdAt = clock()), zone().id,
        )
        change { ops = ops + op.copy(task = op.task.copy(parentId = op.task.parentId?.let(::currentId))) }
        syncSoon()
    }

    /** Reads a line; IOException if that needs the server and it cannot be reached. */
    suspend fun parse(line: String): Parsed {
        // Without the key only the server could read the line, and that of an encrypted account must not see it.
        if (mutable.value.halted || key == null && backend.me().encrypted) throw IOException("locked")
        val (today, now) = lineTime()
        return content.parse(line, today, now)
    }

    private fun lineTime(): Pair<String, String> {
        val c = now()
        return c.today.toString() to c.now.toLocalTime().format(DateTimeFormatter.ofPattern("HH:mm"))
    }

    suspend fun edit(taskId: String, fields: Set<Field>, change: (Task) -> Task) {
        load()
        change {
            val id = currentId(taskId)
            val task = overlay(base, ops, zone()).tasks.firstOrNull { it.id == id } ?: return@change
            patch(id, fields, change(task))
        }
        syncSoon()
    }

    /**
     * Sets a description to [text]. It was [before], of the version [version], when the user began to change it; what
     * somebody else writes meanwhile is kept.
     */
    suspend fun describe(taskId: String, text: String, before: String, version: String) {
        load()
        change {
            val id = currentId(taskId)
            val task = overlay(base, ops, zone()).tasks.firstOrNull { it.id == id } ?: return@change
            // Still the same text: what the user changed may have been sent in the meantime and have a new version.
            val from = if (task.description == before) task.bodyVersion else version
            patch(id, setOf(Field.DESCRIPTION), task.copy(description = text, bodyVersion = from), before)
        }
        syncSoon()
    }

    /** Only within [change]. */
    private fun patch(id: String, fields: Set<Field>, changed: Task, before: String = "") {
        val waiting = ops.firstOrNull { it is Op.Create && it.tempId == id && !it.tried } as? Op.Create
        // Its reminders were set for the old date and have to see that it changes.
        val reminds = (Field.DUE in fields || Field.DEADLINE in fields) && ops.any { op ->
            op is Op.Write && op.changes.any { it.entity == REMINDER && it.field == "task_id" && it.value == JsonPrimitive(id) }
        }
        ops = if (waiting != null && !reminds && ops.none { it is Op.Patch && it.taskId == id }) {
            // Never sent: simply a different new task.
            ops.map { if (it === waiting) waiting.copy(task = waiting.task.with(fields, changed)) else it }
        } else {
            ops + Op.Patch(UUID.randomUUID().toString(), id, fields, changed, before)
        }
    }

    /**
     * Moves a task and its sub-tasks to another project (null = none). It leaves its parent if that stays behind, and
     * its section, as every project has its own. The server moves only what it is told to.
     */
    suspend fun move(taskId: String, projectId: String?) {
        load()
        change {
            val id = currentId(taskId)
            val tasks = overlay(base, ops, zone()).tasks
            val task = tasks.firstOrNull { it.id == id }?.takeIf { it.projectId != projectId } ?: return@change
            val parent = task.parentId?.takeIf { p -> tasks.any { it.id == p && it.projectId == projectId } }
            patch(id, setOf(Field.PROJECT), task.copy(projectId = projectId, sectionId = null, parentId = parent))
            for (t in descendants(tasks, id)) patch(t.id, setOf(Field.PROJECT), t.copy(projectId = projectId, sectionId = null))
        }
        syncSoon()
    }

    // Reminders. What can be set is decided by the screen; here a reminder without a moment simply is none.

    suspend fun addReminder(taskId: String, new: Reminder) = write(taskId) { task ->
        if (new.dueAt(task, zone()) != null) addReminder(task, new, zone())
    }

    /** Lets a reminder of the task go off as [new] says. */
    suspend fun changeReminder(taskId: String, id: String, new: Reminder) = write(taskId) { task ->
        val old = mutable.value.data.reminders.firstOrNull { it.id == id } ?: return@write
        if (new.dueAt(task, zone()) != null && (old.kind != new.kind || old.offset != new.offset || old.fireAt != new.dueAt(task, zone()))) {
            changeReminder(task, id, new, zone())
        }
    }

    suspend fun deleteReminder(id: String) = write { set(REMINDER, id, "deleted_at", JsonPrimitive(ts)) }

    /** What to remind of at the moment and when to look again. */
    fun rings(): Rings = mutable.value.data.rings(serverNow(), zone())

    /** Somebody has seen that the reminder was due [at] this time; no other device needs to tell them any more. */
    suspend fun dismissReminder(id: String, at: Long) {
        load()
        if (rings().due.any { it.reminder.id == id && it.at <= at }) write { set(REMINDER, id, "dismissed_at", JsonPrimitive(maxOf(serverNow(), at))) }
    }

    /** Again in [minutes], unless it is no longer due. */
    suspend fun snoozeReminder(id: String, minutes: Int) {
        load()
        if (rings().due.any { it.reminder.id == id }) write { ringAt(id, serverNow() + minutes * 60_000L) }
    }

    /**
     * Lets reminders go off at the time of the place the watch has come to, also without a connection: [pull] does the
     * same, but may have to wait for one until it is too late. If it cannot be saved, it is left to the next sync: whoever
     * asks still has the alarms to set.
     */
    suspend fun settleZone() {
        load()
        if (base.zone.isEmpty() || base.zone == zone().id) return
        try {
            change(saveBase = true, opsFirst = true) {
                val moved = overlay(base, ops, zone()).leftBehind(serverNow(), base.zone, zone())
                base = base.copy(zone = zone().id)
                if (moved.isNotEmpty()) stamp { for ((id, fireAt) in moved) ringAt(id, fireAt) }
            }
        } catch (e: IOException) {
            log("Reminders not moved to this time zone", e)
        }
    }

    /** This watch has told about [rings] and does not do so again. */
    suspend fun told(rings: List<Ring>) {
        if (rings.isEmpty()) return
        change(saveBase = true) {
            // Also those that wait to be sent.
            val known = overlay(base, ops, zone()).reminders.mapTo(HashSet()) { it.id }
            base = base.copy(reminded = base.reminded.filterKeys { it in known } + rings.associate { it.reminder.id to it.at })
        }
    }

    /** From now on, for a watch that was told not to remind before. */
    suspend fun remindFromNow() {
        load()
        change(saveBase = true) { base = base.copy(remindersSince = serverNow()) }
    }

    // Comments.

    suspend fun postComment(taskId: String, body: String) = write(taskId) { task ->
        val id = UUID.randomUUID().toString()
        // The server only takes a comment that names its author.
        val author = base.userId.ifEmpty { throw IOException("account not known yet") }
        set(COMMENT, id, "task_id", task.id)
        set(COMMENT, id, "author_id", author)
        set(COMMENT, id, "body", body)
        set(COMMENT, id, "created_at", JsonPrimitive(ts))
        set(COMMENT, id, "deleted_at", JsonNull)
    }

    suspend fun editComment(id: String, body: String) = write {
        set(COMMENT, id, "body", body)
        set(COMMENT, id, "edited_at", JsonPrimitive(ts))
    }

    suspend fun deleteComment(id: String) = write { set(COMMENT, id, "deleted_at", JsonPrimitive(ts)) }

    /** Queues fields for the change log and sends them. */
    private suspend fun write(block: Stamper.() -> Unit) {
        load()
        change { stamp(block) }
        syncSoon()
    }

    /** The same for something that belongs to a task, if that is still open. */
    private suspend fun write(taskId: String, block: Stamper.(Task) -> Unit) {
        load()
        change {
            val id = currentId(taskId)
            overlay(base, ops, zone()).tasks.firstOrNull { it.id == id }?.let { stamp { block(it) } }
        }
        syncSoon()
    }

    /** Moves a repeating task on to its next date, unless it is taken back in time. */
    suspend fun skip(taskId: String) =
        remove(taskId, 0, deleted = false, only = { it.canSkip && it.due != null }, below = { false }) { t, until, group ->
            logOf(t, HabitState.SKIPPED, until, group) ?: Op.Skip(UUID.randomUUID().toString(), t.id, t.due!!.date, until, group)
        }

    /**
     * Ticks a task off, with its open sub-tasks unless the account wants to keep those. A repeating task only
     * finishes its current date; its sub-tasks stay for the next one. It is saved at once but stays in its list for
     * [linger] ms, so that the tick can be seen.
     */
    suspend fun complete(taskId: String, linger: Long = 0) = tick(taskId, linger) { true }

    /** [complete] from outside the app, where the list may be old: only if the task still has the [date] it showed. */
    suspend fun completeOn(taskId: String, date: String?) = tick(taskId, 0) { it.due?.date == date }

    private suspend fun tick(taskId: String, linger: Long, only: (Task) -> Boolean) {
        val now = clock()
        // There is nothing to tick off about a habit to break.
        val can = { t: Task -> base.habit(t.id)?.avoid != true && only(t) }
        remove(taskId, linger, deleted = false, can, below = { it.recurrence == null && !base.keepOpenSubtasks }) { t, until, group ->
            logOf(t, HabitState.DONE, until, group) ?: Op.Complete(UUID.randomUUID().toString(), t.id, t.due?.date?.takeIf { t.recurrence != null }, now, until, group)
        }
    }

    /** What closing the current date of [task] is for a habit; null for any other task, and for a date still to come. */
    private fun logOf(task: Task, state: String, until: Long, group: String): Op.Log? {
        val today = now().today.toString()
        val habit = base.habit(task.id)?.takeIf { task.due != null && task.due.date <= today } ?: return null
        if (state == HabitState.SKIPPED && !habit.canSkip) return null
        val amount = habit.goal.takeIf { habit.counted }
        return Op.Log(UUID.randomUUID().toString(), task.id, today, if (amount == null) state else "", amount, clock(), until, group)
    }

    /**
     * Writes down how a habit went on [day], but only while that is today: a tile may show an older one. It can be
     * changed again right away, so only the last word within [HABIT_MS] is sent.
     */
    suspend fun log(habitId: String, day: String, wish: Wish) {
        load()
        change {
            if (day != now().today.toString()) return@change
            val others = ops.filterNot { it is Op.Log && it.taskId == habitId && it.date == day && it.opId != sending }
            val habit = overlay(base, others, zone()).habit(habitId)?.on(day) ?: return@change
            ops = if (wish.fulfilled(habit)) others
            else others + Op.Log(UUID.randomUUID().toString(), habitId, day, wish.state, wish.amount, clock(), clock() + HABIT_MS)
        }
        syncSoon(HABIT_MS + 200)
    }

    /** Moves a task and its open sub-tasks to the trash, unless it is taken back in time. */
    suspend fun delete(taskId: String) =
        remove(taskId, 0, deleted = true, only = { true }, below = { true }) { t, until, group -> Op.Delete(UUID.randomUUID().toString(), t.id, until, group) }

    /** Takes a task out of all lists, if [only] agrees, with everything below it if [below] says so, and offers "Undo". */
    private suspend fun remove(
        taskId: String, linger: Long, deleted: Boolean, only: (Task) -> Boolean, below: (Task) -> Boolean, op: (Task, Long, String) -> Op,
    ) {
        load()
        val wait = undoMs()
        val until = clock() + wait
        val group = UUID.randomUUID().toString()
        var undo: Undo? = null
        change {
            val tasks = overlay(base, ops, zone()).tasks
            val task = tasks.firstOrNull { it.id == currentId(taskId) }?.takeIf(only) ?: return@change
            // Sub-tasks first: if something fails in between, the parent is still there and shows what is left.
            val new = ((if (below(task)) descendants(tasks, task.id) else emptyList()).reversed() + task).map { op(it, until, group) }
            ops = ops + new
            // Its session is over with it; "Undo" brings back the task, not the timer.
            val gone = new.filterNot { it is Op.Skip || it is Op.Log && it.state == HabitState.SKIPPED }.mapNotNullTo(HashSet()) { it.onTask }
            stepFocus { run, now, _ ->
                run?.takeIf { it.taskId in gone && it.phase != FocusPhase.IDLE && it.ended?.kind != EndKind.COMPLETE }
                    ?.let { if (deleted) it.stop(now) else it.complete(now) }
            }
            undo = Undo(new.map { it.opId }, task.title, task.id, deleted)
            if (linger > 0) lingering = lingering + new.map { it.opId }
        }
        val offered = undo ?: return
        mutable.update { it.copy(undo = offered) }
        undoTimer?.cancel()
        undoTimer = scope.launch {
            delay(wait)
            mutable.update { if (it.undo == offered) it.copy(undo = null) else it }
        }
        syncSoon(wait + 200)
        if (linger > 0) scope.launch {
            delay(linger)
            stateLock.withLock {
                lingering = lingering - offered.opIds.toSet()
                publish()
            }
        }
    }

    /** Puts a task into today's focus or takes it out; false if the focus is full. */
    suspend fun setFocus(taskId: String, on: Boolean): Boolean {
        load()
        var fits = true
        change {
            val id = currentId(taskId)
            val today = now().today
            val chosen = overlay(base, ops, zone()).focusOf(today).map { it.id }
            if ((id in chosen) == on) return@change
            if (on && chosen.size >= FOCUS_MAX) {
                fits = false
                return@change
            }
            stamp {
                set(REVIEW, ME, "focus_date", today.toString())
                set(REVIEW, ME, "focus", (if (on) chosen + id else chosen - id).joinToString(","))
            }
        }
        syncSoon()
        return fits
    }

    /** The time as the server counts it; the focus timer uses it. */
    fun serverNow(): Long = clock() + base.serverOffset

    /** The focus session as it is right now, on whatever device it was started. */
    fun focusView(): FocusView? {
        val state = mutable.value
        val view = state.data.focusView(serverNow(), device) ?: return null
        return if (state.halted) view.copy(task = null) else view
    }

    /** Starts the timer on a task. An open-ended session that is under way goes on with it instead. */
    suspend fun startFocus(taskId: String, mode: FocusMode, minutes: Int? = null) = focus { run, now, prefs ->
        val id = currentId(taskId)
        if (run != null && mode == FocusMode.FLOWTIME && run.mode == mode && run.phase == FocusPhase.WORK && run.taskId != id) run.carryOn(id, now)
        else startFocus(run, id, mode, minutes, now, prefs)
    }

    /** Changes the session with one of the steps in Focus.kt and keeps the time entries in line with it. */
    internal suspend fun focus(step: (FocusRun?, Long, FocusPrefs) -> FocusRun?) {
        load()
        change { stepFocus(step) }
        syncSoon()
    }

    /** [focus] for a button: only if the session is still what it was offered for, see [FocusRun.mark]. */
    internal suspend fun focusOn(mark: String, step: (FocusRun, Long, FocusPrefs) -> FocusRun?) =
        focus { run, now, prefs -> run?.takeIf { it.mark == mark }?.let { step(it, now, prefs) } }

    /** [focus], only within [change]. */
    private fun stepFocus(step: (FocusRun?, Long, FocusPrefs) -> FocusRun?) {
        val data = overlay(base, ops, zone())
        val now = serverNow()
        val prefs = FocusPrefs(data.prefs.focus)
        val stored = FocusRun.read(data.focusRun)
        val current = stored?.at(now, prefs)
        val next = step(current, now, prefs) ?: return
        if (next == current) return
        // Worked on since it started by itself, and no sync has written that down yet.
        val alone = stored != null && current != null && data.focusView(now, device)?.own == true
        if (alone) writeMissed(stored, now, prefs, data.userId)
        stamp {
            val open = stored?.entryId?.takeIf { it != base.focusClosed }
            if (open != null && current?.entryId != open) endEntry(open, stored.plannedEnd ?: now)
            else if (open != null && next.entryId != open) endEntry(open, now)
            if (alone && startedAlone(current) && now > current.startedAt) entry(current, data.userId, current.startedAt, now)
            saveFocus(next, data.userId, now)
        }
    }

    /** Writes the session down, with a new time entry if it is at work and has none. */
    private fun Stamper.saveFocus(run: FocusRun, userId: String, startedAt: Long) {
        val tracked = run.phase == FocusPhase.WORK && run.running
        val entry = if (tracked && run.entryId == null && userId.isNotEmpty()) entry(run, userId, startedAt) else run.entryId
        set(PREFS, ME, FOCUS_RUN, run.copy(rev = UUID.randomUUID().toString(), entryId = entry).write())
    }

    /** A new time entry for [run]; without [to] it is still running. Returns its id. */
    private fun Stamper.entry(run: FocusRun, userId: String, from: Long, to: Long? = null): String {
        val id = UUID.randomUUID().toString()
        set(TIME_ENTRY, id, "task_id", run.taskId)
        set(TIME_ENTRY, id, "user_id", userId)
        set(TIME_ENTRY, id, "started_at", JsonPrimitive(from))
        set(TIME_ENTRY, id, "ended_at", to?.let { JsonPrimitive(it) } ?: JsonNull)
        set(TIME_ENTRY, id, "device_id", device)
        set(TIME_ENTRY, id, "note", "")
        set(TIME_ENTRY, id, "created_at", JsonPrimitive(from))
        set(TIME_ENTRY, id, "deleted_at", JsonNull)
        set(TIME_ENTRY, id, "focus_mode", run.mode.name.lowercase())
        set(TIME_ENTRY, id, "focus_session", JsonPrimitive(if (run.mode == FocusMode.POMODORO) run.cycle else 0))
        set(TIME_ENTRY, id, "planned_end_at", JsonPrimitive(run.plannedEnd?.let { maxOf(it, from) }))
        return id
    }

    /** Time entries for work phases that started and ended by themselves since [stored] was written down; only within [change]. */
    private fun writeMissed(stored: FocusRun, now: Long, prefs: FocusPrefs, userId: String) {
        if (userId.isEmpty()) return
        // In portions, as the server takes 1,000 fields at once.
        for (runs in stored.missed(now, prefs).chunked(50)) stamp { for (run in runs) entry(run, userId, run.startedAt, run.plannedEnd) }
    }

    private fun Stamper.endEntry(id: String, at: Long) = set(TIME_ENTRY, id, "ended_at", JsonPrimitive(at))

    /**
     * Writes down what the clock has done to this watch's own session: the time entry of a phase that is over ends,
     * and with [synced] the work phases that started by themselves get one, also those that are over again. They wait
     * for a sync because another device may have ended the session long ago.
     */
    suspend fun settleFocus(synced: Boolean = false) {
        load()
        fun due(): Boolean {
            val view = focusView()?.takeIf { it.own } ?: return false
            val stored = FocusRun.read(mutable.value.data.focusRun) ?: return false
            val open = stored.entryId
            return open != null && open != base.focusClosed && view.run.entryId != open ||
                synced && (startedAlone(view.run) || stored.missed(serverNow(), FocusPrefs(mutable.value.data.prefs.focus)).isNotEmpty())
        }
        if (!due()) return
        var closed: String? = null
        change {
            val view = focusView()?.takeIf { it.own } ?: return@change
            val stored = FocusRun.read(mutable.value.data.focusRun) ?: return@change
            val open = stored.entryId?.takeIf { it != base.focusClosed && it != view.run.entryId }
            val now = serverNow()
            val prefs = FocusPrefs(mutable.value.data.prefs.focus)
            val alone = synced && (startedAlone(view.run) || stored.missed(now, prefs).isNotEmpty())
            if (open == null && !alone) return@change
            if (alone) writeMissed(stored, now, prefs, mutable.value.data.userId)
            stamp {
                if (open != null) endEntry(open, stored.plannedEnd ?: stored.startedAt)
                if (alone) saveFocus(view.run, mutable.value.data.userId, view.run.startedAt)
            }
            closed = open
        }
        // Only once its end is in the queue: the other way round a crash in between would leave it running for ever.
        closed?.let { id -> change(saveBase = true) { base = base.copy(focusClosed = id) } }
    }

    /** A running work phase without a time entry: nobody pressed a button for it. */
    private fun startedAlone(run: FocusRun) = run.phase == FocusPhase.WORK && run.running && run.entryId == null && mutable.value.data.userId.isNotEmpty()

    /** Queues fields for the change log; only within [change]. */
    private fun stamp(block: Stamper.() -> Unit) {
        val last = maxOf(base.lastStamp, ops.maxOfOrNull { op -> (op as? Op.Write)?.changes?.maxOfOrNull { it.ts } ?: 0 } ?: 0)
        val stamper = Stamper(maxOf(clock() + base.serverOffset, last + 1), device)
        stamper.block()
        if (stamper.ops.isNotEmpty()) ops = ops + Op.Write(UUID.randomUUID().toString(), stamper.ops)
    }

    /**
     * Takes back what [AppState.undo] offers, unless it is already on its way. [expected]: one of its changes, if the
     * button may be older than what is offered now.
     */
    suspend fun undo(expected: String? = null) {
        load()
        val offered = mutable.value.undo
        val undo = (if (offered == null) expected?.let(::waitingUndo) else offered.takeIf { expected == null || expected in it.opIds }) ?: return
        var restored: String? = null
        change {
            if (sending !in undo.opIds && ops.any { it.opId in undo.opIds }) {
                ops = ops.filterNot { it.opId in undo.opIds }
                restored = undo.taskId
            }
        }
        mutable.update { it.copy(undo = it.undo.takeIf { now -> now != undo }, restored = restored) }
    }

    /** What the queue still knows of an "Undo" that was offered before the app was restarted. */
    private fun waitingUndo(opId: String): Undo? {
        val op = ops.firstOrNull { it.opId == opId && it.notBefore > clock() } ?: return null
        val all = ops.filter { it === op || it.group.isNotEmpty() && it.group == op.group }
        val last = all.last()
        return Undo(all.map { it.opId }, titleOf(last).orEmpty(), last.onTask ?: return null, last is Op.Delete)
    }

    fun seenRestored() = mutable.update { it.copy(restored = null) }

    /** Runs a change even if the screen that asked for it is gone. */
    fun launch(block: suspend () -> Unit) {
        scope.launch { saved(block) }
    }

    /** Runs a change; false if it could not be written, which [AppState.notSaved] then tells the user. */
    suspend fun saved(block: suspend () -> Unit): Boolean = try {
        block()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("Change not saved", e)
        mutable.update { it.copy(notSaved = true) }
        false
    }

    fun seenNotSaved() = mutable.update { it.copy(notSaved = false) }

    fun seenUnreadable() = mutable.update { it.copy(unreadable = false) }

    /** The user has read about the first one of [Snapshot.refused]. */
    suspend fun seenRefused() = change(saveBase = true) { base = base.copy(refused = base.refused.drop(1)) }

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
            var complete = false
            val before = base.cursor
            try {
                complete = try {
                    exchange(full)
                } catch (e: ApiError) {
                    if (e.code != ENCRYPTED) throw e
                    // Encrypted since the last time the watch asked.
                    exchange(full = true)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problem = problemOf(e)
                log("Sync failed: $problem", e)
            } finally {
                mutable.update { it.copy(syncing = false, problem = problem) }
            }
            if (mutable.value.halted) return@withLock problem == null
            // A phase that began by itself may long be over elsewhere: that is only known once everything is read.
            if (problem == null) saved { settleFocus(synced = complete) }
            // Ticked off a moment ago and not sent yet so that "Undo" still works, or added while the lists were loading.
            val next = ops.filterNot { it.opId in heldIds }.minOfOrNull { it.notBefore }
            if (problem == null && !complete && base.cursor != before) syncSoon()
            else if (problem == null && next != null) syncSoon(maxOf(0, next - clock()) + 200)
            problem == null
        }
    }

    /** True once the watch has read everything the server has. */
    private suspend fun exchange(full: Boolean): Boolean {
        val all = full || base.syncedAt == 0L || clock() - fullLoadAt >= FULL_LOAD_MS
        // A text must not go out readable only because the watch has missed that the account is encrypted now.
        val me = if (all || base.encrypted || key != null || ops.any { it.hasText }) backend.me() else null
        if (me != null && !mayGoOn(me)) return false
        if (!push(checked = me != null)) return false
        return pull(me.takeIf { all })
    }

    /** What the server of an encrypted account must not be able to read. */
    private val Op.hasText: Boolean
        get() = when (this) {
            is Op.Create, is Op.AddLine -> true
            is Op.Patch -> Field.TITLE in fields || Field.DESCRIPTION in fields
            is Op.Write -> changes.any { it.entity == COMMENT && it.field == "body" }
            is Op.Complete, is Op.Skip, is Op.Log, is Op.Delete -> false
        }

    /** False while the watch lacks the key of an encrypted account, or if the account should no longer be one. */
    private suspend fun mayGoOn(me: Me): Boolean {
        val key = key
        val keySet = if (key != null && me.encrypted) backend.keySet() else null
        val off = if (me.encrypted) key != null && keySet == null else key != null || base.encrypted
        if (off != mutable.value.encryptionOff) mutable.update { it.copy(encryptionOff = off) }
        if (off) return false
        if (!me.encrypted) return true
        if (key != null && keySet?.createdAt == key.since) {
            // New tasks carry the user's id.
            if (!base.encrypted || base.userId != me.id) change(saveBase = true) { base = base.copy(encrypted = true, userId = me.id) }
            return true
        }
        // Never unlocked here, or encrypted anew since then.
        if (key != null) replaceKey(null)
        change(saveBase = true) {
            base = base.copy(
                encrypted = true, userId = me.id, userName = me.name, syncedAt = 0,
                tasks = emptyList(), done = emptyList(), viewTasks = emptyMap(), viewProblems = emptyMap(),
                reminders = emptyList(), habits = emptyList(), comments = emptyList(), commentsOf = emptyList(), members = emptyMap(),
            )
        }
        return false
    }

    private suspend fun replaceKey(new: AccountKey?) {
        if (key != null && new?.mark != key?.mark) dropSealed()
        withContext(NonCancellable + io) { keys.saveKey(new) }
        use(new)
    }

    /** Texts that are waiting sealed with the old key: nobody could read them any more. The user is told which task it was. */
    private suspend fun dropSealed() = change(saveBase = true) {
        fun SyncOp.unreadable() = (value as? JsonPrimitive)?.let { it.isString && sealed(it.content) } == true
        val lost = ops.flatMap { op -> (op as? Op.Write)?.changes.orEmpty().filter { it.unreadable() } }
        if (lost.isEmpty()) return@change
        ops = ops.mapNotNull { op -> if (op is Op.Write) op.copy(changes = op.changes.filterNot { it.unreadable() }).takeIf { it.changes.isNotEmpty() } else op }
        base = base.copy(refused = base.refused + lost.distinctBy { it.entityId }.map { Refused(it.id, titleOf(it.entityId)) })
    }

    /** See [unlockAccount]; also throws [NotStored]. */
    suspend fun unlock(passphrase: String) = unlock(unlockAccount(backend, passphrase))

    /** [new]: null if the account turned out not to be encrypted any more. */
    suspend fun unlock(new: AccountKey?) {
        load()
        if (new != null) syncLock.withLock {
            try {
                replaceKey(new)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw NotStored(e)
            }
        }
        syncSoon()
    }

    /** The user knows that the account is no longer encrypted. */
    suspend fun goOnUnencrypted() {
        syncLock.withLock {
            replaceKey(null)
            change(saveBase = true) { base = base.copy(encrypted = false, syncedAt = 0, personal = emptySet(), personalKey = "") }
            mutable.update { it.copy(encryptionOff = false) }
        }
        syncSoon()
    }

    /** Sends what is waiting. [checked]: [mayGoOn] has just been asked. False if it said no. */
    private suspend fun push(checked: Boolean): Boolean {
        val tried = HashSet<String>()
        val held = ArrayList<Op>()
        // Only until something is sent: that can take a while, and the account may be encrypted by the end of it.
        var safe = checked
        while (true) {
            var op: Op? = null
            stateLock.withLock {
                heldIds = waitingFor(held)
                op = ops.firstOrNull { it.notBefore <= clock() && it.opId !in tried && it.opId !in heldIds }
                sending = op?.opId
            }
            val next = op ?: return true
            try {
                if (next is Op.Write && base.movedReminders.any { next.reminds(it) }) {
                    // Gives it a new stamp once everything is read.
                    pullChanges()
                    continue
                }
                if (!safe && next.hasText && !mayGoOn(backend.me())) return false
                safe = false
                try {
                    send(next)
                } catch (e: ApiError) {
                    // Encrypted is not the fault of this change either: it stays.
                    if (e.signedOut || e.temporary || e.code == ENCRYPTED) throw e
                    log("Refused: ${next::class.simpleName} ${e.code}", e)
                    if (e.held) held += next else refuse(next)
                }
            } finally {
                sending = null
            }
            tried += next.opId
        }
    }

    /** The ids of [held] and of everything that must not overtake them. */
    private fun waitingFor(held: List<Op>): Set<String> {
        if (held.isEmpty()) return emptySet()
        val tasks = held.mapNotNullTo(HashSet()) { it.onTask }
        // A comment is not changed before it is there, and a date that comes later would move the reminders once more.
        val entries = held.flatMapTo(HashSet()) { (it as? Op.Write)?.entries.orEmpty() }
        val dated = held.filter { it is Op.Patch && it.movesReminders }.mapNotNullTo(HashSet()) { it.onTask }
        return held.flatMap { split(ops, it).first }.plus(ops.filter { op ->
            op.onTask in tasks || op is Op.Write && (op.entries.any { it in entries } || dated.any { op.reminds(it) })
        }).mapTo(HashSet()) { it.opId }
    }

    /** The reminders and comments this changes. */
    private val Op.Write.entries: Set<String>
        get() = changes.filter { it.entity == REMINDER || it.entity == COMMENT }.mapTo(HashSet()) { it.entityId }

    private val Op.Patch.movesReminders get() = Field.DUE in fields || Field.DEADLINE in fields

    /** Changes a reminder of this task. */
    private fun Op.Write.reminds(taskId: String): Boolean {
        val id = JsonPrimitive(taskId)
        val own = base.reminders.filter { it.taskId == taskId }.mapTo(HashSet()) { it.id } + ops.flatMap { op ->
            (op as? Op.Write)?.changes.orEmpty().filter { it.entity == REMINDER && it.field == "task_id" && it.value == id }.map { it.entityId }
        }
        return changes.any { it.entity == REMINDER && it.entityId in own }
    }

    /** The task on the server that this changes. */
    private val Op.onTask: String?
        get() = when (this) {
            is Op.Patch -> taskId
            is Op.Complete -> taskId
            is Op.Skip -> taskId
            is Op.Log -> taskId
            is Op.Delete -> taskId
            is Op.Create, is Op.AddLine, is Op.Write -> null
        }

    private suspend fun send(op: Op) {
        when (op) {
            is Op.Create -> create(op)
            is Op.AddLine -> {
                // What the server read is written down: if the line were read again after a lost answer, it could mean
                // something else by then, and the server would not recognise the task it already has.
                val draft = draft(op.line, content.parse(op.line, op.today, op.now), op.task, runCatching { ZoneId.of(op.zone) }.getOrElse { zone() })
                stillReadable()
                val create = Op.Create(op.opId, op.tempId, draft.task, draft.newLabels)
                change {
                    ops = ops.map { if (it.opId == op.opId) create else it }
                    remind(draft.task.copy(id = op.tempId), draft.reminders)
                }
                create(create)
            }
            is Op.Skip -> {
                try {
                    content.skipOccurrence(op.taskId, op.date)
                } catch (e: ApiError) {
                    if (e.code != "not_an_occurrence") throw e
                    // Already moved on: an answer got lost, or it was done elsewhere. Otherwise it really cannot be skipped.
                    val task = content.task(op.taskId)
                    if (task.completedAt == null && task.deletedAt == null && task.due?.date == op.date) throw e
                }
                sent(op)
            }
            is Op.Log -> sendLog(op)
            is Op.Patch -> sendPatch(op)
            is Op.Complete -> {
                if (op.date == null) content.complete(op.taskId, op.at) else completeDate(op, op.date)
                sent(op)
            }
            is Op.Delete -> {
                try {
                    content.delete(op.taskId)
                } catch (e: ApiError) {
                    // Already in the trash, by an answer that got lost or from elsewhere.
                    if (e.status != 404) throw e
                }
                sent(op)
            }
            is Op.Write -> sendWrite(op)
        }
    }

    private suspend fun sendLog(op: Op.Log) {
        val clear = op.state == HabitState.CLEAR && base.habits.none { it.id == op.taskId && it.avoid }
        val date = if (clear) content.doneSince(op.date, zone().id).recordOf(op.taskId, op.date, base.prefs.dayStart, zone()) else op.date
        var answer = content.logHabit(op.taskId, date, op.state, op.amount, zone().id)
        if (clear && op.date == now().today.toString()) {
            // The server only forgets what was done; the habit would not be due again before its next date.
            val task = content.task(op.taskId)
            val due = task.due
            if (due != null && due.date > date) content.patch(op.taskId, setOf(Field.DUE), task.copy(due = due.copy(date = date)))
            if (due != null) answer = answer.copy(currentDate = minOf(due.date, date))
        }
        sent(op, answer)
    }

    private suspend fun sendPatch(first: Op.Patch) {
        // Without a version the server would take any text: one stored by an older app, or of a task just created. And what
        // this watch cannot read may only be looked at.
        val unsure = first.task.bodyVersion.isEmpty() || base.tasks.any { it.id == first.taskId && it.description == UNREADABLE }
        var op = if (Field.DESCRIPTION in first.fields && unsure) merged(first) ?: first else first
        var version: String? = null
        while (version == null) try {
            version = content.patch(op.taskId, op.fields, op.task)
        } catch (e: ApiError) {
            // Somebody else has changed the description since: both changes count. An answer that got lost looks the same.
            if (e.code != BODY_CHANGED) throw e
            op = merged(op) ?: throw e
        }
        val new = version
        change(saveBase = true) {
            base = overlay(base, listOf(op), zone())
            ops = ops.follow(op).filterNot { it.opId == op.opId }
            if (Field.DESCRIPTION in op.fields) {
                base = base.copy(tasks = base.tasks.map { if (it.id == op.taskId) it.copy(bodyVersion = new) else it })
                // What was changed further on the watch builds on this, unless something from elsewhere has come in.
                if (op === first) ops = ops.map {
                    if (it is Op.Patch && it.taskId == op.taskId && it.task.bodyVersion == first.task.bodyVersion) it.copy(task = it.task.copy(bodyVersion = new)) else it
                }
            }
            // Also those that wait here: the server may have a part of them.
            if (op.movesReminders && (base.reminders.any { it.taskId == op.taskId } || ops.any { it is Op.Write && it.reminds(op.taskId) }))
                base = base.copy(movedReminders = base.movedReminders + op.taskId)
        }
    }

    /**
     * After [patch] has reached the server before changes to the task's reminders that were made earlier and still wait,
     * such as one the server did not take yet: they were made for the old date and have to go with the new one.
     */
    private fun List<Op>.follow(patch: Op.Patch): List<Op> {
        val task = base.tasks.firstOrNull { it.id == patch.taskId } ?: return this
        val earlier = takeWhile { it.opId != patch.opId }.filter { it is Op.Write && it.reminds(patch.taskId) }
        if (!patch.movesReminders || earlier.isEmpty()) return this
        val made = overlay(base, earlier, zone()).reminders
        val moved = (made.follow(task, patch.fields, zone()) - made.toSet()).associateBy { it.id }
        return map { op ->
            if (op !is Op.Write || op !in earlier) op else op.copy(changes = op.changes.map { c ->
                val reminder = moved[c.entityId]
                when {
                    reminder == null -> c
                    c.field == "fire_at" -> c.copy(value = JsonPrimitive(reminder.fireAt))
                    c.field == "dismissed_at" -> c.copy(value = JsonNull)
                    else -> c
                }
            })
        }
    }

    /** [op] with what the description is on the server by now worked in; null if there is nothing to go by. */
    private suspend fun merged(op: Op.Patch): Op.Patch? {
        val there = content.task(op.taskId)
        // Written with a key this watch does not have: nobody must overwrite what he cannot read.
        if (there.description == UNREADABLE) throw ApiError(409, "unreadable", "")
        if (there.bodyVersion.isEmpty() || there.bodyVersion == op.task.bodyVersion) return null
        stillReadable()
        val text = mergeText(op.before, op.task.description, there.description)
        val merged = op.copy(task = op.task.copy(description = text, bodyVersion = there.bodyVersion), before = there.description)
        change { ops = ops.map { if (it.opId == op.opId) merged else it } }
        return merged
    }

    /**
     * The server has moved the reminders of [Snapshot.movedReminders] along with a new date. Those changed on the watch after
     * that have an older stamp and would lose, so they get a later one than anything on the server; only within [change].
     * With new ids: the server takes no notice of one that it has seen before.
     */
    private fun restamp() {
        var ts = maxOf(serverNow(), base.lastStamp)
        ops = ops.map { op ->
            if (op !is Op.Write || base.movedReminders.none { op.reminds(it) }) return@map op
            ts = maxOf(ts + 1, op.changes.maxOf { it.ts })
            op.copy(changes = op.changes.map { it.copy(id = UUID.randomUUID().toString(), ts = ts) })
        }
        base = base.copy(movedReminders = emptySet())
    }

    /**
     * Asked again after every answer that comes before the text of a new task goes out: the account may have been
     * encrypted while the watch was waiting for it. The change then stays, see [push].
     */
    private suspend fun stillReadable() {
        if (key == null && backend.me().encrypted) throw ApiError(409, ENCRYPTED, "")
    }

    private suspend fun sendWrite(op: Op.Write, again: Boolean = true) {
        val end = endOther(op.changes)
        val answer = content.write(device, base.cursor, (listOfNotNull(end) + op.changes).sortedBy { it.ts })
        if (again && CLOCK_SKEW in answer.rejected.values && answer.serverTime > 0) {
            var new = op
            change(saveBase = true) {
                val before = base.serverOffset
                base = base.seen(answer.serverTime, 0)
                val latest = answer.serverTime + MAX_AHEAD_MS
                val newest = op.changes.maxOf { it.ts }
                // As much as the clock was wrong; "now" if that does not explain it.
                val delta = (base.serverOffset - before).takeIf { newest + it <= latest } ?: (answer.serverTime - newest)
                new = op.moved(delta)
                // Others that are waiting were stamped by the same clock.
                ops = ops.map {
                    if (it.opId == op.opId) new else if (it is Op.Write && it.changes.any { c -> c.ts > latest }) it.moved(delta) else it
                }
            }
            return sendWrite(new, again = false)
        }
        val refused = op.changes.filter { it.id in answer.rejected }
        if (refused.isNotEmpty()) log("Not taken: " + refused.map { "${it.entity}.${it.field} ${answer.rejected[it.id]}" })
        val (held, lost) = refused.partition { held(answer.rejected.getValue(it.id)) }
        // The server only takes a new comment as a whole, and the times of a reminder belong together: a new date must find them all.
        val whole = held.filter { it.entity == COMMENT || it.entity == REMINDER }.mapTo(HashSet()) { it.entityId }
        val later = op.changes.filter { it in held || it.entityId in whole && it !in lost }
        val taken = op.changes - refused.toSet() - later.toSet()
        val title = if (lost.isEmpty()) null else titleOf(op, lost)
        // What was changed about a comment that will never exist goes with it.
        val never = lost.filter { it.entity == COMMENT }.mapTo(HashSet()) { it.entityId }.filter { id -> op.changes.any { it.entityId == id && it.field == "task_id" } }
        // The server does not send back what came from here, so what it took is kept.
        change(saveBase = true) {
            base = overlay(base, listOf(op.copy(changes = taken)), zone()).copy(
                lastStamp = maxOf(base.lastStamp, (taken + listOfNotNull(end)).maxOfOrNull { it.ts } ?: 0),
                refused = if (title == null || base.refused.any { it.title == title }) base.refused else base.refused + Refused(op.opId, title),
                // Ended here already: stopping the session must not make it longer again.
                focusClosed = end?.entityId?.takeIf { id -> op.changes.any { it.entityId == id } } ?: base.focusClosed,
            )
            ops = ops.mapNotNull { other ->
                if (other !is Op.Write) return@mapNotNull other
                val left = if (other.opId == op.opId) later else other.changes.filterNot { it.entity == COMMENT && it.entityId in never }
                if (left == other.changes) other else other.copy(changes = left).takeIf { left.isNotEmpty() }
            }
        }
        if (held.isNotEmpty()) throw ApiError(400, answer.rejected.getValue(held.first().id), "")
    }

    /**
     * An account has one running time entry at most, the one that started last: ends the other one where that starts,
     * whether it is the new one in [changes] or the one the server has.
     */
    private suspend fun endOther(changes: List<SyncOp>): SyncOp? {
        val new = changes.lastOrNull { it.entity == TIME_ENTRY && it.field == "started_at" } ?: return null
        val started = RunningEntry(new.entityId, (new.value as? JsonPrimitive)?.longOrNull ?: return null)
        val other = content.runningEntry()?.takeIf { it.id != started.id } ?: return null
        val last = maxOf(started, other, compareBy({ it.startedAt }, { it.id }))
        val first = if (last === started) other else started
        val waiting = changes + ops.flatMap { (it as? Op.Write)?.changes.orEmpty() }
        if (waiting.any { it.entityId == first.id && it.field == "ended_at" && it.value != JsonNull }) return null
        val ts = if (first === started) new.ts + 1 else new.ts
        return SyncOp(UUID.randomUUID().toString(), TIME_ENTRY, first.id, "ended_at", JsonPrimitive(last.startedAt), ts, device)
    }

    /** Follows the clock of the server and the latest stamp in its answer. */
    private fun Snapshot.seen(serverTime: Long, newest: Long): Snapshot {
        if (serverTime == 0L) return copy(lastStamp = maxOf(lastStamp, newest))
        val last = maxOf(lastStamp, newest).let { if (it > serverTime + MAX_AHEAD_MS) serverTime else it }
        return copy(serverOffset = serverOffset(serverTime, clock()), lastStamp = last)
    }

    private suspend fun completeDate(op: Op.Complete, date: String) {
        try {
            content.completeOccurrence(op.taskId, date, op.at)
        } catch (e: ApiError) {
            if (e.code != "not_an_occurrence") throw e
            // Already done (an answer got lost), or a rule that counts from completion, which has no dates of its own.
            val task = content.task(op.taskId)
            if (task.completedAt == null && task.deletedAt == null && task.due?.date == date) content.complete(op.taskId, op.at)
        }
    }

    private suspend fun create(op: Op.Create) {
        if (!op.tried) {
            val labels = op.newLabels.map { labelId(it, op.opId) }
            // From here on the content is fixed. Changes made on the watch while the labels were created are still in it.
            change {
                ops = ops.map {
                    if (it is Op.Create && it.opId == op.opId) {
                        it.copy(task = it.task.copy(labels = (it.task.labels + labels).distinct()), newLabels = emptyList(), tried = true)
                    } else it
                }
            }
        }
        val task = (ops.firstOrNull { it.opId == op.opId } as? Op.Create ?: return).task
        val answer = content.create(task, op.opId)
        val created = answer.task
        change(saveBase = true) {
            val moved = (base.moved + (op.tempId to created.id)).entries.toList().takeLast(MAX_MOVED).associate { it.key to it.value }
            base = base.copy(tasks = base.tasks.filterNot { it.id == created.id } + created, moved = moved)
            // What was sent counts: after a lost answer the server's task may have moved on already.
            val made = created.copy(due = task.due ?: created.due, recurrence = task.recurrence ?: created.recurrence)
            ops = withDates(replaceId(ops.filterNot { it.opId == op.opId }, op.tempId, created.id), made)
            if (answer.later.isNotEmpty()) ops = ops + Op.Write(UUID.randomUUID().toString(), answer.later)
            if (answer.lost) base = base.copy(refused = base.refused + Refused(op.opId, task.title))
        }
        moved[op.tempId] = created.id
    }

    private suspend fun labelId(name: String, opId: String): String {
        fun List<Label>.named() = firstOrNull { it.name.equals(name, ignoreCase = true) }?.id
        base.labels.named()?.let { return it }
        val key = "$opId.${UUID.nameUUIDFromBytes(name.lowercase().toByteArray())}"
        val id = try {
            content.createLabel(name, key)
        } catch (e: ApiError) {
            if (e.signedOut || e.temporary || e.held) throw e
            // Created elsewhere in the meantime?
            content.labels().named() ?: throw e
        }
        change(saveBase = true) { base = base.copy(labels = base.labels.filterNot { it.id == id } + Label(id, name)) }
        stillReadable()
        return id
    }

    /** The server's id of a task that a screen may still know under its provisional one. */
    fun currentId(id: String): String = moved[id] ?: base.moved[id] ?: id

    private suspend fun sent(op: Op, habit: Habit? = null) = change(saveBase = true) {
        base = overlay(base, listOf(op), zone())
        if (habit != null) base = base.copy(habits = base.habits.map { if (it.id == habit.id) it.counted(habit) else it })
        ops = ops.filterNot { it.opId == op.opId }
    }

    /** Drops a change the server will never accept, with everything that builds on it; every task lost with it is named. */
    private suspend fun refuse(op: Op) = change(saveBase = true) {
        val (gone, left) = split(ops, op)
        val refused = gone.filter { it.opId == op.opId || it is Op.Create || it is Op.AddLine }.mapNotNull { r -> titleOf(r)?.let { Refused(r.opId, it) } }
        base = base.copy(refused = base.refused.filterNot { old -> refused.any { it.id == old.id } } + refused)
        ops = left
    }

    /** What the user knows [op] by: the title of its task, "" for the focus; null if there is nothing to tell. */
    private fun titleOf(op: Op): String? = when (op) {
        is Op.Create -> op.task.title
        is Op.AddLine -> op.line
        is Op.Patch -> op.task.title
        is Op.Complete -> titleOf(op.taskId)
        is Op.Skip -> titleOf(op.taskId)
        is Op.Log -> base.habits.firstOrNull { it.id == op.taskId }?.text?.title ?: titleOf(op.taskId)
        is Op.Delete -> titleOf(op.taskId)
        is Op.Write -> titleOf(op, op.changes)
    }

    private fun titleOf(op: Op.Write, lost: List<SyncOp>): String? {
        if (lost.any { it.entity != REMINDER && it.entity != COMMENT }) return ""
        fun text(c: SyncOp) = (c.value as? JsonPrimitive)?.contentOrNull
        return lost.firstNotNullOfOrNull { c ->
            val taskId = op.changes.firstOrNull { it.entityId == c.entityId && it.field == "task_id" }?.let(::text)
                ?: base.reminders.firstOrNull { it.id == c.entityId }?.taskId
                ?: base.comments.firstOrNull { it.id == c.entityId }?.taskId
            // The task is gone: so is its reminder, but not what somebody has written.
            taskId?.let(::titleOf)?.ifEmpty { null }
                ?: op.changes.firstOrNull { it.entityId == c.entityId && it.field == "body" }?.let(::text)
        }
    }

    private fun titleOf(taskId: String) = base.tasks.firstOrNull { it.id == taskId }?.title.orEmpty()

    /** [me]: loads what rarely changes too. True if nothing is left to read. */
    private suspend fun pull(me: Me?): Boolean {
        val at = clock()
        val c = now()
        // Enough for this week whatever day it starts on, plus a day for the account's day start.
        val since = c.today.minusDays(8).toString()
        var reminders: List<Reminder>? = null
        var habits = emptyList<Habit>()
        val (tasks, done, rest) = coroutineScope {
            launch { reminders = loadReminders() }
            launch { habits = content.habits(c.zone.id) }
            val tasks = async { content.openTasks() }
            val done = async { content.doneSince(since, c.zone.id) }
            val rest = async { me?.let { loadRest(it) } }
            Triple(tasks.await(), done.await(), rest.await())
        }
        change(saveBase = true, opsFirst = true) {
            val old = base
            val new = rest?.invoke(base) ?: base
            val open = tasks.filter { it.completedAt == null && it.deletedAt == null }
            // In shared projects others tick off tasks too; that is not this user's progress.
            val own = done.filter { it.by == null || it.by == new.userId }
            base = new.copy(
                tasks = open,
                // Nobody did anything on a skipped date or by a slip.
                done = own.filter { it.state != HabitState.SKIPPED && it.state != HabitState.SLIPPED },
                habits = habits.complete(open, own, new.prefs.dayStart, c.zone),
                syncedAt = at,
                reminders = reminders?.filter { it.deletedAt == null } ?: new.reminders,
                remindersSince = new.remindersSince.takeIf { it > 0 } ?: serverNow(),
            ).withOwn()
            // What was changed on the watch in the meantime counts more.
            val here = overlay(base, ops, zone())
            val shown = here.reminders.associate { it.id to it.fireAt }
            val loaded = base.reminders.associate { it.id to it.fireAt }
            val changed = (movedByOthers(old, base, zone()) + base.offByClockChange(serverNow(), zone())).filter { (id) -> id in shown && shown[id] == loaded[id] }
            val moved = (here.leftBehind(serverNow(), old.zone, zone()) + changed).distinctBy { it.first }
            base = base.copy(zone = zone().id)
            if (moved.isNotEmpty()) stamp { for ((id, fireAt) in moved) ringAt(id, fireAt) }
        }
        if (me != null) fullLoadAt = at
        return pullChanges().also {
            refreshViews()
            openComments?.let { id -> readComments(id) }
        }
    }

    /** Null from a server that does not have them yet. */
    private suspend fun loadReminders(): List<Reminder>? = try {
        content.reminders()
    } catch (e: ApiError) {
        if (e.status != 404) throw e
        null
    }

    /** The task whose comments are on screen; they are loaded with every sync. */
    @Volatile var openComments: String? = null

    /** Loads the comments of a task; false if that did not work. */
    suspend fun loadComments(taskId: String): Boolean {
        load()
        return syncLock.withLock {
            try {
                !mutable.value.halted && readComments(taskId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("Comments not loaded", e)
                false
            }
        }
    }

    private suspend fun readComments(taskId: String): Boolean {
        val id = currentId(taskId)
        val task = base.tasks.firstOrNull { it.id == id } ?: return false
        val (comments, members) = try {
            content.comments(id) to (task.projectId?.takeIf { it in base.shared }?.let { content.members(it) }.orEmpty())
        } catch (e: ApiError) {
            if (e.signedOut || e.temporary || e.code == ENCRYPTED) throw e
            // Deleted elsewhere just now; the lists are more important.
            log("Comments: ${e.code}", e)
            return false
        }
        change(saveBase = true) {
            val tasks = (base.commentsOf - id + id).takeLast(MAX_COMMENTED)
            base = base.copy(
                comments = base.comments.filter { it.taskId != id && it.taskId in tasks } + comments.filter { it.deletedAt == null },
                commentsOf = tasks,
                members = base.members + members,
            )
        }
        return true
    }

    /** Remembers which projects are certainly not shared, see [Snapshot.personal]. */
    private fun Snapshot.withOwn(): Snapshot {
        val mark = key?.mark ?: return this
        val found = opened?.own?.toSet().orEmpty()
        return copy(personalKey = mark, personal = if (personalKey == mark) personal + found else found)
    }

    /** What rarely changes, as a change to the snapshot. */
    private suspend fun loadRest(user: Me): (Snapshot) -> Snapshot = coroutineScope {
        val projects = async { content.projects() }
        val sections = async { content.sections() }
        val labels = async { content.labels() }
        val views = async { content.views() }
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

    /**
     * Preferences, today's focus and the timer exist only in the account's change log; read on from where we were.
     * False if there is more.
     */
    private suspend fun pullChanges(): Boolean {
        if (base.logVersion != LOG_VERSION) change(saveBase = true) { base = base.copy(cursor = 0, logVersion = LOG_VERSION) }
        repeat(MAX_CHANGE_PAGES) {
            val page = backend.changes(device, base.cursor)
            if (base.generation.isNotEmpty() && page.generation != base.generation && base.cursor != 0L) {
                // The server was restored from a backup and counts from the start again.
                change(saveBase = true) { base = base.withoutChangeLog(page.generation) }
                return@repeat
            }
            change(saveBase = true, opsFirst = true) {
                base = page.ops.fold(base, Snapshot::with).seen(page.serverTime, page.newest)
                    .copy(cursor = page.cursor, generation = page.generation, shared = page.shared ?: base.shared)
                if (!page.hasMore && base.movedReminders.isNotEmpty()) restamp()
            }
            if (!page.hasMore) return true
        }
        return false
    }

    private suspend fun refreshViews() {
        val results = HashMap<String, List<String>>()
        val problems = HashMap<String, String>()
        if (base.encrypted) {
            val context = filterContext()
            for (view in base.views) if (view.kind != DASHBOARD) try {
                if (sealed(view.query)) problems[view.id] = "" else results[view.id] = tasksOf(view, context, base.projects, locale())
            } catch (e: NotOnWatch) {
                problems[view.id] = e.term
            } catch (e: FilterError) {
                problems[view.id] = ""
            }
        } else {
            val wanted = favourites(base).filter { it.kind == ListKind.VIEW }.map { it.id }.take(MAX_VIEWS)
            for (id in (openView?.let(::listOf).orEmpty() + wanted).distinct()) {
                val tasks = viewResult(id)
                if (tasks != null) results[id] = tasks else problems[id] = ""
            }
        }
        val known = base.views.mapTo(HashSet()) { it.id }
        if (results.isEmpty() && problems.isEmpty() && (base.viewTasks.keys + base.viewProblems.keys).all { it in known }) return
        change(saveBase = true) {
            base = base.copy(
                viewTasks = (base.viewTasks + results - problems.keys).filterKeys { it in known },
                viewProblems = (base.viewProblems - results.keys + problems).filterKeys { it in known },
            )
        }
    }

    /** The server does not evaluate the filters of encrypted accounts. */
    private fun filterContext(): FilterContext {
        val clock = now()
        return FilterContext(
            clock, base.prefs.dayStart, startOfWeek(clock.today, base.prefs.weekStart, locale()).dayOfWeek, base.userId,
            base.tasks, base.projects, base.labels, base.sections,
        )
    }

    /** Null if the server cannot evaluate this one (e.g. a broken filter); the others still count. */
    private suspend fun viewResult(id: String): List<String>? = try {
        backend.viewTasks(id).map { it.id }
    } catch (e: ApiError) {
        if (e.signedOut || e.temporary || e.code == ENCRYPTED) throw e
        log("Filter $id: ${e.code}", e)
        null
    }

    /** The filter on screen; its result is loaded with every sync. */
    @Volatile var openView: String? = null

    fun progress(): Progress = progress(mutable.value.data, now(), locale())
}

internal const val CLOCK_SKEW = "clock_skew"

/** For accounts that are not encrypted. */
private object NoKeys : KeyStorage {
    override fun loadKey(): AccountKey? = null
    override fun saveKey(key: AccountKey?) = Unit
}

internal fun problemOf(e: Throwable): Problem = when {
    e is ApiError && e.signedOut -> Problem.SIGNED_OUT
    // A captive portal or a proxy answers instead of the server: as good as offline.
    e is IOException || e is NotOpenTodo -> Problem.OFFLINE
    else -> Problem.SERVER
}

/**
 * A task about to be added, with the names of labels that do not exist yet. [reminderAsText]: something was said about
 * a reminder that the watch could only keep as text. [chosen]: the [reminders] are exactly those wanted, even if there
 * are none; otherwise the account's own takes the place of none.
 */
@kotlinx.serialization.Serializable
data class Draft(
    val task: Task, val newLabels: List<String> = emptyList(), val reminderAsText: Boolean = false, val reminders: List<Reminder> = emptyList(),
    val chosen: Boolean = false,
)

/** A new task from what the server read in [line]; [defaults] are the fields the list it was added to asks for. */
internal fun draft(line: String, parsed: Parsed, defaults: Task, zone: ZoneId = ZoneId.systemDefault()): Draft {
    val f = parsed.fields
    val otherProject = f.projectId != null && f.projectId != defaults.projectId
    val title = parsed.title.ifBlank { line }
    // "someday" instead of the day of the list it was added to.
    val due = f.due ?: defaults.due.takeIf { f.start == null }
    val reminders = f.reminders.map { r -> spokenReminder(r, zone)?.takeIf { it.kind != RELATIVE || due != null } }
    val notes = buildList {
        addAll(f.links.filterNot { it in title })
        // The watch cannot set time spent: what was said about it must not get lost.
        if (null in reminders || f.spentMinutes != null) add(line)
    }
    val task = defaults.copy(
        title = title,
        description = (listOf(defaults.description) + notes).filter { it.isNotBlank() }.joinToString("\n"),
        due = due,
        deadline = f.deadline ?: defaults.deadline,
        start = f.start ?: defaults.start,
        startTime = if (f.start != null) f.startTime else defaults.startTime,
        evening = f.evening || defaults.evening,
        dayPart = f.dayPart,
        energy = f.energy,
        estimateMinutes = f.estimateMinutes,
        recurrence = f.recurrence ?: defaults.recurrence,
        priority = f.priority ?: defaults.priority,
        projectId = f.projectId ?: defaults.projectId,
        sectionId = defaults.sectionId.takeUnless { otherProject },
        labels = (defaults.labels + f.labels.mapNotNull { it.id }).distinct(),
    )
    return Draft(task, f.labels.filter { it.id == null }.map { it.name }.distinct(), null in reminders || f.reminderInTitle, reminders.filterNotNull())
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
