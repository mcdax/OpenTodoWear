package de.mcdax.opentodowear

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/** The server answered with an error; [code] is OpenTodo's stable error code. */
class ApiError(val status: Int, val code: String, message: String, val retryAfter: Long? = null) : Exception(message) {
    /** Worth another try later, unlike a request the server will never accept. */
    val temporary get() = status >= 500 || status == 429 || status == 408
    val signedOut get() = status == 401
    /** Not now, but maybe later. */
    val held get() = held(code)
}

/** Refused only for now: a limit of the account, too much at once, a field an older server does not know yet, or a clock that is wrong. */
internal fun held(reason: String) = reason.startsWith("limit_") || reason in setOf("rate_limited", "unknown_field", CLOCK_SKEW)

/** The address answers, but not like an OpenTodo server. */
class NotOpenTodo : Exception("not an OpenTodo server")

/** What a line typed or spoken by the user means. */
@Serializable
data class Parsed(val title: String = "", val fields: ParsedFields = ParsedFields(), val unmatched: List<JsonElement> = emptyList())

@Serializable
data class ParsedFields(
    val due: Due? = null,
    val priority: Int? = null,
    @SerialName("project_id") val projectId: String? = null,
    val labels: List<ParsedLabel> = emptyList(),
    val recurrence: String? = null,
    val deadline: String? = null,
    val start: String? = null,
    @SerialName("start_time") val startTime: String? = null,
    val evening: Boolean = false,
    @SerialName("day_part") val dayPart: String? = null,
    val energy: JsonElement? = null,
    @SerialName("estimate_minutes") val estimateMinutes: Int? = null,
    /** Web addresses the server took out of the title. */
    val links: List<String> = emptyList(),
    /** See [spokenReminder]. */
    val reminders: List<JsonElement> = emptyList(),
    // The watch cannot set this; it only needs to know that it was in the line.
    @SerialName("spent_minutes") val spentMinutes: Int? = null,
    /** Read on the watch (see [QuickAdd]): the title still has the words about a reminder. */
    @Transient val reminderInTitle: Boolean = false,
)

/** A label in a typed line; without an [id] it does not exist yet. */
@Serializable
data class ParsedLabel(val id: String? = null, val name: String = "")

/** One page of the account's change log. */
data class Changes(
    /** What other devices changed, as far as the watch follows it. */
    val ops: List<SyncOp>,
    val cursor: Long,
    val generation: String,
    val hasMore: Boolean,
    val serverTime: Long = 0,
    /** The latest time stamp of the whole page, also of what is not in [ops]. */
    val newest: Long = 0,
    /** Projects with other members; null if the server did not say. */
    val shared: Set<String>? = null,
)

/** What became of changes that were sent: the ids of those the server did not take, with its reason. */
data class Written(val rejected: Map<String, String> = emptyMap(), val serverTime: Long = 0)

/** [canWrite]: false for an access token that may only read. */
data class Me(val id: String, val name: String, val keepOpenSubtasks: Boolean, val encrypted: Boolean, val canWrite: Boolean = true)

data class RunningEntry(val id: String, val startedAt: Long)

/** A new task. [later]: fields the server does not take at the moment, [lost]: it will never take some of them. */
class Created(val task: Task, val later: List<SyncOp> = emptyList(), val lost: Boolean = false)

/** The server calls the app needs once it is signed in; an interface so that tests can play the server. */
interface Backend {
    suspend fun me(): Me
    suspend fun openTasks(): List<Task>
    /** Also completed ones; the only list of tasks the server gives out for encrypted accounts. */
    suspend fun allTasks(): List<Task>
    suspend fun task(id: String): Task
    /** Also the skipped dates of repeating tasks and the slips of habits, see [Done.state]. */
    suspend fun doneSince(date: String, zone: String): List<Done>
    /** The open habits with their numbers; empty from a server that does not have them yet. */
    suspend fun habits(zone: String): List<Habit>
    /** Writes down how a habit went on [date]: a [state], or the whole [amount] of that day. */
    suspend fun logHabit(id: String, date: String, state: String, amount: Double?, zone: String): Habit
    suspend fun projects(): List<Project>
    suspend fun sections(): List<Section>
    suspend fun labels(): List<Label>
    suspend fun views(): List<SavedView>
    suspend fun viewTasks(id: String): List<Task>
    suspend fun changes(device: String, cursor: Long): Changes
    suspend fun write(device: String, cursor: Long, ops: List<SyncOp>): Written
    suspend fun parse(line: String, today: String, now: String): Parsed
    /** [key]: the same for every attempt, so that a label is not created twice when an answer gets lost. */
    suspend fun createLabel(name: String, key: String): String
    suspend fun create(task: Task, key: String): Created
    /**
     * Returns the new [Task.bodyVersion]. A description is only changed if the server still has the version of [from],
     * else this fails with [BODY_CHANGED].
     */
    suspend fun patch(id: String, fields: Set<Field>, from: Task): String
    suspend fun complete(id: String, at: Long)
    suspend fun completeOccurrence(id: String, date: String, at: Long)
    suspend fun skipOccurrence(id: String, date: String)
    suspend fun delete(id: String)

    /** All of the account's; reminders are personal, also those of tasks in shared projects. */
    suspend fun reminders(): List<Reminder>

    /** Of a task, each one before the answers to it. */
    suspend fun comments(taskId: String): List<Comment>

    /** The names of everybody in a shared project by their id. */
    suspend fun members(projectId: String): Map<String, String>

    /** The account's running time entry. */
    suspend fun runningEntry(): RunningEntry?

    /** How an encrypted account can be unlocked; null if it is not encrypted. */
    suspend fun keySet(): KeySet?
}

/** The server's answer if somebody else has changed the description since. */
internal const val BODY_CHANGED = "body_changed"

private val JSON_TYPE = "application/json".toMediaType()

/** No redirects: a token must never follow one to another address. */
internal val httpClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        // A proxy for the internet cannot reach the own network, and must not see what is sent there unencrypted.
        .proxySelector(object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> =
                if (uri.scheme == "http") listOf(Proxy.NO_PROXY) else getDefault()?.select(uri) ?: listOf(Proxy.NO_PROXY)

            override fun connectFailed(uri: URI, address: SocketAddress, e: IOException) {
                getDefault()?.connectFailed(uri, address, e)
            }
        })
        // The name in the address may look like the home network and still lead elsewhere: checked again where the
        // connection really goes, before anything is sent.
        .addNetworkInterceptor { chain ->
            val address = chain.connection()?.route()?.socketAddress?.address
            if (!chain.request().isHttps && (address == null || !ownNetwork(address))) throw InsecureConnection()
            chain.proceed(chain.request())
        }
        .build()
}

/** Plain http to a server outside the own network. */
class InsecureConnection : IOException("http is only used in the own network")

/** Private, link-local and loopback addresses, and those of a VPN such as Tailscale (100.64.0.0/10). */
internal fun ownNetwork(address: InetAddress): Boolean {
    if (address.isLoopbackAddress || address.isLinkLocalAddress || address.isSiteLocalAddress) return true
    val b = address.address.map { it.toInt() and 0xff }
    return if (b.size == 4) b[0] == 100 && b[1] in 64..127 else b[0] and 0xfe == 0xfc
}

internal class Answer(val body: JsonElement, val cookie: String?)

/** One request to `<server>/api/v1/<path>`. [auth]: name and value of the header that identifies the account. */
internal suspend fun request(
    server: HttpUrl,
    method: String,
    path: String,
    body: JsonObject? = null,
    auth: Pair<String, String>? = null,
    query: Map<String, String> = emptyMap(),
    headers: Map<String, String> = emptyMap(),
): Answer = runInterruptible(Dispatchers.IO) {
    val url = server.newBuilder().addPathSegments("api/v1/$path").apply {
        query.forEach { (k, v) -> addQueryParameter(k, v) }
    }.build()
    val payload = body?.toString()?.toRequestBody(JSON_TYPE)
        ?: if (method == "POST" || method == "PATCH") "{}".toRequestBody(JSON_TYPE) else null
    val request = Request.Builder().url(url).method(method, payload)
        // The server reads dates in the language of the watch ("morgen", "tomorrow").
        .header("Accept-Language", Locale.getDefault().toLanguageTag())
        .header("Accept", "application/json")
        .apply {
            auth?.let { header(it.first, it.second) }
            headers.forEach { (k, v) -> header(k, v) }
        }
        .build()
    httpClient.newCall(request).execute().use { res ->
        val text = res.body.string()
        val json = runCatching { AppJson.parseToJsonElement(text) }.getOrNull()
        if (!res.isSuccessful) {
            val error = (json as? JsonObject)?.get("error") as? JsonObject
            // A proxy or another web server: no OpenTodo error in the body.
            val code = (error?.get("code") as? JsonPrimitive)?.contentOrNull
            if (code == null && res.code < 500 && res.code != 429) throw NotOpenTodo()
            throw ApiError(
                res.code, code ?: "http_${res.code}", (error?.get("message") as? JsonPrimitive)?.contentOrNull ?: "HTTP ${res.code}",
                res.header("Retry-After")?.toLongOrNull(),
            )
        }
        if (text.isNotEmpty() && json == null) throw NotOpenTodo()
        val cookie = res.headers("Set-Cookie").firstOrNull { it.startsWith("opentodo_session=") }?.substringBefore(';')
        Answer(json ?: JsonNull, cookie)
    }
}

/** Decodes a list item by item: one record this version cannot read must not hide all the others. */
internal inline fun <reified T> items(answer: JsonElement, name: String): List<T> {
    val list = (answer as? JsonObject)?.get(name) as? JsonArray ?: throw NotOpenTodo()
    return list.mapNotNull { runCatching { AppJson.decodeFromJsonElement<T>(it) }.getOrNull() }
}

class Api(private val access: Access) : Backend {
    constructor(server: HttpUrl, token: String) : this(Access(Account(server, email = "", token, tokenId = "", userId = "")))

    private suspend fun call(
        method: String,
        path: String,
        body: JsonObject? = null,
        query: Map<String, String> = emptyMap(),
        headers: Map<String, String> = emptyMap(),
    ): JsonElement {
        suspend fun send(token: String) =
            request(access.account.server, method, path, body, "Authorization" to "Bearer $token", query, headers).body
        val token = access.token()
        return try {
            send(token)
        } catch (e: ApiError) {
            // Ended before its time, or renewed while this was on its way.
            if (!e.signedOut || !access.renews) throw e
            send(access.renew(token))
        }
    }

    override suspend fun me(): Me {
        val me = call("GET", "me") as? JsonObject ?: throw NotOpenTodo()
        val user = me["user"] as? JsonObject ?: throw NotOpenTodo()
        val auth = me["auth"] as? JsonObject
        return Me(
            // Without it nobody could tell whose tasks are stored on the watch.
            id = user.text("id")?.takeIf { it.isNotBlank() } ?: throw NotOpenTodo(),
            name = user.text("name").orEmpty().ifBlank { user.text("email").orEmpty() },
            keepOpenSubtasks = me.text("keep_open_subtasks") == "true",
            encrypted = (me["encryption"] as? JsonObject)?.text("enabled") == "true",
            // Tokens for assistants, workspaces and reading lack parts of the API that the app cannot do without.
            canWrite = (auth?.text("scope") ?: "full") in setOf("full", "admin", "app") && !access.account.token.startsWith("otw_"),
        )
    }

    override suspend fun openTasks(): List<Task> =
        items(call("POST", "tasks/query", buildJsonObject { put("query", "open") }), "tasks")

    override suspend fun allTasks(): List<Task> = items(call("GET", "tasks"), "tasks")

    override suspend fun task(id: String): Task = AppJson.decodeFromJsonElement(call("GET", "tasks/$id"))

    override suspend fun doneSince(date: String, zone: String): List<Done> =
        items<Task>(call("GET", "tasks", query = mapOf("completed_after" to date, "timezone" to zone)), "tasks")
            .filter { it.deletedAt == null }
            .mapNotNull { t ->
                val state = when {
                    t.skipped -> HabitState.SKIPPED
                    t.slipped -> HabitState.SLIPPED
                    t.tiny -> HabitState.TINY
                    else -> HabitState.DONE
                }
                t.completedAt?.let { Done(t.id, it, t.completedBy ?: t.assigneeId, t.seriesId.orEmpty(), t.occurrenceDate.orEmpty(), state) }
            }

    override suspend fun habits(zone: String): List<Habit> {
        val answer = try {
            call("GET", "habits", query = mapOf("timezone" to zone))
        } catch (e: ApiError) {
            if (e.status != 404) throw e
            return emptyList()
        } catch (_: NotOpenTodo) {
            // The page of the web app, which an older server answers with where it knows nothing.
            return emptyList()
        }
        val today = (answer as? JsonObject)?.text("today").orEmpty()
        return items<Habit>(answer, "habits").map { it.copy(day = today) }
    }

    override suspend fun logHabit(id: String, date: String, state: String, amount: Double?, zone: String): Habit {
        val answer = call("POST", "habits/$id/log", buildJsonObject {
            put("date", date)
            if (amount != null) put("set_amount", amount) else put("state", state)
            put("timezone", zone)
        })
        return AppJson.decodeFromJsonElement((answer as? JsonObject)?.get("habit") ?: throw NotOpenTodo())
    }

    override suspend fun projects(): List<Project> = items(call("GET", "projects"), "projects")
    override suspend fun sections(): List<Section> = items(call("GET", "sections"), "sections")
    override suspend fun labels(): List<Label> = items(call("GET", "labels"), "labels")
    override suspend fun views(): List<SavedView> = items(call("GET", "views"), "views")
    override suspend fun viewTasks(id: String): List<Task> = items(call("GET", "views/$id/tasks"), "tasks")

    override suspend fun changes(device: String, cursor: Long): Changes {
        val page = call("POST", "sync", syncBody(device, cursor, emptyList(), "latest_docs")) as? JsonObject ?: throw NotOpenTodo()
        return readChanges(page)
    }

    override suspend fun write(device: String, cursor: Long, ops: List<SyncOp>): Written {
        val body = syncBody(device, cursor, ops, "push_only", "clock_skew", "invalid_ops")
        return readWritten(call("POST", "sync", body) as? JsonObject ?: throw NotOpenTodo())
    }

    override suspend fun parse(line: String, today: String, now: String): Parsed =
        AppJson.decodeFromJsonElement(call("POST", "quick-add/parse", buildJsonObject {
            put("line", line)
            put("today", today)
            put("now", now)
        }))

    override suspend fun createLabel(name: String, key: String): String {
        val body = buildJsonObject { put("name", name) }
        val answer = call("POST", "labels", body, headers = mapOf("Idempotency-Key" to key)) as? JsonObject
        return answer?.text("id") ?: (answer?.get("label") as? JsonObject)?.text("id") ?: throw NotOpenTodo()
    }

    override suspend fun create(task: Task, key: String): Created {
        val answer = call("POST", "tasks", createBody(task), headers = mapOf("Idempotency-Key" to key))
        return Created(AppJson.decodeFromJsonElement(answer))
    }

    override suspend fun patch(id: String, fields: Set<Field>, from: Task): String {
        val version = from.bodyVersion.takeIf { Field.DESCRIPTION in fields && it.isNotEmpty() }
        val answer = call("PATCH", "tasks/$id", patchBody(fields, from), headers = version?.let { mapOf("If-Match" to "\"$it\"") }.orEmpty())
        return (answer as? JsonObject)?.text("body_version").orEmpty()
    }

    override suspend fun complete(id: String, at: Long) {
        call("PATCH", "tasks/$id", buildJsonObject { put("completed_at", at) })
    }

    override suspend fun completeOccurrence(id: String, date: String, at: Long) {
        call("POST", "tasks/$id/occurrences/$date/complete", buildJsonObject { put("completed_at", at) })
    }

    override suspend fun skipOccurrence(id: String, date: String) {
        call("POST", "tasks/$id/occurrences/$date/skip")
    }

    override suspend fun delete(id: String) {
        call("DELETE", "tasks/$id")
    }

    override suspend fun reminders(): List<Reminder> = items(call("GET", "reminders"), "reminders")
    override suspend fun comments(taskId: String): List<Comment> = items(call("GET", "tasks/$taskId/comments"), "comments")
    override suspend fun members(projectId: String): Map<String, String> = readMembers(call("GET", "projects/$projectId/members"))

    override suspend fun runningEntry(): RunningEntry? = readRunning(call("GET", "time-entries/running"))

    override suspend fun keySet(): KeySet? = try {
        val keys = (call("GET", "encryption/keys") as? JsonObject)?.get("keys") as? JsonObject ?: throw NotOpenTodo()
        AppJson.decodeFromJsonElement<KeySet>(keys)
    } catch (e: ApiError) {
        if (e.code != "encryption_disabled") throw e
        null
    }

    /** Ends the access of this watch on the server. */
    suspend fun deleteToken(id: String) {
        call("DELETE", "tokens/$id")
    }
}

internal fun JsonObject.text(name: String): String? = (get(name) as? JsonPrimitive)?.contentOrNull

internal fun JsonObject.long(name: String): Long? = (get(name) as? JsonPrimitive)?.longOrNull

internal fun JsonObject.isNull(name: String): Boolean = (get(name) ?: JsonNull) is JsonNull

private fun syncBody(device: String, cursor: Long, ops: List<SyncOp>, vararg features: String) = buildJsonObject {
    put("device", device)
    put("cursor", cursor)
    put("ops", AppJson.encodeToJsonElement(ListSerializer(SyncOp.serializer()), ops))
    // The server needs it to move reminders along with a date that has no time zone of its own.
    put("tzOffset", TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60_000)
    putJsonArray("features") { features.forEach { add(it) } }
}

internal fun readChanges(page: JsonObject): Changes {
    val ops = page["ops"] as? JsonArray ?: JsonArray(emptyList())
    return Changes(
        ops.mapNotNull { op ->
            val o = op as? JsonObject ?: return@mapNotNull null
            if (!followed(o.text("entity").orEmpty(), o.text("entityId").orEmpty(), o.text("field").orEmpty())) return@mapNotNull null
            runCatching { AppJson.decodeFromJsonElement<SyncOp>(o) }.getOrNull()
        },
        cursor = page.long("cursor") ?: throw NotOpenTodo(),
        generation = page.text("generation").orEmpty(),
        hasMore = page.text("hasMore") == "true",
        serverTime = page.long("serverTime") ?: 0,
        newest = ops.maxOfOrNull { (it as? JsonObject)?.long("ts") ?: 0 } ?: 0,
        shared = (page["memberships"] as? JsonArray)?.mapNotNullTo(LinkedHashSet()) { (it as? JsonObject)?.text("projectId") },
    )
}

/** Unlike tasks, time entries have names in camel case. */
internal fun readRunning(answer: JsonElement): RunningEntry? {
    val entry = (answer as? JsonObject)?.get("entry") as? JsonObject ?: return null
    return RunningEntry(entry.text("id") ?: return null, entry.long("startedAt") ?: return null)
}

internal fun readMembers(answer: JsonElement): Map<String, String> =
    ((answer as? JsonObject)?.get("members") as? JsonArray).orEmpty().mapNotNull { m ->
        val o = m as? JsonObject
        o?.text("userId")?.let { it to o.text("name").orEmpty().ifBlank { o.text("email").orEmpty() } }
    }.toMap()

internal fun readWritten(answer: JsonObject): Written {
    // Without this the server did not understand the request; the changes must then stay in the queue.
    if ("applied" !in answer) throw NotOpenTodo()
    val rejected = (answer["rejected"] as? JsonArray).orEmpty().mapNotNull { r ->
        val o = r as? JsonObject
        o?.text("id")?.let { it to o.text("reason").orEmpty() }
    }
    return Written(rejected.toMap(), answer.long("serverTime") ?: 0)
}

internal fun dueJson(due: Due?): JsonElement = if (due == null) JsonNull else buildJsonObject {
    put("date", due.date)
    due.time?.let { put("time", it) }
    due.tz?.let { put("tz", it) }
}

internal fun createBody(t: Task): JsonObject = buildJsonObject {
    put("title", t.title)
    if (t.description.isNotEmpty()) put("description", t.description)
    t.projectId?.let { put("project_id", it) }
    t.sectionId?.let { put("section_id", it) }
    t.parentId?.let { put("parent_id", it) }
    if (t.priority != NO_PRIORITY) put("priority", t.priority)
    if (t.due != null) put("due", dueJson(t.due))
    t.deadline?.let { put("deadline", it) }
    t.recurrence?.let { put("recurrence", it) }
    t.start?.let { put("start", it) }
    t.startTime?.let { put("start_time", it) }
    if (t.evening) put("evening", true)
    t.dayPart?.let { put("day_part", it) }
    t.energy?.let { put("energy", it) }
    t.estimateMinutes?.let { put("estimate_minutes", it) }
    if (t.labels.isNotEmpty()) put("labels", buildJsonArray { t.labels.forEach { add(it) } })
}

internal fun patchBody(fields: Set<Field>, from: Task): JsonObject = buildJsonObject {
    if (Field.DUE in fields) put("due", dueJson(from.due))
    if (Field.RECURRENCE in fields) put("recurrence", from.recurrence)
    if (Field.DEADLINE in fields) put("deadline", from.deadline)
    if (Field.PRIORITY in fields) put("priority", from.priority)
    if (Field.TITLE in fields) put("title", from.title)
    if (Field.DESCRIPTION in fields) put("description", from.description)
    if (Field.LABELS in fields) put("labels", buildJsonArray { from.labels.forEach { add(it) } })
    if (Field.PROJECT in fields) {
        put("project_id", from.projectId)
        put("section_id", from.sectionId)
        put("parent_id", from.parentId)
    }
}

/** Why an address cannot be used. */
enum class AddressProblem { INVALID, INSECURE }

/**
 * The server address as typed: without a scheme it is https. Plain http sends the password and the token readable
 * for everyone on the way, so it is only accepted for a server in the own network.
 */
internal fun serverAddress(input: String): Result<HttpUrl> {
    val text = input.trim().trimEnd('/')
    val full = if ("://" in text) text else "https://$text"
    val url = full.toHttpUrlOrNull()?.takeIf { it.host.isNotEmpty() && it.username.isEmpty() && it.query == null }
        ?: return Result.failure(AddressException(AddressProblem.INVALID))
    if (!url.isHttps && !localHost(url.host)) return Result.failure(AddressException(AddressProblem.INSECURE))
    return Result.success(url)
}

class AddressException(val problem: AddressProblem) : Exception(problem.name)

/** An address that does not leave the own network. */
internal fun localHost(host: String): Boolean {
    val parts = host.split('.').map { it.toIntOrNull() }
    if (parts.size == 4 && parts.all { it != null && it in 0..255 }) {
        val (a, b) = parts.map { it!! }
        return a == 10 || a == 127 || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 169 && b == 254) || (a == 100 && b in 64..127)
    }
    if (':' in host) return host == "::1" || host.startsWith("fd") || host.startsWith("fc") || host.startsWith("fe80")
    return '.' !in host || host.substringAfterLast('.') in setOf("local", "lan", "home", "internal", "localhost") || host.endsWith(".home.arpa")
}

internal val Throwable.offline get() = this is IOException
