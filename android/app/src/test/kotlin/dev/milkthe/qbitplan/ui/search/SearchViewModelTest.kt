package dev.milkthe.qbitplan.ui.search

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import dev.milkthe.qbitplan.core.model.GroupSelection
import dev.milkthe.qbitplan.core.model.Period
import dev.milkthe.qbitplan.data.FakeEdupageApi
import dev.milkthe.qbitplan.data.InMemoryResponseCache
import dev.milkthe.qbitplan.data.MutableClock
import dev.milkthe.qbitplan.data.SchoolRepository
import dev.milkthe.qbitplan.data.StartDay
import dev.milkthe.qbitplan.data.SyncManager
import dev.milkthe.qbitplan.data.prefs.UserPreferencesRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SearchViewModelTest {

    @get:Rule val tmp = TemporaryFolder()

    private val zone = ZoneId.of("Europe/Warsaw")
    private val clock = MutableClock(LocalDateTime.of(2026, 11, 24, 9, 5).atZone(zone).toInstant(), zone)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val repo = SchoolRepository(FakeEdupageApi(), InMemoryResponseCache(), clock, scope)
    private val sync by lazy { SyncManager(repo, prefs, StartDay(repo, prefs, clock), clock, scope) }
    private lateinit var prefs: UserPreferencesRepository

    private val periods = listOf(
        Period(1, "1", LocalTime.of(8, 0), LocalTime.of(8, 45)),
        Period(2, "2", LocalTime.of(8, 55), LocalTime.of(9, 40)),
        Period(3, "3", LocalTime.of(9, 50), LocalTime.of(10, 35)),
    )

    @Before
    fun setUp() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        prefs = UserPreferencesRepository(PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "test.preferences_pb") })
        repo.refresh(listOf(LocalDate.of(2026, 11, 24)))
        Unit
    }

    @After
    fun tearDown() {
        scope.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun `free rooms are for the running lesson, or the next one during a break`() {
        val tuesday = LocalDate.of(2026, 11, 24)
        assertEquals(FreeRoomsSlot(tuesday, 2, isNow = true), freeRoomsSlot(periods, tuesday.atTime(9, 0)))
        assertEquals(FreeRoomsSlot(tuesday, 3, isNow = true), freeRoomsSlot(periods, tuesday.atTime(9, 45)))
        assertEquals(FreeRoomsSlot(tuesday, 1, isNow = true), freeRoomsSlot(periods, tuesday.atTime(6, 30)))
    }

    @Test
    fun `after school and at the weekend free rooms are for the next school day's first lesson`() {
        val tuesday = LocalDate.of(2026, 11, 24)
        val monday = LocalDate.of(2026, 11, 30)
        assertEquals(FreeRoomsSlot(tuesday.plusDays(1), 1, isNow = false), freeRoomsSlot(periods, tuesday.atTime(10, 35)))
        assertEquals(FreeRoomsSlot(monday, 1, isNow = false), freeRoomsSlot(periods, LocalDate.of(2026, 11, 27).atTime(18, 0)))
        assertEquals(FreeRoomsSlot(monday, 1, isNow = false), freeRoomsSlot(periods, LocalDate.of(2026, 11, 28).atTime(9, 0)))
    }

    @Test
    fun `free rooms on a Saturday are for Monday's first lesson`() {
        clock.now = LocalDateTime.of(2026, 11, 28, 9, 5).atZone(zone).toInstant()
        val state = runBlocking { withTimeout(15_000) { SearchViewModel(repo, prefs, sync, clock).freeRooms.first { !it.loading } } }
        assertEquals(LocalDate.of(2026, 11, 30), state.laterDay)
        val first = runBlocking { repo.timetable.first()!!.value.periods.minBy { it.start }.number }
        assertEquals(first, state.period)
        assertTrue(state.free.isNotEmpty() || state.busy.isNotEmpty())
    }

    @Test
    fun `a teacher's class list highlights no class left from a student profile`() {
        runBlocking {
            prefs.setStudent("-210", "1at", GroupSelection(emptySet()))
            prefs.setTeacher("-1", "AA", "Jan Kowalski")
        }
        val vm = SearchViewModel(repo, prefs, sync, clock)
        val classes = runBlocking { withTimeout(15_000) { vm.results.first { it.classes.isNotEmpty() } }.classes }
        assertTrue(classes.none { it.highlighted })

        runBlocking { prefs.setStudent("-210", "1at", GroupSelection(emptySet())) }
        val student = runBlocking { withTimeout(15_000) { vm.results.first { r -> r.classes.any { it.highlighted } } }.classes }
        assertEquals(listOf("-210"), student.filter { it.highlighted }.map { it.id })
    }
}
