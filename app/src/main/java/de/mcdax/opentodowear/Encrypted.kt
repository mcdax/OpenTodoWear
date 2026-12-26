package de.mcdax.opentodowear

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.add
import java.util.Locale
import java.util.UUID

/** The unwrapped key of an encrypted account; [since] tells it from the one the account gets if it is encrypted anew. */
class AccountKey(val bytes: ByteArray, val since: Long) {
    fun write(): String = "$since:${toBase64(bytes)}"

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
 * the watch knows it, [now]: the server's time.
 */
internal class SealedBackend(
    private val server: Backend,
    private val vault: Vault,
    private val device: String,
    private val data: () -> Snapshot,
    private val now: () -> Long,
    private val locale: () -> Locale,
) : Backend by server {
    private fun open(entity: String, id: String, field: String, value: String) = vault.open(entity, id, field, value) ?: UNREADABLE

    private fun open(task: Task) =
        task.copy(title = open("task", task.id, "title", task.title), description = open("task", task.id, "description", task.description))

    /** The server does not search in encrypted accounts, it only hands out everything. */
    override suspend fun openTasks() = server.allTasks().filter { it.completedAt == null && it.deletedAt == null }.map(::open)

    override suspend fun task(id: String) = open(server.task(id))

    override suspend fun projects() = server.projects().map { it.copy(name = open("project", it.id, "name", it.name), sealed = sealed(it.name)) }

    override suspend fun sections() = server.sections().map { it.copy(name = open("section", it.id, "name", it.name)) }

    override suspend fun labels() = server.labels().map { it.copy(name = open("label", it.id, "name", it.name)) }

    /** A query that cannot be opened stays sealed: it must not be taken for one that means something. */
    override suspend fun views() = server.views().map {
        it.copy(name = open("view", it.id, "name", it.name), query = vault.open("view", it.id, "query", it.query) ?: it.query)
    }

    /** The line would tell the server what the title hides. */
    override suspend fun parse(line: String, today: String, now: String): Parsed = readLine(line, today, now, data(), locale())

    override suspend fun createLabel(name: String, key: String): String {
        val id = UUID.nameUUIDFromBytes(key.toByteArray()).toString()
        val at = now()
        insert("label", id, key, at, "name", mapOf(
            "name" to JsonPrimitive(vault.seal("label", id, "name", checked(name))),
            "color" to JsonPrimitive(LABEL_COLORS[(id.hashCode() and Int.MAX_VALUE) % LABEL_COLORS.size]),
            "position" to JsonPrimitive(at),
            "created_at" to JsonPrimitive(at),
            "deleted_at" to JsonNull,
        ))
        return id
    }

    /**
     * Through the change log, because there the watch chooses the id, and the id is part of the seal. It follows from
     * [key], as do those of the changes: sent again after a lost answer, the server knows them all.
     */
    override suspend fun create(task: Task, key: String): Task {
        val id = UUID.nameUUIDFromBytes(key.toByteArray()).toString()
        // When it was typed, not when it is sent: a change made elsewhere in between is the newer one.
        insert("task", id, key, minOf(task.createdAt + data().serverOffset, now()), "title", fields(task, id))
        return task.copy(id = id)
    }

    private fun fields(t: Task, id: String): Map<String, JsonElement> = buildMap {
        fun text(field: String, value: String) =
            put(field, JsonPrimitive(checked(value).let { if (personal(t.projectId)) vault.seal("task", id, field, it) else it }))
        fun set(field: String, value: String?) = put(field, JsonPrimitive(value))
        // The project first: it decides who may see and change the rest.
        set("project_id", t.projectId)
        text("title", t.title)
        text("description", t.description)
        set("parent_id", t.parentId)
        put("priority", JsonPrimitive(t.priority))
        put("due", dueJson(t.due))
        put("labels", buildJsonArray { t.labels.forEach { add(it) } })
        put("position", JsonPrimitive(t.position))
        put("created_at", JsonPrimitive(t.createdAt))
        set("created_by", data().userId)
        put("completed_at", JsonNull)
        put("deleted_at", JsonNull)
        put("estimate_minutes", JsonPrimitive(t.estimateMinutes))
        t.sectionId?.let { set("section_id", it) }
        t.deadline?.let { set("deadline", it) }
        t.start?.let { set("start", it) }
        if (t.evening) put("evening", JsonPrimitive(true)) else t.dayPart?.let { set("day_part", it) }
        t.energy?.let { put("energy", it) }
        t.recurrence?.let { set("recurrence", it) }
    }

    /**
     * Only what nobody else sees is sealed; the others in a shared project do not have the key. If a project's own
     * name is sealed it is not shared, whatever the server says.
     */
    private fun personal(projectId: String?): Boolean {
        val known = data()
        return projectId == null || projectId !in known.shared || known.projects.any { it.id == projectId && it.sealed }
    }

    private fun checked(text: String) = text.also { if (it.toByteArray().size > MAX_SEALED_BYTES) throw ApiError(400, "too_long", "") }

    private suspend fun insert(entity: String, id: String, key: String, at: Long, main: String, fields: Map<String, JsonElement>) {
        fun opId(field: String) = UUID.nameUUIDFromBytes("$key.$field".toByteArray()).toString()
        suspend fun send(ts: Long) = server.write(device, data().cursor, fields.map { (field, value) -> SyncOp(opId(field), entity, id, field, value, ts, device) })
        var answer = send(at)
        // The clock of the watch is wrong; the answer says what time it is.
        if (CLOCK_SKEW in answer.rejected.values && answer.serverTime > 0) answer = send(answer.serverTime)
        if (answer.rejected.isEmpty()) return
        log("Not taken: " + fields.keys.filter { opId(it) in answer.rejected }.map { "$entity.$it ${answer.rejected[opId(it)]}" })
        val reason = answer.rejected[opId(main)] ?: return
        throw ApiError(if (reason == CLOCK_SKEW) 503 else 400, reason, "")
    }
}
