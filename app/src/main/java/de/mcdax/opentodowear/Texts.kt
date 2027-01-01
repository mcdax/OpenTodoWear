package de.mcdax.opentodowear

import android.content.Context
import android.text.format.DateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

/** How far a habit is where there is no room for words: "2/8" today, or "1/3" of its week or month. */
internal fun shortCount(habit: Habit, locale: Locale): String? = when {
    habit.counted -> amountText(habit.amount, locale) + "/" + amountText(habit.goal, locale)
    habit.target > 0 -> "${habit.kept}/${habit.target}"
    else -> null
}

/** Words for dates and lists, for screens, tiles and complications alike. */
internal class Texts(private val context: Context) {
    private val locale: Locale = context.resources.configuration.locales[0]

    private fun pattern(skeleton: String) =
        DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, skeleton), locale)

    /** "Today", "Tomorrow", a weekday within the coming week, otherwise the date. */
    fun day(date: LocalDate, today: LocalDate): String = when (date) {
        today -> context.getString(R.string.today)
        today.plusDays(1) -> context.getString(R.string.tomorrow)
        today.minusDays(1) -> context.getString(R.string.yesterday)
        else -> when {
            date > today && date < today.plusDays(7) -> date.dayOfWeek.getDisplayName(TextStyle.FULL_STANDALONE, locale)
            date.year == today.year -> date.format(pattern("dMMM"))
            else -> date.format(pattern("dMMMy"))
        }
    }

    /** What was written down for a habit, unless it is simply done or open. */
    fun habitState(habit: Habit): String? = when (habit.state) {
        HabitState.TINY -> context.getString(R.string.tiny_version)
        HabitState.SKIPPED -> context.getString(R.string.skipped)
        HabitState.SLIPPED -> context.getString(R.string.slipped)
        else -> null
    }

    fun habitTime(habit: Habit): String? = runCatching { LocalTime.parse(habit.time) }.getOrNull()?.let(::time)

    /** "2 of 8 glasses" today, or "1 of 3 this week". */
    fun habitCount(habit: Habit): String? = when {
        habit.counted -> context.getString(R.string.x_of_y, amountText(habit.amount, locale), "${amountText(habit.goal, locale)} ${habit.text.unit}".trim())
        habit.target > 0 -> context.getString(if (habit.period == "month") R.string.x_of_y_month else R.string.x_of_y_week, habit.kept, habit.target)
        else -> null
    }

    fun shortCount(habit: Habit): String? = shortCount(habit, locale)

    /** [length] of a streak: in days, or in weeks or months for a habit with a target in each of them. */
    fun streak(habit: Habit, length: Int): String =
        if (habit.target > 0) amountText(length.toDouble(), locale) else context.resources.getQuantityString(R.plurals.n_days, length, length)

    /** Heading of a day in "Upcoming": short enough for one line, which the round edge cuts off least. */
    fun heading(date: LocalDate, today: LocalDate): String =
        if (date == today.plusDays(1)) context.getString(R.string.tomorrow) + " · " + date.format(pattern("EEE"))
        else date.format(pattern(if (date.year == today.year) "EEEdMMM" else "EEEdMMMy"))

    fun time(time: LocalTime): String =
        // "PM" stays on the line of its time.
        time.format(pattern(if (DateFormat.is24HourFormat(context)) "Hm" else "hm")).replace(' ', '\u00A0')

    fun moment(moment: Moment, today: LocalDate): String =
        listOfNotNull(day(moment.date, today), moment.time?.let(::time)).joinToString(" ")

    /** A moment in epoch ms. */
    fun moment(at: Long, clock: Clock): String =
        Instant.ofEpochMilli(at).atZone(clock.zone).toLocalDateTime().let { moment(Moment(it.toLocalDate(), it.toLocalTime()), clock.today) }

    /** What a reminder of [task] depends on: "30 min before". */
    fun reminder(reminder: Reminder, task: Task): String {
        val offset = reminder.offset ?: 0
        val deadline = reminder.kind == DEADLINE
        return when {
            reminder.atPlace -> context.getString(R.string.reminder_place)
            reminder.kind == ABSOLUTE -> context.getString(R.string.reminder_fixed)
            offset < 0 -> context.getString(if (deadline) R.string.reminder_before_deadline else R.string.reminder_before, span(-offset))
            offset > 0 -> context.getString(if (deadline) R.string.reminder_after_deadline else R.string.reminder_after, span(offset))
            deadline -> context.getString(R.string.reminder_deadline)
            else -> context.getString(if (task.due?.time != null) R.string.reminder_at_time else R.string.reminder_on_day)
        }
    }

    /** A fixed time says more than that it is one. */
    fun named(reminder: Reminder, task: Task, clock: Clock): String =
        reminder.takeIf { it.kind == ABSOLUTE }?.at(task, clock)?.let { moment(it, clock) } ?: reminder(reminder, task)

    /** The value of the row that leads to the [reminders] of [task]; null without any. */
    fun reminders(reminders: List<Reminder>, task: Task, clock: Clock): String? {
        if (reminders.isEmpty()) return null
        val what = reminders.singleOrNull()?.let { named(it, task, clock) } ?: reminders.size.toString()
        return if (reminders.all { it.over(task, clock) }) "$what · ${context.getString(R.string.reminder_over)}" else what
    }

    /** When a reminder goes off, or that this is over. */
    fun due(reminder: Reminder, task: Task, clock: Clock): String? = reminder.at(task, clock)?.let {
        if (reminder.over(task, clock)) "${moment(it, clock)} · ${context.getString(R.string.reminder_over)}" else moment(it, clock)
    }

    private fun span(minutes: Int): String = when {
        minutes % (24 * 60) == 0 -> (minutes / (24 * 60)).let { context.resources.getQuantityString(R.plurals.n_days, it, it) }
        minutes % 60 == 0 -> (minutes / 60).let { context.resources.getQuantityString(R.plurals.n_hours, it, it) }
        else -> context.getString(R.string.minutes, minutes)
    }

    fun title(ref: ListRef, data: Snapshot): String = when (ref.kind) {
        ListKind.TODAY -> context.getString(R.string.today)
        ListKind.INBOX -> context.getString(R.string.inbox)
        ListKind.UPCOMING -> context.getString(R.string.upcoming)
        ListKind.IMPORTANT -> context.getString(R.string.important)
        ListKind.PROJECT -> data.projects.firstOrNull { it.id == ref.id }?.name.orEmpty()
        ListKind.LABEL -> data.labels.firstOrNull { it.id == ref.id }?.name.orEmpty()
        ListKind.VIEW -> data.views.firstOrNull { it.id == ref.id }?.name.orEmpty()
    }

    fun title(title: Title, today: LocalDate): String = when (title) {
        Title.Focus -> context.getString(R.string.focus_today)
        Title.Overdue -> context.getString(R.string.overdue)
        Title.Today -> context.getString(R.string.today)
        Title.Evening -> context.getString(R.string.evening)
        Title.Waiting -> context.getString(R.string.waiting)
        is Title.Day -> heading(title.date, today)
        is Title.Text -> title.text
    }

    fun priority(priority: Int): String =
        if (priority in 1..3) context.getString(R.string.priority_n, priority) else context.getString(R.string.priority_none)

    fun tasks(count: Int): String = context.resources.getQuantityString(R.plurals.tasks, count, count)

    fun error(error: SignInError): String = context.getString(
        when (error) {
            SignInError.ADDRESS -> R.string.error_address
            SignInError.INSECURE -> R.string.error_insecure
            SignInError.OFFLINE -> R.string.error_offline
            SignInError.NOT_OPENTODO -> R.string.error_not_opentodo
            SignInError.CREDENTIALS -> R.string.error_credentials
            SignInError.CODE -> R.string.error_code
            SignInError.LOCKED -> R.string.error_locked
            SignInError.TOKEN -> R.string.error_token
            SignInError.READ_ONLY -> R.string.error_read_only
            SignInError.STORAGE -> R.string.not_saved
            SignInError.PASSPHRASE -> R.string.error_passphrase
            SignInError.KEY_SET -> R.string.error_key_set
            SignInError.REFUSED -> R.string.error_refused
            SignInError.EXPIRED -> R.string.phone_expired
            SignInError.LIMITED -> R.string.error_limited
            SignInError.DEMO -> R.string.error_demo
            SignInError.OTHER -> R.string.error_other
        }
    )
}

/** Rows of any list. */
internal fun rows(ref: ListRef, data: Snapshot, clock: Clock): List<Row> = when (ref.kind) {
    ListKind.TODAY -> todayRows(data.tasks, clock, data.userId, data.focusOf(clock.today), data.habitIds)
    ListKind.INBOX -> inboxRows(data.tasks)
    ListKind.UPCOMING -> upcomingRows(data.tasks, clock, data.userId)
    ListKind.IMPORTANT -> importantRows(data.tasks, clock, data.userId)
    ListKind.PROJECT -> projectRows(data.tasks, data.sections, ref.id)
    ListKind.LABEL -> labelRows(data.tasks, ref.id)
    ListKind.VIEW -> viewRows(data.tasks, data.viewTasks[ref.id].orEmpty())
}
