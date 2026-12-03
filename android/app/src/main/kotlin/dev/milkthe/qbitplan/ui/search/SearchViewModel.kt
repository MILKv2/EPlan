package dev.milkthe.qbitplan.ui.search

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.milkthe.qbitplan.core.model.Period
import dev.milkthe.qbitplan.core.model.Timetable
import dev.milkthe.qbitplan.core.schedule.BellState
import dev.milkthe.qbitplan.core.schedule.DayPlanner
import dev.milkthe.qbitplan.core.schedule.bellStateAt
import dev.milkthe.qbitplan.core.schedule.isSchoolDay
import dev.milkthe.qbitplan.core.schedule.nextSchoolDay
import dev.milkthe.qbitplan.data.SchoolRepository
import dev.milkthe.qbitplan.data.SyncManager
import dev.milkthe.qbitplan.data.prefs.UserMode
import dev.milkthe.qbitplan.data.prefs.UserPreferencesRepository
import dev.milkthe.qbitplan.ui.common.PolishLocale
import dev.milkthe.qbitplan.ui.common.byFrequency
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import java.time.Clock
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import javax.inject.Inject

enum class SearchTab { TEACHERS, CLASSES, ROOMS, FREE_ROOMS }

enum class DetailKind { TEACHER, CLASS, ROOM }

@Immutable
data class SearchEntry(val id: String, val title: String, val subtitle: String?, val highlighted: Boolean, private val haystack: String) {
    fun matches(query: String) = query.isEmpty() || query in haystack
}

@Immutable
data class SearchIndex(
    val teachers: List<SearchEntry> = emptyList(),
    val classes: List<SearchEntry> = emptyList(),
    val rooms: List<SearchEntry> = emptyList(),
)

@Immutable
data class RoomTile(val room: String, val usedBy: String?, val unavailable: Boolean)

@Immutable
data class FreeRoomsState(
    val loading: Boolean = true,
    val pickedLesson: Boolean = false,
    val lessons: List<Int> = emptyList(),
    val period: Int? = null,
    val start: LocalTime? = null,
    val end: LocalTime? = null,
    val free: List<RoomTile> = emptyList(),
    val busy: List<RoomTile> = emptyList(),
    /** `null` while the rooms are for today; else the school day they are for (after school, at the weekend). */
    val laterDay: LocalDate? = null,
)

/** Where "now" lands in the free-rooms view: [period] of [date]; [isNow] is false once today's lessons are over. */
data class FreeRoomsSlot(val date: LocalDate, val period: Int?, val isNow: Boolean)

/** The running (or next) lesson today; after school and at the weekend, the first lesson of the next school day. */
fun freeRoomsSlot(periods: List<Period>, now: LocalDateTime): FreeRoomsSlot {
    val today = now.toLocalDate()
    if (today.isSchoolDay()) {
        when (val state = bellStateAt(periods, now.toLocalTime())) {
            is BellState.DuringLesson -> return FreeRoomsSlot(today, state.period.number, isNow = true)
            is BellState.Break -> return FreeRoomsSlot(today, state.next.number, isNow = true)
            BellState.AfterSchool -> Unit
        }
    }
    return FreeRoomsSlot(nextSchoolDay(today), periods.minByOrNull { it.start }?.number, isNow = false)
}

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class SearchViewModel @Inject constructor(
    private val repository: SchoolRepository,
    preferences: UserPreferencesRepository,
    private val sync: SyncManager,
    private val clock: Clock,
) : ViewModel() {

    private val tabState = MutableStateFlow(SearchTab.TEACHERS)
    val tab: StateFlow<SearchTab> = tabState.asStateFlow()

    private val queryState = MutableStateFlow("")
    val query: StateFlow<String> = queryState.asStateFlow()

    /** `null` = the lesson running now (or the next one). */
    private val pickedPeriod = MutableStateFlow<Int?>(null)

    private val index: Flow<SearchIndex> = combine(repository.timetable, preferences.preferences) { tt, prefs ->
        tt?.value?.let { buildIndex(it, prefs.classId.takeIf { prefs.mode == UserMode.STUDENT }) } ?: SearchIndex()
    }.distinctUntilChanged().flowOn(Dispatchers.Default)

    val results: StateFlow<SearchIndex> = combine(index, queryState) { idx, q ->
        val needle = q.trim().lowercase(PolishLocale)
        SearchIndex(
            teachers = idx.teachers.filter { it.matches(needle) },
            classes = idx.classes.filter { it.matches(needle) },
            rooms = idx.rooms.filter { it.matches(needle) },
        )
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SearchIndex())

    private val minuteTicks: Flow<LocalDateTime> = flow {
        while (true) {
            emit(LocalDateTime.now(clock))
            delay(60_000)
        }
    }

    private val freeRoomsSlot: Flow<FreeRoomsSlot?> = combine(repository.timetable, minuteTicks) { tt, now ->
        tt?.value?.let { freeRoomsSlot(it.periods, now) }
    }.distinctUntilChanged().onEach { slot -> slot?.let { sync.ensureSubstitutions(it.date) } }

    val freeRooms: StateFlow<FreeRoomsState> = freeRoomsSlot.flatMapLatest { slot ->
        if (slot == null) return@flatMapLatest flowOf(FreeRoomsState(loading = false))
        combine(repository.timetable, repository.substitutions(slot.date), pickedPeriod) { tt, subs, picked ->
            val timetable = tt?.value ?: return@combine FreeRoomsState(loading = false)
            val period = picked ?: slot.period ?: return@combine FreeRoomsState(loading = false)
            val occupancy = DayPlanner(timetable).classroomOccupancy(slot.date, period, subs?.value)
            FreeRoomsState(
                loading = false,
                pickedLesson = picked != null,
                lessons = timetable.periods.map { it.number },
                period = period,
                start = timetable.period(period)?.start,
                end = timetable.period(period)?.end,
                free = occupancy.filter { it.isFree }.map { RoomTile(it.room.short, null, false) },
                busy = occupancy.filterNot { it.isFree }.map { RoomTile(it.room.short, it.classNames.joinToString(", ").ifEmpty { null }, it.unavailable) },
                laterDay = slot.date.takeUnless { slot.isNow },
            )
        }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), FreeRoomsState())

    fun selectTab(value: SearchTab) {
        tabState.value = value
        queryState.value = ""
    }

    fun setQuery(value: String) { queryState.value = value }

    fun pickLesson(period: Int?) { pickedPeriod.value = period }

    private fun buildIndex(tt: Timetable, myClassId: String?): SearchIndex {
        val teachers = tt.teachers.values.map { teacher ->
            val lessons = tt.lessonsForTeacher(teacher.id)
            val subjects = lessons.mapNotNull { tt.subjects[it.subjectId]?.short }.byFrequency()
            val classes = lessons.flatMap { it.classIds }.mapNotNull { tt.classes[it]?.short }.distinct().sorted()
            val subtitle = listOf(subjects.take(4).joinToString(", "), classes.take(6).joinToString(", "))
                .filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { null }
            SearchEntry(teacher.id, teacher.short, subtitle, false, "${teacher.short} ${subtitle.orEmpty()}".lowercase(PolishLocale))
        }.sortedWith(compareBy({ it.title.lowercase(PolishLocale) }, { it.subtitle }))

        val classes = tt.classes.values.map { cls ->
            SearchEntry(cls.id, cls.short, null, cls.id == myClassId, "${cls.short} ${cls.name}".lowercase(PolishLocale))
        }.sortedBy { it.title }

        val usedRooms = tt.lessons.flatMap { it.classroomIds }.toSet()
        val rooms = tt.classrooms.values.filter { it.id in usedRooms }.map { room ->
            SearchEntry(room.id, room.short, null, false, "${room.short} ${room.name}".lowercase(PolishLocale))
        }.sortedBy { it.title }

        return SearchIndex(teachers, classes, rooms)
    }
}
