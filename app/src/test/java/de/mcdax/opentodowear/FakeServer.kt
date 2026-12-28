package de.mcdax.opentodowear

import java.io.IOException
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import java.time.LocalDate
import java.time.ZoneId

internal class MemoryStore(var base: Snapshot? = null, var ops: List<Op> = emptyList()) : Store {
    override fun snapshot() = base
    var full = false
    /** The process ends after this many writes. */
    var writesLeft = Int.MAX_VALUE
    private fun written() { if (writesLeft <= 0) throw IOException("dead") else writesLeft-- }
    override fun save(snapshot: Snapshot) { written(); base = snapshot }
    var unreadable = false
    override fun queue() = if (unreadable) throw UnreadableQueue(IOException("broken")) else ops
    override fun saveQueue(ops: List<Op>) { if (full) throw IOException("no space left"); written(); this.ops = ops }
}

/** Plays the server; [calls] are the changes it received. */
internal open class Server(var tasks: List<Task> = emptyList()) : Backend {
    val calls = ArrayList<String>()
    /** How often anything was read. */
    var asked = 0
    var fail: Exception? = null
    /** Fails calls that change something, by the start of their description. */
    var refuse: Pair<String, Exception>? = null
    /** The change arrives, its answer does not. */
    var loseAnswer = false
    var labels = emptyList<Label>()
    var projects = emptyList<Project>()
    var views = emptyList<SavedView>()
    var pages = ArrayDeque<Changes>()
    var keepOpen = false
    var encrypted = false
    var done = emptyList<Done>()
    var parsed: Parsed? = null
    private val keys = HashMap<String, Pair<Task, Task>>()
    private val labelKeys = HashSet<String>()

    private fun change(text: String, block: () -> Unit) {
        fail?.let { throw it }
        refuse?.let { (start, e) -> if (text.startsWith(start)) throw e }
        calls += text
        block()
        if (loseAnswer) { loseAnswer = false; throw IOException("lost") }
    }
    private fun <T> read(value: T): T { asked++; fail?.let { throw it }; return value }

    override suspend fun me() = read(Me("me", "Me", keepOpen, encrypted))
    override suspend fun openTasks() = if (encrypted) throw ApiError(409, ENCRYPTED, "") else read(tasks)
    override suspend fun allTasks() = read(tasks)
    var keySet: KeySet? = null
    override suspend fun keySet() = read(keySet)
    override suspend fun task(id: String) = read(tasks.first { it.id == id })
    override suspend fun doneSince(date: String, zone: String) = read(done)
    override suspend fun projects() = read(projects)
    override suspend fun sections() = read(emptyList<Section>())
    override suspend fun labels() = read(labels)
    override suspend fun views() = read(views)
    override suspend fun viewTasks(id: String) = read(emptyList<Task>())
    var reminders = emptyList<Reminder>()
    override suspend fun reminders() = read(reminders)
    var comments = emptyList<Comment>()
    override suspend fun comments(taskId: String) = read(comments.filter { it.taskId == taskId })
    var members = emptyMap<String, String>()
    override suspend fun members(projectId: String) = read(members)
    override suspend fun changes(device: String, cursor: Long) = read(pages.removeFirstOrNull() ?: Changes(emptyList(), cursor, "g", false, newest = stamps.values.maxOrNull() ?: 0))
    val written = ArrayList<SyncOp>()
    /** The clock of the server, which is never behind a stamp it has seen. */
    var time: () -> Long = { 0 }
    private val stamps = HashMap<Pair<String, String>, Long>()
    private val known = HashSet<String>()
    /** Answers to the next writes; the others are taken. */
    var answers = ArrayDeque<(List<SyncOp>) -> Written>()
    override suspend fun write(device: String, cursor: Long, ops: List<SyncOp>): Written {
        fail?.let { throw it }
        val answer = answers.removeFirstOrNull()?.invoke(ops) ?: Written()
        val taken = ops.filter { it.id !in answer.rejected }
        written += taken
        // A change it has seen before is ignored, else the later stamp wins, of two equal ones the first.
        val newer = taken.filter { known.add(it.id) }.filter { op ->
            val key = op.entityId to op.field
            (op.ts > (stamps[key] ?: -1)).also { if (it) stamps[key] = op.ts }
        }
        val now = newer.fold(Snapshot(reminders = reminders, comments = comments), Snapshot::with)
        reminders = now.reminders
        comments = now.comments
        return answer
    }
    var running: RunningEntry? = null
    override suspend fun runningEntry() = read(running)
    override suspend fun delete(id: String) = change("delete $id") {
        if (tasks.none { it.id == id }) throw ApiError(404, "not_found", "")
        tasks = tasks.filterNot { it.id == id }
    }
    override suspend fun parse(line: String, today: String, now: String): Parsed {
        fail?.let { throw it }
        calls += "parse $line $today $now"
        parsed?.let { return it }
        return Parsed(line.substringBefore(" tomorrow"), ParsedFields(due = Due("2026-03-12"), labels = listOf(ParsedLabel(null, "new"))))
    }
    override suspend fun createLabel(name: String, key: String): String {
        change("label $name") {
            if (labels.any { it.name == name } && key !in labelKeys) throw ApiError(400, "exists", "")
            if (labelKeys.add(key)) labels = labels + Label("label-$name", name)
        }
        return "label-$name"
    }
    override suspend fun create(task: Task, key: String): Created {
        var made: Task? = null
        change("create ${task.title}") {
            val (sent, kept) = keys.getOrPut(key) { task to task.copy(id = "id-${keys.size + 1}").also { tasks = tasks + it } }
            if (sent.copy(position = 0.0) != task.copy(position = 0.0)) throw ApiError(409, "idempotency_conflict", "")
            made = kept
        }
        return Created(made!!)
    }
    private var bodies = 0
    override suspend fun patch(id: String, fields: Set<Field>, from: Task): String {
        var version = tasks.firstOrNull { it.id == id }?.bodyVersion.orEmpty()
        change("patch $id $fields") {
            if (Field.DESCRIPTION in fields) {
                if (from.bodyVersion.isNotEmpty() && from.bodyVersion != version) throw ApiError(409, BODY_CHANGED, "")
                version = "${++bodies}:server"
            }
            tasks = tasks.map { if (it.id == id) it.with(fields, from).copy(bodyVersion = version) else it }
            val moved = tasks.firstOrNull { it.id == id }?.let { reminders.follow(it, fields, ZoneId.of("Europe/Berlin")) } ?: reminders
            val ts = maxOf(time(), (stamps.values.maxOrNull() ?: 0) + 1)
            for ((new, old) in moved.zip(reminders)) if (new !== old) for (field in listOf("fire_at", "delivered_at", "dismissed_at")) stamps[new.id to field] = ts
            reminders = moved
        }
        return version
    }
    override suspend fun complete(id: String, at: Long) = change("complete $id") { tasks = tasks.filterNot { it.id == id } }
    override suspend fun completeOccurrence(id: String, date: String, at: Long) = occurrence("done", id, date)
    override suspend fun skipOccurrence(id: String, date: String) = occurrence("skip", id, date)
    private fun occurrence(what: String, id: String, date: String) = change("$what $id $date") {
        val task = tasks.first { it.id == id }
        if (task.due?.date != date || !task.canSkip) throw ApiError(400, "not_an_occurrence", "")
        val next = LocalDate.parse(date).plusDays(1).toString()
        tasks = tasks.map { if (it.id == id) it.copy(due = Due(next)) else it }
    }
    /** Each is also a repeating task among [tasks]; what is written down for them is in [done]. */
    var habits = emptyList<Habit>()
    var today = ""
    private fun Habit.now() = copy(currentDate = tasks.first { it.id == id }.due!!.date, day = today)
    override suspend fun habits(zone: String) = read(habits.map { it.now() })
    override suspend fun logHabit(id: String, date: String, state: String, amount: Double?, zone: String): Habit {
        val habit = habits.first { it.id == id }
        val closed = if (amount == null) state != HabitState.CLEAR else amount >= habit.goal
        fun due(date: String) { tasks = tasks.map { if (it.id == id) it.copy(due = Due(date)) else it } }
        change("habit $id $date ${amount ?: state}") {
            done = done.filterNot { it.series == id && it.day == date }
            if (closed) done = done + Done("$id@$date", time(), series = id, day = date, state = state.ifEmpty { HabitState.DONE })
            if (amount != null) habits = habits.map { if (it.id == id) it.copy(amount = amount) else it }
            if (closed && !habit.avoid && habit.now().currentDate <= date) due(LocalDate.parse(date).plusDays(1).toString())
            // Clearing a day leaves the habit where it is; only an amount brings the day back.
            else if (!closed && amount != null) due(date)
            habits = habits.map { if (it.id == id) it.copy(streak = done.count { d -> d.series == id }) else it }
        }
        return habits.first { it.id == id }.now()
    }
}

/** What a server keeps of [accountKey] for an account with this [passphrase]. */
internal fun keySet(accountKey: ByteArray, passphrase: String, since: Long): KeySet {
    val salt = ByteArray(16) { 7 }
    val wrap = Cipher.getInstance("AESWrap").apply { init(Cipher.WRAP_MODE, SecretKeySpec(passphraseKey(passphrase, salt, 600_000), "AES")) }
    return KeySet(1, 1, toBase64(salt), 600_000, toBase64(wrap.wrap(SecretKeySpec(accountKey, "AES"))), since)
}
