package de.mcdax.opentodowear

import android.content.Context
import android.text.format.DateFormat
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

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

    /** Heading of a day in "Upcoming": short enough for one line, which the round edge cuts off least. */
    fun heading(date: LocalDate, today: LocalDate): String =
        if (date == today.plusDays(1)) context.getString(R.string.tomorrow) + " · " + date.format(pattern("EEE"))
        else date.format(pattern(if (date.year == today.year) "EEEdMMM" else "EEEdMMMy"))

    fun time(time: LocalTime): String =
        // "PM" stays on the line of its time.
        time.format(pattern(if (DateFormat.is24HourFormat(context)) "Hm" else "hm")).replace(' ', '\u00A0')

    fun moment(moment: Moment, today: LocalDate): String =
        listOfNotNull(day(moment.date, today), moment.time?.let(::time)).joinToString(" ")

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
            SignInError.OTHER -> R.string.error_other
        }
    )
}

/** Rows of any list. */
internal fun rows(ref: ListRef, data: Snapshot, clock: Clock): List<Row> = when (ref.kind) {
    ListKind.TODAY -> todayRows(data.tasks, clock, data.userId, data.focusOf(clock.today))
    ListKind.INBOX -> inboxRows(data.tasks)
    ListKind.UPCOMING -> upcomingRows(data.tasks, clock, data.userId)
    ListKind.IMPORTANT -> importantRows(data.tasks, clock, data.userId)
    ListKind.PROJECT -> projectRows(data.tasks, data.sections, ref.id)
    ListKind.LABEL -> labelRows(data.tasks, ref.id)
    ListKind.VIEW -> viewRows(data.tasks, data.viewTasks[ref.id].orEmpty())
}
