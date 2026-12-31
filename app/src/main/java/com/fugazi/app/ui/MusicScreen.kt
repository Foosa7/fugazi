package com.fugazi.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fugazi.app.sense.MusicPlay
import com.fugazi.app.sense.MusicStore
import com.fugazi.app.sense.MusicSummary
import com.fugazi.app.sense.SongStats
import java.time.LocalDate
import java.time.format.DateTimeFormatter

private enum class MusicRange(val label: String) {
    THIS_WEEK("This week"),
    TODAY("Today"),
    DAYS_7("7 days"),
    DAYS_30("30 days"),
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MusicScreen(
    hasAccess: Boolean,
    onGrantAccess: () -> Unit,
) {
    val plays by MusicStore.plays.collectAsState()
    val today = LocalDate.now()
    var range by remember { mutableStateOf(MusicRange.THIS_WEEK) }
    val from = when (range) {
        MusicRange.THIS_WEEK -> MusicStore.weekStart(today)
        MusicRange.TODAY -> today
        MusicRange.DAYS_7 -> today.minusDays(6)
        MusicRange.DAYS_30 -> today.minusDays(29)
    }
    val summary = remember(plays, from, today) { MusicStore.summarize(plays, from, today, topLimit = 10) }
    val recent = remember(plays, from, today) {
        val f = from.toString()
        val t = today.toString()
        plays.asSequence().filter { it.date in f..t }.toList().reversed().take(25)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text("Music", style = MaterialTheme.typography.headlineSmall)
            Text(
                when (range) {
                    MusicRange.THIS_WEEK -> "Since ${from.format(SHORT_DAY)} (ISO week)"
                    MusicRange.TODAY -> today.format(SHORT_DAY)
                    MusicRange.DAYS_7 -> "${from.format(SHORT_DAY)} – ${today.format(SHORT_DAY)}"
                    MusicRange.DAYS_30 -> "${from.format(SHORT_DAY)} – ${today.format(SHORT_DAY)}"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(
                modifier = Modifier.padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MusicRange.entries.forEach { r ->
                    FilterChip(
                        selected = range == r,
                        onClick = { range = r },
                        label = { Text(r.label) },
                    )
                }
            }
        }

        if (!hasAccess) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Media access needed", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Grant notification access so fugazi can see active media sessions (Spotify, YouTube Music, etc.) and record songs, skips, and play time.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Button(onClick = onGrantAccess) { Text("Grant media access") }
                    }
                }
            }
        }

        item { SummaryCard(summary) }

        if (summary.plays == 0) {
            item {
                Text(
                    if (hasAccess) "Nothing recorded in this period yet. Play music and it will show up here as tracks change."
                    else "No music history yet.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            item {
                Text(
                    if (range == MusicRange.THIS_WEEK) "Most played this week" else "Most played",
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            itemsIndexed(summary.topSongs, key = { idx, s -> "top:$idx:${s.title}:${s.artist}" }) { idx, song ->
                SongRow(rank = idx + 1, song = song)
            }

            if (summary.mostSkipped.isNotEmpty()) {
                item {
                    HorizontalDivider(Modifier.padding(vertical = 4.dp))
                    Text("Most skipped", style = MaterialTheme.typography.titleMedium)
                }
                items(summary.mostSkipped.take(5), key = { s -> "skip:${s.title}:${s.artist}" }) { song ->
                    SkippedSongRow(song)
                }
            }

            if (recent.isNotEmpty()) {
                item {
                    HorizontalDivider(Modifier.padding(vertical = 4.dp))
                    Text("Recent plays", style = MaterialTheme.typography.titleMedium)
                }
                itemsIndexed(recent, key = { idx, p -> "recent:$idx:${p.t}:${p.title}" }) { _, play ->
                    RecentPlayRow(play)
                }
            }
        }
    }
}

@Composable
private fun SummaryCard(s: MusicSummary) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Stat("Play time", MusicStore.formatDuration(s.totalPlayedMs))
            Stat("Plays", "${s.plays}")
            Stat("Skips", if (s.plays == 0) "0" else "${s.skips} (${s.skipRatePct}%)")
            Stat("Songs", "${s.uniqueSongs}")
        }
        if (s.longForm > 0) {
            Text(
                "${s.longForm} long-form ${if (s.longForm == 1) "play" else "plays"} (20m+)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
            )
        }
    }
}

@Composable
private fun Stat(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun SongRow(rank: Int, song: SongStats) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "$rank",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.width(28.dp),
        )
        Column(Modifier.weight(1f)) {
            Text(song.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val subtitle = listOfNotNull(
                song.artist.takeIf { it.isNotBlank() },
                song.album.takeIf { it.isNotBlank() },
            ).joinToString(" · ")
            if (subtitle.isNotBlank()) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        Column(horizontalAlignment = Alignment.End) {
            Text(
                "${song.plays}× · ${MusicStore.formatDuration(song.totalPlayedMs)}",
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
            )
            if (song.skips > 0) {
                Text(
                    "${song.skips} skipped",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun SkippedSongRow(song: SongStats) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(song.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (song.artist.isNotBlank()) {
                Text(
                    song.artist,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Text(
            "${song.skips}/${song.plays} skipped",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
}

@Composable
private fun RecentPlayRow(p: MusicPlay) {
    val time = if (p.t.length >= 16) p.t.substring(11, 16) else p.date
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            time,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(44.dp),
        )
        Column(Modifier.weight(1f)) {
            Text(p.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val meta = listOfNotNull(
                p.artist.takeIf { it.isNotBlank() },
                p.app.substringAfterLast('.').takeIf { it.isNotBlank() },
            ).joinToString(" · ")
            if (meta.isNotBlank()) {
                Text(
                    meta,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        Column(horizontalAlignment = Alignment.End) {
            Text(MusicStore.formatTrackTime(p.playedMs), style = MaterialTheme.typography.bodySmall)
            if (p.skipped) {
                Text("skipped", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

private val SHORT_DAY = DateTimeFormatter.ofPattern("EEE d MMM")
