package com.fugazi.app.sense

import android.content.Context
import com.fugazi.app.journal.JournalStore
import com.fugazi.app.journal.nowStamp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import java.io.File
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters
import java.util.concurrent.Executors

/**
 * One listened track (song, podcast, mix), appended to journal/music.jsonl when the track
 * changes, repeats, or the media session ends. Lives inside journal/ so DriveSync backs it up.
 */
@Serializable
data class MusicPlay(
    val t: String,
    /** yyyy-MM-dd when playback of this track started. */
    val date: String,
    val title: String,
    val artist: String = "",
    val album: String = "",
    val app: String = "",
    val durationMs: Long = 0L,
    /** Actual accumulated time spent in STATE_PLAYING (excludes pauses). */
    val playedMs: Long = 0L,
    val skipped: Boolean = false,
    val longForm: Boolean = false,
)

data class SongStats(
    val title: String,
    val artist: String,
    val album: String,
    val plays: Int,
    val skips: Int,
    val totalPlayedMs: Long,
    val lastPlayed: String,
)

data class MusicSummary(
    val plays: Int,
    val skips: Int,
    val longForm: Int,
    val totalPlayedMs: Long,
    val uniqueSongs: Int,
    val topSongs: List<SongStats>,
    val mostSkipped: List<SongStats>,
) {
    val skipRatePct: Int get() = if (plays == 0) 0 else (skips * 100) / plays
}

/**
 * Append-only store for listened tracks: journal/music.jsonl.
 * Writes happen on a dedicated single-thread executor so MediaController callbacks stay non-blocking.
 */
object MusicStore {
    private val io = Executors.newSingleThreadExecutor()
    private val lock = Any()
    private lateinit var file: File
    private val _plays = MutableStateFlow<List<MusicPlay>>(emptyList())
    val plays: StateFlow<List<MusicPlay>> = _plays

    fun init(ctx: Context) {
        synchronized(lock) {
            if (::file.isInitialized) return
            file = File(File(ctx.filesDir, "journal").apply { mkdirs() }, "music.jsonl")
            _plays.value = if (file.exists()) {
                file.readLines().filter { it.isNotBlank() }.mapNotNull {
                    runCatching { JournalStore.json.decodeFromString(MusicPlay.serializer(), it) }.getOrNull()
                }
            } else emptyList()
        }
    }

    fun record(ctx: Context, play: MusicPlay) {
        init(ctx)
        if (play.title.isBlank()) return
        val line = JournalStore.json.encodeToString(MusicPlay.serializer(), play) + "\n"
        io.execute {
            synchronized(lock) {
                runCatching { file.appendText(line) }
                _plays.value = _plays.value + play
            }
        }
    }

    fun exportText(): String = synchronized(lock) {
        if (::file.isInitialized && file.exists()) file.readText() else ""
    }

    /** ISO week start (Monday), matching the Home screen's week numbering. */
    fun weekStart(day: LocalDate): LocalDate =
        day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

    /** Pure aggregation of plays inside [from, to]. */
    fun summarize(
        plays: List<MusicPlay>,
        from: LocalDate,
        to: LocalDate,
        topLimit: Int = 10,
    ): MusicSummary {
        val fromStr = from.toString()
        val toStr = to.toString()
        val inWindow = plays.filter { it.date >= fromStr && it.date <= toStr }
        if (inWindow.isEmpty()) {
            return MusicSummary(0, 0, 0, 0L, 0, emptyList(), emptyList())
        }

        val grouped = inWindow.groupBy { songKey(it.title, it.artist) }
        val stats = grouped.values.map { list ->
            val latest = list.maxBy { it.t }
            val album = list.lastOrNull { it.album.isNotBlank() }?.album.orEmpty()
            SongStats(
                title = latest.title,
                artist = latest.artist,
                album = album,
                plays = list.size,
                skips = list.count { it.skipped },
                totalPlayedMs = list.sumOf { it.playedMs.coerceAtLeast(0L) },
                lastPlayed = latest.t,
            )
        }

        val topSongs = stats
            .sortedWith(compareByDescending<SongStats> { it.plays }.thenByDescending { it.totalPlayedMs }.thenByDescending { it.lastPlayed })
            .take(topLimit)

        val mostSkipped = stats
            .filter { it.skips > 0 }
            .sortedWith(compareByDescending<SongStats> { it.skips }.thenByDescending { it.plays })
            .take(topLimit)

        return MusicSummary(
            plays = inWindow.size,
            skips = inWindow.count { it.skipped },
            longForm = inWindow.count { it.longForm },
            totalPlayedMs = inWindow.sumOf { it.playedMs.coerceAtLeast(0L) },
            uniqueSongs = stats.size,
            topSongs = topSongs,
            mostSkipped = mostSkipped,
        )
    }

    /** Formats a duration in ms as compact human text, e.g. "2h 14m", "18m", or "45s". */
    fun formatDuration(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600
        val mins = (totalSec % 3600) / 60
        val secs = totalSec % 60
        return when {
            hours > 0 -> "${hours}h ${mins}m"
            mins > 0 -> "${mins}m"
            else -> "${secs}s"
        }
    }

    fun formatTrackTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val mins = totalSec / 60
        val secs = totalSec % 60
        return "%d:%02d".format(mins, secs)
    }

    private fun songKey(title: String, artist: String) =
        "${title.trim().lowercase()}|${artist.trim().lowercase()}"

    fun stamp(): String = nowStamp()
}
