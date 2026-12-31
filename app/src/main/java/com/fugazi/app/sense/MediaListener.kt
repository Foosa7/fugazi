package com.fugazi.app.sense

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import java.time.LocalDate

/**
 * Tracks music listened to through active media sessions (Spotify, YouTube Music, etc.):
 * song title/artist/album, real play time (excluding pauses), skips, long-form plays,
 * and repeat plays.
 *
 * It's a notification listener only because that's what Android requires to see media
 * sessions from other apps. It never reads chat/message notifications.
 */
class MediaListener : NotificationListenerService() {

    private val trackers = mutableMapOf<MediaSession.TokenKey, Tracker>()
    private var msm: MediaSessionManager? = null
    private val sessionsChanged = MediaSessionManager.OnActiveSessionsChangedListener { list -> sync(list.orEmpty()) }

    override fun onListenerConnected() {
        MusicStore.init(this)
        val m = getSystemService(MediaSessionManager::class.java)
        msm = m
        val me = ComponentName(this, MediaListener::class.java)
        runCatching {
            m.addOnActiveSessionsChangedListener(sessionsChanged, me)
            sync(m.getActiveSessions(me))
        }
    }

    override fun onListenerDisconnected() {
        runCatching { msm?.removeOnActiveSessionsChangedListener(sessionsChanged) }
        trackers.values.forEach { it.flushAndRelease() }
        trackers.clear()
    }

    private fun sync(controllers: List<MediaController>) {
        val live = controllers.associateBy { MediaSession.TokenKey(it.sessionToken.hashCode(), it.packageName) }
        (trackers.keys - live.keys).forEach { trackers.remove(it)?.flushAndRelease() }
        live.forEach { (k, c) -> if (k !in trackers) trackers[k] = Tracker(this, c) }
    }

    private object MediaSession {
        data class TokenKey(val token: Int, val pkg: String)
    }

    /**
     * Follows one player session. Accumulates actual playing time (`STATE_PLAYING`),
     * attributes skips to the day the track started, detects back-to-back repeats, and
     * flushes play time without false skips when a session closes or disconnects.
     */
    private class Tracker(private val ctx: Context, private val c: MediaController) : MediaController.Callback() {
        private var key: String? = null
        private var title: String = ""
        private var artist: String = ""
        private var album: String = ""
        private var durationMs = 0L
        private var furthestMs = 0L
        private var playedMs = 0L
        private var playingSinceElapsedMs: Long? = null
        private var startedDate: LocalDate = LocalDate.now()
        private var countedStart = false
        private var flushed = false
        private var state: PlaybackState? = null

        init {
            // Adopt whatever is already loaded without inflating play count on reconnect.
            c.metadata?.let { loadMeta(it, startedNow = false) }
            state = c.playbackState
            if (state?.state == PlaybackState.STATE_PLAYING) {
                playingSinceElapsedMs = SystemClock.elapsedRealtime()
            }
            c.registerCallback(this)
        }

        fun flushAndRelease() {
            finishCurrent(endedByTrackChange = false)
            runCatching { c.unregisterCallback(this) }
        }

        override fun onSessionDestroyed() {
            finishCurrent(endedByTrackChange = false)
        }

        override fun onPlaybackStateChanged(s: PlaybackState?) {
            val nowElapsed = SystemClock.elapsedRealtime()
            advance(nowElapsed)

            val prevPos = state?.position ?: 0L
            val nextPos = s?.position ?: 0L
            val isRepeat = key != null &&
                durationMs >= MIN_JUDGED_MS &&
                furthestMs >= durationMs / 2 &&
                prevPos > REPEAT_DROP_MS &&
                nextPos in 0..REPEAT_START_WINDOW_MS &&
                s?.state == PlaybackState.STATE_PLAYING

            if (isRepeat) {
                finishCurrent(endedByTrackChange = true)
                startedDate = LocalDate.now()
                furthestMs = nextPos
                playedMs = 0L
                flushed = false
                countedStart = true
                MediaLog.add(ctx, startedDate, started = 1, longForm = if (durationMs >= LONG_FORM_MS) 1 else 0)
            }

            state = s
            playingSinceElapsedMs = if (s?.state == PlaybackState.STATE_PLAYING) nowElapsed else null
        }

        override fun onMetadataChanged(m: MediaMetadata?) {
            val newKey = m?.let(::keyOf) ?: return
            if (newKey == key) {
                // Sometimes players populate duration/album slightly after title.
                val d = m.getLong(MediaMetadata.METADATA_KEY_DURATION)
                if (d > 0L) durationMs = d
                val al = m.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty().trim()
                if (al.isNotBlank()) album = al
                return
            }
            val nowElapsed = SystemClock.elapsedRealtime()
            advance(nowElapsed)
            finishCurrent(endedByTrackChange = true)
            loadMeta(m, startedNow = true)
            if (state?.state == PlaybackState.STATE_PLAYING) {
                playingSinceElapsedMs = nowElapsed
            }
        }

        private fun loadMeta(m: MediaMetadata, startedNow: Boolean) {
            key = keyOf(m)
            title = m.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty().trim()
            artist = m.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty().trim()
            album = m.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty().trim()
            durationMs = m.getLong(MediaMetadata.METADATA_KEY_DURATION).coerceAtLeast(0L)
            furthestMs = 0L
            playedMs = 0L
            startedDate = LocalDate.now()
            flushed = false
            countedStart = startedNow
            if (startedNow) {
                MediaLog.add(ctx, startedDate, started = 1, longForm = if (durationMs >= LONG_FORM_MS) 1 else 0)
            }
        }

        private fun keyOf(m: MediaMetadata): String? {
            val t = m.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty().trim()
            val a = m.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty().trim()
            if (t.isBlank() && a.isBlank()) return null
            return "$t|$a"
        }

        /** Push [furthestMs] and [playedMs] forward to [nowElapsed]. */
        private fun advance(nowElapsed: Long) {
            val since = playingSinceElapsedMs
            if (since != null && nowElapsed > since) {
                val delta = (nowElapsed - since).coerceAtMost(MAX_SEGMENT_MS)
                playedMs += delta
                playingSinceElapsedMs = nowElapsed
            }
            val s = state ?: return
            val pos = if (s.state == PlaybackState.STATE_PLAYING) {
                s.position + ((nowElapsed - s.lastPositionUpdateTime) * s.playbackSpeed).toLong()
            } else s.position
            if (pos > furthestMs) furthestMs = pos
        }

        private fun finishCurrent(endedByTrackChange: Boolean) {
            if (key == null || flushed) return
            advance(SystemClock.elapsedRealtime())
            playingSinceElapsedMs = null

            val cappedPlayed = if (durationMs > 0L) {
                playedMs.coerceAtMost(durationMs + PLAYED_CAP_MARGIN_MS)
            } else playedMs.coerceAtMost(MAX_SEGMENT_MS)

            val skipped = endedByTrackChange &&
                durationMs >= MIN_JUDGED_MS &&
                furthestMs < durationMs - SKIP_MARGIN_MS

            if (!countedStart && cappedPlayed < MIN_RECORD_MS && !skipped) {
                flushed = true
                return
            }

            if (cappedPlayed > 0L || skipped) {
                MediaLog.add(
                    ctx,
                    startedDate,
                    skipped = if (skipped) 1 else 0,
                    playMs = cappedPlayed,
                )
            }

            if (title.isNotBlank() && (cappedPlayed >= MIN_RECORD_MS || skipped)) {
                MusicStore.record(
                    ctx,
                    MusicPlay(
                        t = MusicStore.stamp(),
                        date = startedDate.toString(),
                        title = title,
                        artist = artist,
                        album = album,
                        app = c.packageName.orEmpty(),
                        durationMs = durationMs,
                        playedMs = cappedPlayed,
                        skipped = skipped,
                        longForm = durationMs >= LONG_FORM_MS,
                    ),
                )
            }
            flushed = true
        }
    }

    companion object {
        const val SKIP_MARGIN_MS = 20_000L
        const val MIN_JUDGED_MS = 60_000L
        const val LONG_FORM_MS = 20 * 60_000L
        private const val MIN_RECORD_MS = 3_000L
        private const val REPEAT_DROP_MS = 15_000L
        private const val REPEAT_START_WINDOW_MS = 5_000L
        private const val PLAYED_CAP_MARGIN_MS = 60_000L
        private const val MAX_SEGMENT_MS = 4 * 60 * 60_000L

        fun component(ctx: Context) = ComponentName(ctx, MediaListener::class.java)
    }
}

/** Per-day listening counts, in SharedPreferences until the day's signals are written out. */
object MediaLog {
    private const val PREFS = "media_log"

    data class Day(val started: Int, val skipped: Int, val longForm: Int, val playMs: Long = 0L)

    @Synchronized
    fun add(
        ctx: Context,
        day: LocalDate,
        started: Int = 0,
        skipped: Int = 0,
        longForm: Int = 0,
        playMs: Long = 0L,
    ) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val d = day.toString()
        p.edit()
            .putInt("$d:started", p.getInt("$d:started", 0) + started)
            .putInt("$d:skipped", p.getInt("$d:skipped", 0) + skipped)
            .putInt("$d:long", p.getInt("$d:long", 0) + longForm)
            .putLong("$d:play_ms", p.getLong("$d:play_ms", 0L) + playMs)
            .apply()
    }

    fun read(ctx: Context, day: LocalDate): Day? {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val d = day.toString()
        if (!p.contains("$d:started") && !p.contains("$d:skipped") && !p.contains("$d:play_ms")) return null
        return Day(
            started = p.getInt("$d:started", 0),
            skipped = p.getInt("$d:skipped", 0),
            longForm = p.getInt("$d:long", 0),
            playMs = p.getLong("$d:play_ms", 0L),
        )
    }

    /** Whether Android has granted notification access, which is what media sessions need. */
    fun hasAccess(ctx: Context): Boolean =
        androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)
}
