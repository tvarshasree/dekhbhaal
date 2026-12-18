package com.dekhbhaal.app.shed.ui

import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class ShedTimeFormatTest {
    private fun ms(iso: String) = Instant.parse(iso).toEpochMilli()
    private fun format(iso: String) =
        formatTime(ms(iso), nowMs = ms("2026-12-18T12:00:00Z"), zone = ZoneOffset.UTC, locale = Locale.ENGLISH)

    @Test
    fun todayShowsOnlyTheTime() = assertEquals("09:05", format("2026-12-18T09:05:00Z"))

    @Test
    fun anEarlierDayShowsTheDateToo() = assertEquals("17 Dec, 09:05", format("2026-12-17T09:05:00Z"))
}
