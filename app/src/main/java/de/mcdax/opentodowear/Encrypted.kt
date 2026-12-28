package de.mcdax.opentodowear

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.add
import kotlinx.serialization.json.contentOrNull
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** The unwrapped key of an encrypted account; [since] tells it from the one the account gets if it is encrypted anew. */
class AccountKey(val bytes: ByteArray, val since: Long) {
    fun write(): String = "$since:${toBase64(bytes)}"

    /** Tells this key from another one without giving it away. */
    val mark: String get() = toBase64(MessageDigest.getInstance("SHA-256").digest(bytes)).take(16)

    companion object {
        fun read(text: String): AccountKey? {
            val since = text.substringBefore(':').toLongOrNull() ?: return null
            return fromBase64(text.substringAfter(':'))?.let { AccountKey(it, since) }
        }
    }
}

/**
 * The key of the account behind [server], or null if it is not encrypted. The [passphrase] goes nowhere. Throws
 * [WrongPassphrase] or [UnusableKeySet].
 */
internal suspend fun unlockAccount(server: Backend, passphrase: String): AccountKey? {
    val keySet = server.keySet() ?: return null
    return AccountKey(withContext(Dispatchers.Default) { unlock(keySet, passphrase) }, keySet.createdAt)
}

/** Where the key of an encrypted account survives a restart. */
interface KeyStorage {
    /** Null if there is none or it can no longer be read. */
    fun loadKey(): AccountKey?
    fun saveKey(key: AccountKey?)
}

/** Shown instead of a text that the account's key does not open. */
internal const val UNREADABLE = "🔒"

/** The server's answer to what it cannot do for an encrypted account. */
internal const val ENCRYPTED = "encryption_enabled"

/** Colours OpenTodo gives to new labels. */
private val LABEL_COLORS = listOf("#ef4444", "#f97316", "#eab308", "#22c55e", "#14b8a6", "#3b82f6", "#8b5cf6", "#ec4899")

/**
 * The server of an end-to-end encrypted account: opens the texts it sends and seals those it gets. What the server
 * cannot do without reading them (understanding a typed line, creating a task) happens here. [data]: the account as
 * the watch knows it, [now]: the server's time, [mark]: that of the key in [vault].
 */
internal class SealedBackend(
    private val server: Backend,
    private val vault: Vault,
    private val mark: String,
    private val device: String,
    private val data: () -> Snapshot,
    private val now: () -> Long,
    private val locale: () -> Locale,
) : Backend by server {
    /** Projects in which the key opened a text, for [Snapshot.personal]. */
    val own: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private fun open(entity: String, id: String, field: String, value: String, projectId: String? = null): String {
        val text = vault.open(entity, id, field, value) ?: return UNREADABLE
        if (projectId != null && sealed(value)) own += projectId
        return text
    }

    private fun open(task: Task) = task.copy(
        title = open("task", task.id, "title", task.title, task.projectId),
        description = open("task", task.id, "description", task.description, task.projectId),
        habitTiny = open("task", task.id, "habit_tiny", task.habitTiny, task.projectId),
        habitAnchor = open("task", task.id, "habit_anchor", task.habitAnchor, task.projectId),
        habitUnit = open("task", task.id, "habit_unit", task.habitUnit, task.projectId),
    )

    /** The server does not search in encrypted accounts, it only hands out everything. */
    override suspend fun openTasks() = server.allTasks().filter { it.completedAt == null && it.deletedAt == null }.map(::open)

    override suspend fun task(id: String) = open(server.task(id))

    override suspend fun projects() = server.projects().map { it.copy(name = open("project", it.id, "name", it.name, it.id), sealed = sealed(it.name)) }

    override suspend fun sections() = server.sections().map { it.copy(name = open("section", it.id, "name", it.name, it.projectId)) }

    override suspend fun labels() = server.labels().map { it.copy(name = open("label", it.id, "name", it.name)) }

    /** A query that cannot be opened stays sealed: it must not be taken for one that means something. */
    override suspend fun views() = server.views().map {
        it.copy(name = open("view", it.id, "name", it.name), query = vault.open("view", it.id, "query", it.query) ?: it.query)
    }

    override suspend fun comments(taskId: String): List<Comment> {
        val projectId = data().tasks.firstOrNull { it.id == taskId }?.projectId
        return server.comments(taskId).map { it.copy(body = open(COMMENT, it.id, "body", it.body, projectId)) }
    }

    override suspend fun patch(id: String, fields: Set<Field>, from: Task): String {
        // Where the task is now, or where this puts it.
        val projectId = (data().tasks.firstOrNull { it.id == id && Field.PROJECT !in fields } ?: from).projectId
        var sent = from
        if (Field.TITLE in fields) sent = sent.copy(title = text(id, "title", from.title, projectId))
        if (Field.DESCRIPTION in fields) sent = sent.copy(description = text(id, "description", from.description, projectId))
        return server.patch(id, fields, sent)
    }

    /** A comment is as private as its task. */
    override suspend fun write(device: String, cursor: Long, ops: List<SyncOp>): Written = server.write(device, cursor, ops.map { op ->
        if (op.entity != COMMENT || op.field != "body") return@map op
        val known = data()
        val taskId = ops.firstOrNull { it.entityId == op.entityId && it.field == "task_id" }?.let { (it.value as? JsonPrimitive)?.contentOrNull }
            ?: known.comments.firstOrNull { it.id == op.entityId }?.taskId
        val body = checked((op.value as? JsonPrimitive)?.contentOrNull.orEmpty())
        if (!personal(known.tasks.firstOrNull { it.id == taskId }?.projectId)) op
        else op.copy(value = JsonPrimitive(vault.seal(COMMENT, op.entityId, "body", body)))
    })

    /** The line would tell the server what the title hides. */
    override suspend fun parse(line: String, today: String, now: String): Parsed = readLine(line, today, now, data(), locale())

    override suspend fun createLabel(name: String, key: String): String {
        val id = UUID.nameUUIDFromBytes(key.toByteArray()).toString()
        val sealed = JsonPrimitive(vault.seal("label", id, "name", checked(name)))
        // Only the name matters; without its colour the label works as well.
        insert("label", id, key, now(), "name") { at ->
            mapOf(
                "name" to sealed,
                "color" to JsonPrimitive(LABEL_COLORS[(id.hashCode() and Int.MAX_VALUE) % LABEL_COLORS.size]),
                "position" to JsonPrimitive(at),
                "created_at" to JsonPrimitive(at),
                "deleted_at" to JsonNull,
            )
        }
        return id
    }

    /**
     * Through the change log, because there the watch chooses the id, and the id is part of the seal. It follows from
     * [key], as do those of the changes: sent again after a lost answer, the server knows them all.
     */
    override suspend fun create(task: Task, key: String): Created {
        val id = UUID.nameUUIDFromBytes(key.toByteArray()).toString()
        // When it was typed, not when it is sent: a change made elsewhere in between is the newer one.
        val typed = minOf(task.createdAt + data().serverOffset, now())
        val done = insert("task", id, key, typed, "title") { fields(task, id, it) }
        return Created(task.copy(id = id, createdAt = done.at, position = done.at.toDouble()), done.later, done.lost)
    }

    /** A text of a task as the server may see it. */
    private fun text(id: String, field: String, value: String, projectId: String?): String =
        checked(value).let { if (personal(projectId)) vault.seal("task", id, field, it) else it }

    private fun fields(t: Task, id: String, at: Long): Map<String, JsonElement> = buildMap {
        fun text(field: String, value: String) = put(field, JsonPrimitive(text(id, field, value, t.projectId)))
        fun set(field: String, value: String?) = put(field, JsonPrimitive(value))
        // The project first: it decides who may see and change the rest.
        set("project_id", t.projectId)
        text("title", t.title)
        text("description", t.description)
        set("parent_id", t.parentId)
        put("priority", JsonPrimitive(t.priority))
        put("due", dueJson(t.due))
        put("labels", buildJsonArray { t.labels.forEach { add(it) } })
        put("position", JsonPrimitive(at))
        put("created_at", JsonPrimitive(at))
        set("created_by", data().userId)
        put("completed_at", JsonNull)
        put("deleted_at", JsonNull)
        put("estimate_minutes", JsonPrimitive(t.estimateMinutes))
        t.sectionId?.let { set("section_id", it) }
        t.deadline?.let { set("deadline", it) }
        t.start?.let { set("start", it) }
        t.startTime?.let { set("start_time", it) }
        if (t.evening) put("evening", JsonPrimitive(true)) else t.dayPart?.let { set("day_part", it) }
        t.energy?.let { put("energy", it) }
        t.recurrence?.let { set("recurrence", it) }
    }

    /**
     * Only what nobody else sees is sealed; the others in a shared project do not have the key. A project in which
     * anything was sealed is not shared, whatever the server says.
     */
    private fun personal(projectId: String?): Boolean {
        val known = data()
        return projectId == null || projectId !in known.shared || projectId in own ||
            known.personalKey == mark && projectId in known.personal || known.projects.any { it.id == projectId && it.sealed }
    }

    private fun checked(text: String) = text.also { if (it.toByteArray().size > MAX_SEALED_BYTES) throw ApiError(400, "too_long", "") }

    /** [at]: when it was really stamped. */
    private class Inserted(val at: Long, val later: List<SyncOp>, val lost: Boolean)

    /** Writes a new entry; [fields] get the time it is stamped with. It fails if the field [main] is refused. */
    private suspend fun insert(
        entity: String, id: String, key: String, at: Long, main: String, fields: (Long) -> Map<String, JsonElement>,
    ): Inserted {
        fun ops(ts: Long) = fields(ts).map { (field, value) ->
            SyncOp(UUID.nameUUIDFromBytes("$key.$field".toByteArray()).toString(), entity, id, field, value, ts, device)
        }
        var used = at
        var ops = ops(used)
        var answer = server.write(device, data().cursor, ops)
        // The clock of the watch is wrong; the answer says what time it is.
        if (CLOCK_SKEW in answer.rejected.values && answer.serverTime > 0) {
            used = answer.serverTime
            ops = ops(used)
            answer = server.write(device, data().cursor, ops)
        }
        val refused = ops.filter { it.id in answer.rejected }
        if (refused.isEmpty()) return Inserted(used, emptyList(), false)
        log("Not taken: " + refused.map { "$entity.${it.field} ${answer.rejected[it.id]}" })
        refused.firstOrNull { it.field == main }?.let {
            val reason = answer.rejected.getValue(it.id)
            throw ApiError(if (reason == CLOCK_SKEW) 503 else 400, reason, "")
        }
        val (later, lost) = refused.partition { held(answer.rejected.getValue(it.id)) }
        return Inserted(used, later, lost.isNotEmpty())
    }
}
