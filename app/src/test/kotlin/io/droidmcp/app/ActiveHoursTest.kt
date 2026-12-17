package io.droidmcp.app

import com.google.common.truth.Truth.assertThat
import io.droidmcp.app.data.server.ActiveHours
import io.droidmcp.app.data.server.formatWhen
import io.droidmcp.app.data.server.hoursVerdict
import io.droidmcp.app.data.settings.AppSettings
import io.droidmcp.app.feature.home.idleDuration
import io.droidmcp.app.feature.settings.HoursEnd
import io.droidmcp.app.feature.settings.SettingsIntent
import io.droidmcp.app.feature.settings.SettingsState
import io.droidmcp.app.feature.settings.SettingsViewModel
import io.droidmcp.app.feature.settings.activeHoursSummary
import io.droidmcp.app.feature.settings.idleStopLabel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.time.LocalDateTime
import java.util.Locale

/** Active hours and "stop when unused": the schedule maths, the pause, and the Settings controls. */
class ActiveHoursTest {

    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)

    @After fun tearDown() = Dispatchers.resetMain()

    // 2026-12-14 is a Monday.
    private fun at(day: Int, hour: Int, minute: Int = 0) = LocalDateTime.of(2026, 12, 13 + day, hour, minute)

    private val office = ActiveHours(9 * 60, 18 * 60, (1..5).toSet())

    @Test fun `office hours on weekdays`() {
        assertThat(office.allows(at(1, 9))).isTrue()
        assertThat(office.allows(at(1, 17, 59))).isTrue()
        assertThat(office.allows(at(1, 18))).isFalse()
        assertThat(office.allows(at(1, 8, 59))).isFalse()
        assertThat(office.allows(at(6, 12))).isFalse() // Saturday
    }

    @Test fun `overnight hours count as the day they start on`() {
        val nights = ActiveHours(22 * 60, 6 * 60, setOf(5)) // Friday night
        assertThat(nights.allows(at(5, 23))).isTrue()
        assertThat(nights.allows(at(6, 5, 59))).isTrue() // Saturday morning, after Friday
        assertThat(nights.allows(at(6, 6))).isFalse()
        assertThat(nights.allows(at(5, 5))).isFalse() // Friday morning follows Thursday
        assertThat(nights.allows(at(6, 23))).isFalse()
    }

    @Test fun `same start and end is all day`() {
        val weekend = ActiveHours(0, 0, setOf(6, 7))
        assertThat(weekend.allows(at(6, 0))).isTrue()
        assertThat(weekend.allows(at(7, 23, 59))).isTrue()
        assertThat(weekend.allows(at(1, 0))).isFalse()
        assertThat(ActiveHours(0, 0, (1..7).toSet()).nextChange(at(1, 12))).isNull()
    }

    @Test fun `all day from a time other than midnight still changes at midnight`() {
        val weekdays = ActiveHours(540, 540, (1..5).toSet())
        assertThat(weekdays.nextChange(at(5, 12))).isEqualTo(at(6, 0))
        assertThat(weekdays.nextChange(at(6, 10))).isEqualTo(at(8, 0))
    }

    @Test fun `the next change skips days that aren't listed`() {
        assertThat(office.nextChange(at(1, 12))).isEqualTo(at(1, 18))
        assertThat(office.nextChange(at(1, 18))).isEqualTo(at(2, 9))
        // Friday evening: back on Monday.
        assertThat(office.nextChange(at(5, 18, 30))).isEqualTo(at(8, 9))
        assertThat(ActiveHours(9 * 60, 18 * 60, emptySet()).nextChange(at(1, 12))).isNull()
    }

    @Test fun `the pause says when it ends`() {
        assertThat(hoursVerdict(office, at(1, 12))).isNull()
        val evening = hoursVerdict(office, at(1, 20))!!
        assertThat(evening.outsideHours).isTrue()
        assertThat(evening.canServeHere).isFalse()
        assertThat(evening.reason).startsWith("Paused: outside the active hours. Back at ")
        assertThat(hoursVerdict(ActiveHours(0, 0, emptySet()), at(1, 12))!!.reason)
            .isEqualTo("Paused: no days are chosen in the active hours")
        assertThat(formatWhen(at(1, 18), at(1, 12), Locale.UK)).isEqualTo("18:00")
        assertThat(formatWhen(at(2, 9), at(1, 20), Locale.UK)).isEqualTo("Tue 09:00")
    }

    @Test fun `settings keep the hours only while switched on`() {
        assertThat(AppSettings().activeHours()).isNull()
        assertThat(AppSettings(activeHoursEnabled = true).activeHours()).isEqualTo(ActiveHours(9 * 60, 18 * 60, (1..5).toSet()))
    }

    @Test fun `labels for the idle stop and the hours`() {
        assertThat(idleStopLabel(0)).isEqualTo("Never")
        assertThat(idleStopLabel(30)).isEqualTo("After 30 minutes")
        assertThat(idleStopLabel(60)).isEqualTo("After 1 hour")
        assertThat(idleStopLabel(120)).isEqualTo("After 2 hours")
        assertThat(idleDuration(15)).isEqualTo("15 minutes")
        assertThat(idleDuration(60)).isEqualTo("1 hour")
        assertThat(activeHoursSummary(SettingsState(activeFrom = 22 * 60, activeUntil = 6 * 60))).contains("past midnight")
        assertThat(activeHoursSummary(SettingsState(activeDays = emptySet()))).contains("No days")
    }

    @Test fun `Settings edits the hours, days and idle stop`() = runTest(dispatcher) {
        val settings = FakeSettingsStore()
        val vm = SettingsViewModel(settings, FakeServer(), "1.0")
        advanceUntilIdle()
        vm.onIntent(SettingsIntent.SetActiveHours(true))
        vm.onIntent(SettingsIntent.EditTime(HoursEnd.Until))
        vm.onIntent(SettingsIntent.SetTime(17 * 60 + 30))
        vm.onIntent(SettingsIntent.ToggleDay(5))
        vm.onIntent(SettingsIntent.ToggleDay(6))
        vm.onIntent(SettingsIntent.ToggleDay(9))
        vm.onIntent(SettingsIntent.SetIdleStop(30))
        vm.onIntent(SettingsIntent.SetIdleStop(7)) // not a choice
        advanceUntilIdle()
        val s = settings.state.value
        assertThat(s.activeHoursEnabled).isTrue()
        assertThat(s.activeFrom).isEqualTo(9 * 60)
        assertThat(s.activeUntil).isEqualTo(17 * 60 + 30)
        assertThat(s.activeDays).containsExactly(1, 2, 3, 4, 6)
        assertThat(s.idleStopMinutes).isEqualTo(30)
        assertThat(vm.state.value.editingTime).isNull()
        assertThat(vm.state.value.activeUntil).isEqualTo(17 * 60 + 30)
    }
}
