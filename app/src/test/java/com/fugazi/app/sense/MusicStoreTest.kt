package com.fugazi.app.sense

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate

class MusicStoreTest {

    @Test
    fun weekStartAlwaysReturnsIsoMonday() {
        assertEquals(LocalDate.of(2026, 12, 28), MusicStore.weekStart(LocalDate.of(2026, 12, 28))) // Mon
        assertEquals(LocalDate.of(2026, 12, 28), MusicStore.weekStart(LocalDate.of(2026, 12, 31))) // Thu
        assertEquals(LocalDate.of(2026, 12, 28), MusicStore.weekStart(LocalDate.of(2027, 1, 3)))   // Sun
    }

    @Test
    fun summarizeGroupsCaseInsensitivelyAndRanksTopAndSkipped() {
        val plays = listOf(
            MusicPlay("2026-12-20T10:00:00", "2026-12-20", "Old Song", "Old Artist", playedMs = 180_000L),
            MusicPlay("2026-12-28T09:00:00", "2026-12-28", "Time", "Pink Floyd", "DSOTM", playedMs = 240_000L),
            MusicPlay("2026-12-29T10:00:00", "2026-12-29", "time", "pink floyd", playedMs = 200_000L),
            MusicPlay("2026-12-30T11:00:00", "2026-12-30", "Time", "Pink Floyd", playedMs = 220_000L),
            MusicPlay("2026-12-30T12:00:00", "2026-12-30", "Skip Me", "Artist B", playedMs = 12_000L, skipped = true),
            MusicPlay("2026-12-31T12:00:00", "2026-12-31", "Skip Me", "Artist B", playedMs = 15_000L, skipped = true),
            MusicPlay("2026-12-31T13:00:00", "2026-12-31", "Long Mix", "DJ X", playedMs = 1_800_000L, longForm = true),
        )

        val summary = MusicStore.summarize(plays, LocalDate.of(2026, 12, 28), LocalDate.of(2026, 12, 31))
        assertEquals(6, summary.plays)
        assertEquals(2, summary.skips)
        assertEquals(33, summary.skipRatePct)
        assertEquals(1, summary.longForm)
        assertEquals(3, summary.uniqueSongs)
        assertEquals(2_487_000L, summary.totalPlayedMs)

        assertEquals("Time", summary.topSongs[0].title)
        assertEquals(3, summary.topSongs[0].plays)
        assertEquals(660_000L, summary.topSongs[0].totalPlayedMs)
        assertEquals("DSOTM", summary.topSongs[0].album)

        assertEquals("Skip Me", summary.mostSkipped[0].title)
        assertEquals(2, summary.mostSkipped[0].skips)
    }

    @Test
    fun formatDurationAndTrackTime() {
        assertEquals("45s", MusicStore.formatDuration(45_000L))
        assertEquals("18m", MusicStore.formatDuration(18 * 60_000L))
        assertEquals("2h 14m", MusicStore.formatDuration((2 * 60 + 14) * 60_000L))
        assertEquals("3:05", MusicStore.formatTrackTime(185_000L))
    }
}
