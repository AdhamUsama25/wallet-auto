package app.walletauto

import java.time.LocalDate
import java.time.ZoneId
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import org.junit.Assert.assertEquals
import org.junit.Test

class FiltersTest {
    private val cairo = ZoneId.of("Africa/Cairo")

    @Test
    fun `both end days are included completely`() {
        val times = timesOf(LocalDate.parse("2026-12-03"), LocalDate.parse("2026-12-05"), cairo)
        assertEquals("2026-12-03T00:00+02:00[Africa/Cairo]", times.first.at(cairo).toString())
        assertEquals("2026-12-05T23:59:59.999+02:00[Africa/Cairo]", times.last.at(cairo).toString())
    }

    /** In Egypt the clocks go from 0:00 to 1:00 in April, so the day starts at 1:00, and back from 24:00 to 23:00 in October. */
    @Test
    fun `days when the clocks change are complete and do not overlap`() {
        for ((day, hours) in listOf("2026-04-24" to 23, "2026-10-29" to 25, "2026-12-03" to 24)) {
            val date = LocalDate.parse(day)
            val times = timesOf(date, date, cairo)
            assertEquals(day, hours.hours, (times.last - times.first + 1).milliseconds)
            for (time in listOf(times.first, times.last)) assertEquals(date, time.at(cairo).toLocalDate())
            assertEquals(times.first - 1, timesOf(date.minusDays(1), date.minusDays(1), cairo).last)
            assertEquals(times.last + 1, timesOf(date.plusDays(1), date.plusDays(1), cairo).first)
        }
    }
}
