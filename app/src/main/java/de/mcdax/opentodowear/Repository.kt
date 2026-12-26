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
import kotlinx.serialization.json.longOrNull
import java.io.IOException
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Why the last sync did not get through. */
enum class Problem { OFFLINE, SERVER, SIGNED_OUT }

/** A task just ticked off or [deleted], while it can still be taken back. */
data class Undo(val opIds: List<String>, val title: String, val taskId: String, val deleted: Boolean = false)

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

    /** Syncing leads nowhere before the user has done something. */
    val halted: Boolean get() = locked || encryptionOff

    /** A change the server refused for good; the user should know that it is gone. */
    val refused: Refused? get() = data.refused.firstOrNull()
}

/** How long "Undo" is offered; the change is only sent afterwards. */
internal const val UNDO_MS = 7_000L

/** How many provisional ids are remembered beyond a restart; only a screen that is restored then needs them. */
private const val MAX_MOVED = 500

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
        mutable.update { it.copy(loaded = true, unreadable = unreadable) }
        publish()
    }

    private fun use(new: AccountKey?) {
        key = new
        opened = new?.let { SealedBackend(backend, Vault(it.bytes), device, { base }, ::serverNow, locale) }
        mutable.update { it.copy(hasKey = new != null) }
    }

    private fun publish() {
        val data = overlay(base, ops.filterNot { it.opId in lingering })
        mutable.update { it.copy(data = data, pending = ops.size) }
        onChanged()
    }

    /**
     * Changes [ops] (and [base]) and writes them down before anybody sees the result. If they cannot be written,
     * nothing has changed and the caller gets the exception.
     */
    private suspend fun change(saveBase: Boolean = false, block: () -> Unit) = withContext(NonCancellable) {
        val more = stateLock.withLock {
            val oldOps = ops
            val oldBase = base
            try {
                block()
                withContext(io) {
                    // The base first: a crash in between then repeats a change (the server recognises it) instead of losing it.
                    if (saveBase) store.save(base)
                    if (ops !== oldOps) store.saveQueue(ops)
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

    /** Adds a task whose fields are known; [newLabels]: names of labels that are created with it. */
    suspend fun add(task: Task, newLabels: List<String> = emptyList()) {
        load()
        val temp = "new-${UUID.randomUUID()}"
        val new = task.copy(id = temp, position = clock().toDouble(), createdAt = clock())
        change { ops = ops + Op.Create(UUID.randomUUID().toString(), temp, new.copy(parentId = new.parentId?.let(::currentId)), newLabels) }
        syncSoon()
    }

    /** Adds a task from a line that was not read yet, because the server does that and cannot be reached. */
    suspend fun addLine(line: String, defaults: Task) {
        load()
        val temp = "new-${UUID.randomUUID()}"
        val (today, now) = lineTime()
        val op = Op.AddLine(
            UUID.randomUUID().toString(), temp, line, today, now,
            defaults.copy(id = temp, title = line, position = clock().toDouble(), createdAt = clock()),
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
            val task = overlay(base, ops).tasks.firstOrNull { it.id == id } ?: return@change
            val changed = change(task)
            val waiting = ops.firstOrNull { it is Op.Create && it.tempId == id && !it.tried } as? Op.Create
            ops = if (waiting != null && ops.none { it is Op.Patch && it.taskId == id }) {
                // Never sent: simply a different new task.
                ops.map { if (it === waiting) waiting.copy(task = waiting.task.with(fields, changed)) else it }
            } else {
                ops + Op.Patch(UUID.randomUUID().toString(), id, fields, changed)
            }
        }
        syncSoon()
    }

    /** Moves a repeating task on to its next date. */
    suspend fun skip(taskId: String) {
        load()
        change {
            val id = currentId(taskId)
            val task = overlay(base, ops).tasks.firstOrNull { it.id == id } ?: return@change
            val date = task.due?.date?.takeIf { task.canSkip } ?: return@change
            ops = ops + Op.Skip(UUID.randomUUID().toString(), id, date)
        }
        syncSoon()
    }

    /**
     * Ticks a task off, with its open sub-tasks unless the account wants to keep those. A repeating task only
     * finishes its current date; its sub-tasks stay for the next one. It is saved at once but stays in its list for
     * [linger] ms, so that the tick can be seen.
     */
    suspend fun complete(taskId: String, linger: Long = 0) {
        val now = clock()
        remove(taskId, linger, deleted = false, below = { it.recurrence == null && !base.keepOpenSubtasks }) { t, until ->
            Op.Complete(UUID.randomUUID().toString(), t.id, t.due?.date?.takeIf { t.recurrence != null }, now, until)
        }
    }

    /** [complete] from outside the app, where the list may be old: only if the task still has the [date] it showed. */
    suspend fun completeOn(taskId: String, date: String?) {
        load()
        val task = state.value.data.tasks.firstOrNull { it.id == currentId(taskId) } ?: return
        if (task.due?.date == date) complete(task.id)
    }

    /** Moves a task and its open sub-tasks to the trash, unless it is taken back in time. */
    suspend fun delete(taskId: String) =
        remove(taskId, 0, deleted = true, below = { true }) { t, until -> Op.Delete(UUID.randomUUID().toString(), t.id, until) }

    /** Takes a task out of all lists, with everything below it if [below] says so, and offers "Undo". */
    private suspend fun remove(taskId: String, linger: Long, deleted: Boolean, below: (Task) -> Boolean, op: (Task, Long) -> Op) {
        load()
        val wait = undoMs()
        val until = clock() + wait
        var undo: Undo? = null
        change {
            val tasks = overlay(base, ops).tasks
            val task = tasks.firstOrNull { it.id == currentId(taskId) } ?: return@change
            // Sub-tasks first: if something fails in between, the parent is still there and shows what is left.
            val new = ((if (below(task)) descendants(tasks, task.id) else emptyList()).reversed() + task).map { op(it, until) }
            ops = ops + new
            // Its session is over with it; "Undo" brings back the task, not the timer.
            val gone = new.mapTo(HashSet()) { (it as? Op.Complete)?.taskId ?: (it as? Op.Delete)?.taskId }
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
            val chosen = overlay(base, ops).focusOf(today).map { it.id }
            if ((id in chosen) == on) return@change
            if (on && chosen.size >= FOCUS_MAX) {
                fits = false
                return@change
            }
            write {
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
    fun focusView(): FocusView? = mutable.value.data.focusView(serverNow(), device)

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

    /** [focus], only within [change]. */
    private fun stepFocus(step: (FocusRun?, Long, FocusPrefs) -> FocusRun?) {
        val data = overlay(base, ops)
        val now = serverNow()
        val prefs = FocusPrefs(data.prefs.focus)
        val stored = FocusRun.read(data.focusRun)
        val current = stored?.at(now, prefs)
        val next = step(current, now, prefs) ?: return
        if (next == current) return
        write {
            val open = stored?.entryId?.takeIf { it != base.focusClosed }
            if (open != null && current?.entryId != open) endEntry(open, stored.plannedEnd ?: now)
            else if (open != null && next.entryId != open) endEntry(open, now)
            saveFocus(next, data.userId, now)
        }
    }

    /** Writes the session down, with a new time entry if it is at work and has none. */
    private fun Stamper.saveFocus(run: FocusRun, userId: String, startedAt: Long) {
        val tracked = run.phase == FocusPhase.WORK && run.running
        val entry = if (tracked && run.entryId == null && userId.isNotEmpty()) UUID.randomUUID().toString() else run.entryId
        if (entry != null && entry != run.entryId) {
            set(TIME_ENTRY, entry, "task_id", run.taskId)
            set(TIME_ENTRY, entry, "user_id", userId)
            set(TIME_ENTRY, entry, "started_at", JsonPrimitive(startedAt))
            set(TIME_ENTRY, entry, "ended_at", JsonNull)
            set(TIME_ENTRY, entry, "device_id", device)
            set(TIME_ENTRY, entry, "note", "")
            set(TIME_ENTRY, entry, "created_at", JsonPrimitive(startedAt))
            set(TIME_ENTRY, entry, "deleted_at", JsonNull)
            set(TIME_ENTRY, entry, "focus_mode", run.mode.name.lowercase())
            set(TIME_ENTRY, entry, "focus_session", JsonPrimitive(if (run.mode == FocusMode.POMODORO) run.cycle else 0))
            set(TIME_ENTRY, entry, "planned_end_at", JsonPrimitive(run.plannedEnd?.let { maxOf(it, startedAt) }))
        }
        set(PREFS, ME, FOCUS_RUN, run.copy(rev = UUID.randomUUID().toString(), entryId = entry).write())
    }

    private fun Stamper.endEntry(id: String, at: Long) = set(TIME_ENTRY, id, "ended_at", JsonPrimitive(at))

    /**
     * Writes down what the clock has done to this watch's own session: the time entry of a phase that is over ends,
     * and with [synced] a work phase that started by itself gets one. That one waits for a sync because another
     * device may have ended the session long ago.
     */
    suspend fun settleFocus(synced: Boolean = false) {
        load()
        fun due(): Boolean {
            val view = focusView()?.takeIf { it.own } ?: return false
            val open = FocusRun.read(mutable.value.data.focusRun)?.entryId
            return open != null && open != base.focusClosed && view.run.entryId != open || synced && startedAlone(view.run)
        }
        if (!due()) return
        change(saveBase = true) {
            val view = focusView()?.takeIf { it.own } ?: return@change
            val stored = FocusRun.read(mutable.value.data.focusRun) ?: return@change
            val open = stored.entryId?.takeIf { it != base.focusClosed && it != view.run.entryId }
            val alone = synced && startedAlone(view.run)
            if (open == null && !alone) return@change
            write {
                if (open != null) endEntry(open, stored.plannedEnd ?: stored.startedAt)
                if (alone) saveFocus(view.run, mutable.value.data.userId, view.run.startedAt)
            }
            if (open != null) base = base.copy(focusClosed = open)
        }
    }

    /** A running work phase without a time entry: nobody pressed a button for it. */
    private fun startedAlone(run: FocusRun) = run.phase == FocusPhase.WORK && run.running && run.entryId == null && mutable.value.data.userId.isNotEmpty()

    /** Queues fields for the change log; only within [change]. */
    private fun write(block: Stamper.() -> Unit) {
        val last = maxOf(base.lastStamp, ops.maxOfOrNull { op -> (op as? Op.Write)?.changes?.maxOfOrNull { it.ts } ?: 0 } ?: 0)
        val stamper = Stamper(maxOf(clock() + base.serverOffset, last + 1), device)
        stamper.block()
        ops = ops + Op.Write(UUID.randomUUID().toString(), stamper.ops)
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
            try {
                try {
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
            if (problem == null) saved { settleFocus(synced = true) }
            // Ticked off a moment ago and not sent yet so that "Undo" still works, or added while the lists were loading.
            val next = ops.minOfOrNull { it.notBefore }
            if (problem == null && next != null) syncSoon(maxOf(0, next - clock()) + 200)
            problem == null
        }
    }

    private suspend fun exchange(full: Boolean) {
        val all = full || base.syncedAt == 0L || clock() - fullLoadAt >= FULL_LOAD_MS
        // A new task must not go out readable only because the watch has missed that the account is encrypted now.
        val me = if (all || base.encrypted || ops.any { it is Op.Create || it is Op.AddLine }) backend.me() else null
        if (me != null && !mayGoOn(me)) return
        push()
        pull(me.takeIf { all })
    }

    /** False while the watch lacks the key of an encrypted account, or if the account should no longer be one. */
    private suspend fun mayGoOn(me: Me): Boolean {
        val key = key
        val keySet = if (key != null && me.encrypted) backend.keySet() else null
        val off = key != null && keySet == null
        if (off != mutable.value.encryptionOff) mutable.update { it.copy(encryptionOff = off) }
        if (off) return false
        if (!me.encrypted) {
            if (base.encrypted) change(saveBase = true) { base = base.copy(encrypted = false) }
            return true
        }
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
            )
        }
        return false
    }

    private suspend fun replaceKey(new: AccountKey?) {
        withContext(NonCancellable + io) { keys.saveKey(new) }
        use(new)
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
            change(saveBase = true) { base = base.copy(encrypted = false, syncedAt = 0) }
            replaceKey(null)
            mutable.update { it.copy(encryptionOff = false) }
        }
        syncSoon()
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
                // Encrypted is not the fault of this change either: it stays.
                if (e.signedOut || e.temporary || e.code == ENCRYPTED) throw e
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
            is Op.Create -> create(op)
            is Op.AddLine -> {
                // What the server read is written down: if the line were read again after a lost answer, it could mean
                // something else by then, and the server would not recognise the task it already has.
                val draft = draft(op.line, content.parse(op.line, op.today, op.now), op.task)
                val create = Op.Create(op.opId, op.tempId, draft.task, draft.newLabels)
                change { ops = ops.map { if (it.opId == op.opId) create else it } }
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
            is Op.Patch -> {
                content.patch(op.taskId, op.fields, op.task)
                sent(op)
            }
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

    private suspend fun sendWrite(op: Op.Write, again: Boolean = true) {
        val answer = content.write(device, base.cursor, endOther(op.changes) + op.changes)
        if (again && CLOCK_SKEW in answer.rejected.values) {
            // The clock of the watch was wrong when this was done. It counts from now on.
            var new = op
            change(saveBase = true) {
                base = base.seen(answer.serverTime, 0)
                val ts = maxOf(answer.serverTime, base.lastStamp + 1)
                new = op.copy(changes = op.changes.map { if (answer.rejected[it.id] == CLOCK_SKEW) it.copy(ts = ts) else it })
                ops = ops.map { if (it.opId == op.opId) new else it }
            }
            return sendWrite(new, again = false)
        }
        if (answer.rejected.isNotEmpty()) log("Not taken: " + op.changes.filter { it.id in answer.rejected }.map { "${it.entity}.${it.field} ${answer.rejected[it.id]}" })
        // The server does not send back what came from here, so what it took is kept.
        change(saveBase = true) {
            val taken = op.changes.filter { it.id !in answer.rejected }
            base = overlay(base, listOf(op.copy(changes = taken))).copy(lastStamp = maxOf(base.lastStamp, taken.maxOfOrNull { it.ts } ?: 0))
            ops = ops.filterNot { it.opId == op.opId }
        }
    }

    /** An account has one running time entry at most: whatever else runs ends where a new one of [changes] starts. */
    private suspend fun endOther(changes: List<SyncOp>): List<SyncOp> {
        val new = changes.lastOrNull { it.entity == TIME_ENTRY && it.field == "started_at" } ?: return emptyList()
        val start = (new.value as? JsonPrimitive)?.longOrNull ?: return emptyList()
        val other = content.runningEntry() ?: return emptyList()
        // Started later: then it is this one that has to end, and the device with the other one takes care of that.
        if (other.id == new.entityId || other.startedAt > start) return emptyList()
        if (changes.any { it.entityId == other.id && it.field == "ended_at" }) return emptyList()
        return listOf(SyncOp(UUID.randomUUID().toString(), TIME_ENTRY, other.id, "ended_at", JsonPrimitive(start), new.ts, device))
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
        val created = content.create(task, op.opId)
        change(saveBase = true) {
            val moved = (base.moved + (op.tempId to created.id)).entries.toList().takeLast(MAX_MOVED).associate { it.key to it.value }
            base = base.copy(tasks = base.tasks.filterNot { it.id == created.id } + created, moved = moved)
            // What was sent counts: after a lost answer the server's task may have moved on already.
            val made = created.copy(due = task.due ?: created.due, recurrence = task.recurrence ?: created.recurrence)
            ops = withDates(replaceId(ops.filterNot { it.opId == op.opId }, op.tempId, created.id), made)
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
            if (e.signedOut || e.temporary) throw e
            // Created elsewhere in the meantime?
            content.labels().named() ?: throw e
        }
        change(saveBase = true) { base = base.copy(labels = base.labels.filterNot { it.id == id } + Label(id, name)) }
        return id
    }

    /** The server's id of a task that a screen may still know under its provisional one. */
    fun currentId(id: String): String = moved[id] ?: base.moved[id] ?: id

    private suspend fun sent(op: Op) = change(saveBase = true) {
        base = overlay(base, listOf(op))
        ops = ops.filterNot { it.opId == op.opId }
    }

    /** Drops a change the server will never accept, with everything that builds on it; every task lost with it is named. */
    private suspend fun refuse(op: Op) = change(saveBase = true) {
        val (gone, left) = split(ops, op)
        val refused = gone.filter { it.opId == op.opId || it is Op.Create || it is Op.AddLine }.map { Refused(it.opId, titleOf(it)) }
        base = base.copy(refused = base.refused.filterNot { old -> refused.any { it.id == old.id } } + refused)
        ops = left
    }

    private fun titleOf(op: Op) = when (op) {
        is Op.Create -> op.task.title
        is Op.AddLine -> op.line
        is Op.Patch -> op.task.title
        is Op.Complete -> titleOf(op.taskId)
        is Op.Skip -> titleOf(op.taskId)
        is Op.Delete -> titleOf(op.taskId)
        is Op.Write -> ""
    }

    private fun titleOf(taskId: String) = base.tasks.firstOrNull { it.id == taskId }?.title.orEmpty()

    /** [me]: loads what rarely changes too. */
    private suspend fun pull(me: Me?) {
        val at = clock()
        val c = now()
        // Enough for this week whatever day it starts on, plus a day for the account's day start.
        val since = c.today.minusDays(8).toString()
        val (tasks, done, rest) = coroutineScope {
            val tasks = async { content.openTasks() }
            val done = async { content.doneSince(since, c.zone.id) }
            val rest = async { me?.let { loadRest(it) } }
            Triple(tasks.await(), done.await(), rest.await())
        }
        change(saveBase = true) {
            val new = rest?.invoke(base) ?: base
            base = new.copy(
                tasks = tasks.filter { it.completedAt == null && it.deletedAt == null },
                // In shared projects others tick off tasks too; that is not this user's progress.
                done = done.filter { it.by == null || it.by == new.userId },
                syncedAt = at,
            )
        }
        if (me != null) fullLoadAt = at
        pullChanges()
        refreshViews()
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

    /** Preferences, today's focus and the timer exist only in the account's change log; read on from where we were. */
    private suspend fun pullChanges() {
        repeat(MAX_CHANGE_PAGES) {
            val page = backend.changes(device, base.cursor)
            if (base.generation.isNotEmpty() && page.generation != base.generation && base.cursor != 0L) {
                // The server was restored from a backup and counts from the start again.
                change(saveBase = true) { base = base.withoutChangeLog(page.generation) }
                return@repeat
            }
            change(saveBase = true) {
                base = page.ops.fold(base, Snapshot::with).seen(page.serverTime, page.newest)
                    .copy(cursor = page.cursor, generation = page.generation, shared = page.shared ?: base.shared)
            }
            if (!page.hasMore) return
        }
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

/** A task about to be added, with the names of labels that do not exist yet. */
@kotlinx.serialization.Serializable
data class Draft(val task: Task, val newLabels: List<String> = emptyList())

/** A new task from what the server read in [line]; [defaults] are the fields the list it was added to asks for. */
internal fun draft(line: String, parsed: Parsed, defaults: Task): Draft {
    val f = parsed.fields
    val otherProject = f.projectId != null && f.projectId != defaults.projectId
    val title = parsed.title.ifBlank { line }
    val notes = buildList {
        addAll(f.links.filterNot { it in title })
        // The watch cannot set reminders or time spent: what was said about them must not get lost.
        if (f.reminders.isNotEmpty() || f.spentMinutes != null) add(line)
    }
    val task = defaults.copy(
        title = title,
        description = (listOf(defaults.description) + notes).filter { it.isNotBlank() }.joinToString("\n"),
        // "someday" instead of the day of the list it was added to.
        due = f.due ?: defaults.due.takeIf { f.start == null },
        deadline = f.deadline ?: defaults.deadline,
        start = f.start ?: defaults.start,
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
