package dev.milkthe.qbitplan.push

import dev.milkthe.qbitplan.core.model.DaySubstitutions
import dev.milkthe.qbitplan.core.schedule.DayPlanner
import dev.milkthe.qbitplan.core.schedule.PlannedLesson
import dev.milkthe.qbitplan.core.schedule.changedLessons
import dev.milkthe.qbitplan.core.schedule.droppedLessons
import dev.milkthe.qbitplan.core.schedule.isSchoolDay
import dev.milkthe.qbitplan.data.Profile
import dev.milkthe.qbitplan.data.RefreshResult
import dev.milkthe.qbitplan.data.SchoolRepository
import dev.milkthe.qbitplan.data.prefs.UserPreferencesRepository
import dev.milkthe.qbitplan.data.resolve
import dev.milkthe.qbitplan.ui.common.LessonItem
import dev.milkthe.qbitplan.ui.common.LessonItemMapper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton

/** A notification line: a lesson of the user's plan that changed, or one that left it ([dropped]). */
data class LessonChange(val lesson: LessonItem, val dropped: Boolean = false)

interface ChangeAlerts {
    /** [changes]: what changed in the user's plan on [date], by period. */
    fun show(date: LocalDate, changes: List<LessonChange>)

    /** The day changed but couldn't be fetched to say how. */
    fun showUnspecified(date: LocalDate)
}

/**
 * Handles a push that [date]'s substitutions changed for the user's class or teacher topic:
 * fetches the day and tells what changed in their own plan (their groups only), by comparing
 * the plan built from the day as last notified with the plan built from the fresh one.
 */
@Singleton
class ChangeNotifier @Inject constructor(
    private val repository: SchoolRepository,
    private val preferences: UserPreferencesRepository,
    private val alerts: ChangeAlerts,
    private val clock: Clock,
) {
    /** [sentAt]: when the worker sent the push; it may arrive much later while the phone sleeps. */
    suspend fun onDayChanged(date: LocalDate, sentAt: Instant = clock.instant()) {
        val prefs = preferences.preferences.first()
        if (!prefs.notificationsEnabled) return
        if (prefs.quietWeekends && !LocalDate.now(clock).isSchoolDay()) return
        val timetable = repository.timetable.first()?.value ?: return alerts.showUnspecified(date)
        val profile = prefs.resolve(timetable) ?: return

        // The day as last notified; else the copy the screens keep, if it predates the change being
        // published; else nothing, so the whole day's changes are news.
        val before = repository.notifiedSubstitutions(date)
            ?: repository.cachedSubstitutions(date)?.takeIf { it.fetchedAt.isBefore(sentAt.minus(DETECTION_LAG)) }?.value
        // FCM gives a high-priority message about 20 s; leave room to post the notification.
        val refreshed = withTimeoutOrNull(FETCH_TIMEOUT_MS) { repository.refreshSubstitutions(date) }
        if (refreshed != RefreshResult.Success) return alerts.showUnspecified(date)
        val after = repository.cachedSubstitutions(date)?.value

        val changes = withContext(Dispatchers.Default) {
            val planner = DayPlanner(timetable)
            fun plan(subs: DaySubstitutions?): List<PlannedLesson> = when (profile) {
                is Profile.Student -> planner.forClass(
                    profile.schoolClass.id, date, subs,
                    groups = profile.groups.takeIf { prefs.onlyMyGroups && !it.isEmpty },
                )
                is Profile.TeacherProfile -> planner.forTeacher(profile.teacher.id, profile.fullName, date, subs)
            }
            val teacherId = (profile as? Profile.TeacherProfile)?.teacher?.id
            val mapper = LessonItemMapper(timetable)
            fun List<PlannedLesson>.items() = mapper.map(this, showClasses = teacherId != null, viewerTeacherId = teacherId)
            val old = plan(before)
            val new = plan(after)
            (changedLessons(old, new).items().map { LessonChange(it) } + droppedLessons(old, new).items().map { LessonChange(it, dropped = true) })
                .sortedBy { it.lesson.periods.first }
        }
        repository.markNotified(date)
        if (changes.isNotEmpty()) alerts.show(date, changes)
    }

    private companion object {
        const val FETCH_TIMEOUT_MS = 12_000L

        /** The worker checks every 5 minutes, so a change can be published up to this long before its push. */
        val DETECTION_LAG: Duration = Duration.ofMinutes(10)
    }
}
