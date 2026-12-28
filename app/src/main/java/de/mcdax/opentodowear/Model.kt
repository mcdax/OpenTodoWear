package de.mcdax.opentodowear

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/*
 * What the watch keeps of an OpenTodo account. Only the fields the app uses; everything else the server sends is
 * ignored, so a newer server does not break the app. Dates stay strings (YYYY-MM-DD) as the server sends them:
 * they sort correctly and an unexpected value does not make a whole list unreadable.
 */

/** For server answers and the files on the watch: unknown fields are ignored, null falls back to the default. */
internal val AppJson = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    explicitNulls = false
    encodeDefaults = false
}

@Serializable
data class Due(val date: String, val time: String? = null, val tz: String? = null)

@Serializable
data class Task(
    val id: String,
    val title: String = "",
    val description: String = "",
    @SerialName("project_id") val projectId: String? = null,
    @SerialName("section_id") val sectionId: String? = null,
    @SerialName("parent_id") val parentId: String? = null,
    /** 1 (highest) to 4 (none). */
    val priority: Int = 4,
    val due: Due? = null,
    val deadline: String? = null,
    /** "someday", a date before which the task is deferred, or null. */
    val start: String? = null,
    @SerialName("start_time") val startTime: String? = null,
    val evening: Boolean = false,
    val labels: List<String> = emptyList(),
    val recurrence: String? = null,
    val sector: String? = null,
    @SerialName("assignee_id") val assigneeId: String? = null,
    @SerialName("blocked_by") val blockedBy: List<String> = emptyList(),
    val position: Double = 0.0,
    @SerialName("created_at") val createdAt: Long = 0,
    @SerialName("completed_at") val completedAt: Long? = null,
    @SerialName("completed_by") val completedBy: String? = null,
    @SerialName("deleted_at") val deletedAt: Long? = null,
    val skipped: Boolean = false,
    // Not shown on the watch, only handed on from the line a task was added with.
    @SerialName("estimate_minutes") val estimateMinutes: Int? = null,
    @SerialName("day_part") val dayPart: String? = null,
    val energy: JsonElement? = null,
    /** Set once a habit has become second nature; it no longer reminds. */
    @SerialName("habit_graduated_at") val habitGraduatedAt: JsonElement? = null,
    /** Which [description] this is, for the server to tell whether somebody has changed it since. */
    @SerialName("body_version") val bodyVersion: String = "",
    /** A repeating task that is kept as a habit; how it stands is in [Habit]. */
    val habit: Boolean = false,
    /** "avoid" for a habit to break: nothing to tick off, only slips are written down. */
    @SerialName("habit_mode") val habitMode: String = "",
    @SerialName("habit_tiny") val habitTiny: String = "",
    @SerialName("habit_anchor") val habitAnchor: String = "",
    @SerialName("habit_unit") val habitUnit: String = "",
    @SerialName("habit_color") val habitColor: String = "",
    /** Of a closed date of a repeating task: the task and the date. */
    @SerialName("series_id") val seriesId: String? = null,
    @SerialName("occurrence_date") val occurrenceDate: String? = null,
    /** Of a closed date of a habit: only its tiny version was done, or the habit to break was not kept. */
    val tiny: Boolean = false,
    val slipped: Boolean = false,
)

/**
 * When to remind of a task. [kind]: "relative" to its date, before the "deadline", "absolute" at a fixed time, or when
 * somebody "arrive"s at or "leave"s a place, which only the phone can tell. Every field can be changed by itself, so
 * all of them have a default.
 */
@Serializable
data class Reminder(
    val id: String = "",
    @SerialName("task_id") val taskId: String = "",
    val kind: String = RELATIVE,
    /** Minutes from the date or the deadline, before it if negative. */
    @SerialName("offset_minutes") val offset: Int? = null,
    /** Epoch ms. */
    @SerialName("fire_at") val fireAt: Long? = null,
    /** Again every so many minutes until the task is done. */
    @SerialName("repeat_minutes") val repeat: Int? = null,
    @SerialName("dismissed_at") val dismissedAt: Long? = null,
    @SerialName("created_at") val createdAt: Long = 0,
    @SerialName("deleted_at") val deletedAt: Long? = null,
)

@Serializable
data class Comment(
    val id: String = "",
    @SerialName("task_id") val taskId: String = "",
    @SerialName("author_id") val authorId: String = "",
    /** The comment this one answers. */
    @SerialName("parent_id") val parentId: String? = null,
    val body: String = "",
    @SerialName("created_at") val createdAt: Long = 0,
    @SerialName("edited_at") val editedAt: Long? = null,
    @SerialName("deleted_at") val deletedAt: Long? = null,
)

@Serializable
data class Project(
    val id: String,
    val name: String = "",
    val color: String = "",
    val position: Double = 0.0,
    @SerialName("parent_id") val parentId: String? = null,
    val archived: Boolean = false,
    /** Set by the watch: the name arrived encrypted. */
    val sealed: Boolean = false,
)

@Serializable
data class Section(
    val id: String,
    val name: String = "",
    @SerialName("project_id") val projectId: String? = null,
    val position: Double = 0.0,
    @SerialName("archived_at") val archivedAt: Long? = null,
)

@Serializable
data class Label(val id: String, val name: String = "", val color: String = "", val position: Double = 0.0)

/** A saved filter. [kind] "dashboard" has no task list. */
@Serializable
data class SavedView(
    val id: String,
    val name: String = "",
    val query: String = "",
    val kind: String = "",
    val color: String = "",
    val pinned: Boolean = false,
    val position: Double = 0.0,
    // Only for filters the watch evaluates itself, see [tasksOf].
    @SerialName("sort_by") val sortBy: String = "",
    @SerialName("sort_dir") val sortDir: String = "",
    @SerialName("manual_order") val manualOrder: List<String> = emptyList(),
)

/** Preferences of the account that the watch follows; they only exist in the server's change log (see [with]). */
@Serializable
data class AccountPrefs(
    /** "project:<id>,label:<id>,view:<id>", in the user's order. */
    val favourites: String = "",
    /** "HH:MM": until then the previous day is still "today". */
    val dayStart: String = "00:00",
    /** system, mon, sun or sat. */
    val weekStart: String = "system",
    /** The settings of the focus timer by their names in OpenTodo, see [FocusPrefs]. */
    val focus: Map<String, String> = emptyMap(),
    /** "YYYY-MM-DD..YYYY-MM-DD", with " quiet" if nothing should remind on these days. */
    val away: String = "",
    /** Minutes from the date of a new task at which it reminds, for dates with and without a time; "" = not at all. */
    val reminderTimed: String = "",
    val reminderDated: String = "",
    /** "off" hides the habits, then they are tasks like any other. */
    val habits: String = "",
)

/** A completed task or a completed date of a repeating one; [by]: who did it, null = not known. */
@Serializable
data class Done(
    val id: String,
    val at: Long,
    val by: String? = null,
    /** The repeating task it is a date of, that date and how it was closed, see [HabitState]. */
    val series: String = "",
    val day: String = "",
    val state: String = "",
)

/** A change the server turned down, kept until the user has seen it. */
@Serializable
data class Refused(val id: String, val title: String)

/** The last known state of the account. */
@Serializable
data class Snapshot(
    val tasks: List<Task> = emptyList(),
    val projects: List<Project> = emptyList(),
    val sections: List<Section> = emptyList(),
    val labels: List<Label> = emptyList(),
    val views: List<SavedView> = emptyList(),
    /** Completed since the start of last week. */
    val done: List<Done> = emptyList(),
    /** Last result of the saved filters that were opened or are favourites: task ids in the order of the filter. */
    val viewTasks: Map<String, List<String>> = emptyMap(),
    /** Filters without a result, with the part of the query the watch cannot evaluate ("" if it is the whole). */
    val viewProblems: Map<String, String> = emptyMap(),
    val prefs: AccountPrefs = AccountPrefs(),
    val userId: String = "",
    val userName: String = "",
    /** The account leaves open sub-tasks open when their parent is completed. */
    val keepOpenSubtasks: Boolean = false,
    /** End-to-end encrypted account: nothing is loaded or sent without its key, see [SealedBackend]. */
    val encrypted: Boolean = false,
    /** Last complete load, epoch ms; 0 = never. */
    val syncedAt: Long = 0,
    /** The day today's focus was chosen for, and the ids of its tasks, separated by commas. */
    val focusDate: String = "",
    val focus: String = "",
    /** The focus timer as every device of the account sees it, see [FocusRun]. */
    val focusRun: String = "",
    /** The time entry of the timer whose planned end this watch has written down already. */
    val focusClosed: String = "",
    /** Projects with other members. */
    val shared: Set<String> = emptySet(),
    /**
     * Encrypted account: projects with texts that this account's key opened. They are not shared, whatever the server
     * says later, so the list only grows. [personalKey] tells which key that was.
     */
    val personal: Set<String> = emptySet(),
    val personalKey: String = "",
    /** Position in the server's change log for [prefs], the focus and the timer, and when each of them was set. */
    val cursor: Long = 0,
    val generation: String = "",
    val stamps: Map<String, Stamp> = emptyMap(),
    /** Server time minus the time of this watch. */
    val serverOffset: Long = 0,
    /** The latest time stamp seen or used; the next one is greater. */
    val lastStamp: Long = 0,
    /** Tasks whose reminders the server has moved with a new date, with a stamp the watch has not read yet. */
    val movedReminders: Set<String> = emptySet(),
    val refused: List<Refused> = emptyList(),
    /** Provisional ids of tasks added on the watch and the server's ids for them; screens may still hold the former. */
    val moved: Map<String, String> = emptyMap(),
    val reminders: List<Reminder> = emptyList(),
    /** Reminders that were due before the watch knew of any are not made up for; server time, 0 = never loaded. */
    val remindersSince: Long = 0,
    /** The time zone the watch was in at the last sync, "" = never. */
    val zone: String = "",
    /** By reminder: the last time that this watch has reminded of. */
    val reminded: Map<String, Long> = emptyMap(),
    /** Comments of the tasks in [commentsOf], those of a task in the order they are read. */
    val comments: List<Comment> = emptyList(),
    /** The tasks whose comments were loaded, the latest one last. */
    val commentsOf: List<String> = emptyList(),
    /** Names of people in shared projects by their id. */
    val members: Map<String, String> = emptyMap(),
    /** Which fields of the change log were followed when it was read, see [LOG_VERSION]. */
    val logVersion: Int = 0,
    val habits: List<Habit> = emptyList(),
)

/** Something done on the watch that the server does not know yet. */
@Serializable
sealed interface Op {
    val opId: String

    /** Not sent before this time (epoch ms), so that "Undo" can still drop it. */
    val notBefore: Long get() = 0

    /** The same for everything that one "Undo" takes back: a task and the sub-tasks that went with it. */
    val group: String get() = ""

    /**
     * A new task with known fields. [tempId] stands for it until the server has given it an id; [newLabels] are names
     * of labels that may not exist yet. Once [tried], the server may have it although no answer came: it must then be
     * sent again with exactly the same content, and later changes are changes of their own.
     */
    @Serializable
    @SerialName("create")
    data class Create(
        override val opId: String,
        val tempId: String,
        val task: Task,
        val newLabels: List<String> = emptyList(),
        val tried: Boolean = false,
    ) : Op

    /**
     * A new task as one line the server still has to read ("Dentist tomorrow 3pm"), written while offline. The day and
     * time it was written count, in the [zone] it was written in, not those of sending. [task] holds the fields the list it was added to asks for.
     */
    @Serializable
    @SerialName("line")
    data class AddLine(
        override val opId: String,
        val tempId: String,
        val line: String,
        val today: String,
        val now: String,
        val task: Task,
        val zone: String = "",
    ) : Op

    /** Changed fields; those named in [fields] are taken from [task]. [before]: the description that was changed. */
    @Serializable
    @SerialName("patch")
    data class Patch(override val opId: String, val taskId: String, val fields: Set<Field>, val task: Task, val before: String = "") : Op

    /** Completes a task; [date]: the date of a repeating task this was, [at]: when it was ticked off. */
    @Serializable
    @SerialName("complete")
    data class Complete(
        override val opId: String,
        val taskId: String,
        val date: String? = null,
        val at: Long,
        override val notBefore: Long = 0,
        override val group: String = "",
    ) : Op

    /** Moves a repeating task on to its next date without doing it on [date]. */
    /** What was done for a habit on [date]: a [HabitState] or, of one that is counted, the [amount] of the whole day. */
    @Serializable
    @SerialName("habit")
    data class Log(
        override val opId: String,
        val taskId: String,
        val date: String,
        val state: String = "",
        val amount: Double? = null,
        val at: Long = 0,
        override val notBefore: Long = 0,
        override val group: String = "",
    ) : Op

    @Serializable
    @SerialName("skip")
    data class Skip(
        override val opId: String,
        val taskId: String,
        val date: String,
        override val notBefore: Long = 0,
        override val group: String = "",
    ) : Op

    /** Moves a task to the trash. */
    @Serializable
    @SerialName("delete")
    data class Delete(
        override val opId: String,
        val taskId: String,
        override val notBefore: Long = 0,
        override val group: String = "",
    ) : Op

    /** Fields set through the change log; sent twice, it changes nothing. */
    @Serializable
    @SerialName("write")
    data class Write(override val opId: String, val changes: List<SyncOp>) : Op
}

/** Fields the watch can change on an existing task. */
@Serializable
enum class Field {
    DUE, RECURRENCE, DEADLINE, PRIORITY, TITLE, DESCRIPTION, LABELS,

    /** With the section and the parent, which belong to a project. */
    PROJECT,
}
