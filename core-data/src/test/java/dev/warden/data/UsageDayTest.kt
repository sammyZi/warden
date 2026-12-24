package dev.warden.data

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.util.TimeZone

class UsageDayTest {
    private val zone = TimeZone.getDefault()

    @After fun restore() = TimeZone.setDefault(zone)

    private fun inZone(id: String) = TimeZone.setDefault(TimeZone.getTimeZone(id))

    @Test fun aStoredMidnightKeepsItsDayInAnotherZone() {
        val day = LocalDate.of(2026, 12, 3).toEpochDay()
        inZone("Asia/Kolkata")
        val midnight = UsageStore.startOf(day)
        listOf("Asia/Kolkata", "Europe/London", "Asia/Tokyo", "America/New_York").forEach {
            inZone(it)
            assertEquals(it, day, UsageStore.nearestDay(midnight))
        }
    }

    @Test fun rangesCoverDaysByTheirMidnight() {
        inZone("Europe/London") // clocks change on 2026-10-25
        val day = LocalDate.of(2026, 10, 25).toEpochDay()
        val start = UsageStore.startOf(day)
        assertEquals(day, UsageStore.firstDay(start))
        assertEquals(day + 1, UsageStore.firstDay(start + 1))
        assertEquals(UsageStore.startOf(day + 1), UsageStore.nextDay(start))
        assertEquals(start, UsageStore.dayStart(UsageStore.nextDay(start) - 1))
    }
}
