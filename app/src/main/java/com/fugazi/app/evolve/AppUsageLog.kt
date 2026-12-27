package com.fugazi.app.evolve

import android.content.Context
import com.fugazi.app.journal.JournalStore
import com.fugazi.app.journal.nowStamp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.File
import java.time.LocalDate

/**
 * Tiny local telemetry and feedback log: journal/app-usage.jsonl.
 *
 * Records how you actually use fugazi itself (tabs opened, check-ins answered vs dismissed,
 * reflection ratings, friction notes, and experiment outcomes) with no third-party SDK.
 * Because it lives inside journal/, DriveSync backs it up automatically.
 */
@Serializable
data class UsageEvent(
    val t: String,
    val date: String,
    val type: UsageType,
    /** Tab name, habit id, experiment id, or reflection day depending on [type]. */
    val target: String? = null,
    /** Optional rating (+1 / -1) or numeric detail. */
    val value: Int? = null,
    /** Explicit friction note, idea, or optional feedback text. */
    val text: String? = null,
)

@Serializable
enum class UsageType {
    @SerialName("tab_open") TAB_OPEN,
    @SerialName("checkin_answer") CHECKIN_ANSWER,
    @SerialName("checkin_dismiss") CHECKIN_DISMISS,
    @SerialName("reflection_feedback") REFLECTION_FEEDBACK,
    @SerialName("feedback") FEEDBACK,
    @SerialName("experiment_accept") EXPERIMENT_ACCEPT,
    @SerialName("experiment_reject") EXPERIMENT_REJECT,
    @SerialName("experiment_revert") EXPERIMENT_REVERT,
}

object AppUsageLog {
    private val mutex = Mutex()
    private lateinit var file: File
    private val _events = MutableStateFlow<List<UsageEvent>>(emptyList())
    val events: StateFlow<List<UsageEvent>> = _events

    fun init(ctx: Context) {
        if (::file.isInitialized) return
        file = File(File(ctx.filesDir, "journal").apply { mkdirs() }, "app-usage.jsonl")
        _events.value = if (file.exists()) {
            file.readLines().filter { it.isNotBlank() }.mapNotNull {
                runCatching { JournalStore.json.decodeFromString(UsageEvent.serializer(), it) }.getOrNull()
            }
        } else emptyList()
    }

    suspend fun record(
        type: UsageType,
        target: String? = null,
        value: Int? = null,
        text: String? = null,
        day: LocalDate = LocalDate.now(),
    ) = withContext(Dispatchers.IO) {
        val e = UsageEvent(
            t = nowStamp(),
            date = day.toString(),
            type = type,
            target = target?.takeIf { it.isNotBlank() },
            value = value,
            text = text?.trim()?.takeIf { it.isNotBlank() },
        )
        mutex.withLock {
            if (::file.isInitialized) {
                file.appendText(JournalStore.json.encodeToString(UsageEvent.serializer(), e) + "\n")
            }
            _events.value = _events.value + e
        }
    }

    fun exportText(): String = if (::file.isInitialized && file.exists()) file.readText() else ""

    /**
     * Pure summary of app-usage telemetry for a date window, deliberately kept separate
     * from private diary writing.
     */
    fun summarize(events: List<UsageEvent>, from: LocalDate, to: LocalDate): String = buildString {
        val window = events.filter {
            val d = runCatching { LocalDate.parse(it.date) }.getOrNull() ?: return@filter false
            !d.isBefore(from) && !d.isAfter(to)
        }
        if (window.isEmpty()) {
            append("No app-usage telemetry recorded between $from and $to.\n")
            return@buildString
        }

        val tabs = window.filter { it.type == UsageType.TAB_OPEN }
            .groupingBy { it.target ?: "unknown" }.eachCount()
        if (tabs.isNotEmpty()) {
            append("Tab opens: ")
                .append(tabs.entries.sortedByDescending { it.value }.joinToString(", ") { "${it.key}=${it.value}" })
                .append('\n')
        }

        val answered = window.count { it.type == UsageType.CHECKIN_ANSWER }
        val dismissed = window.count { it.type == UsageType.CHECKIN_DISMISS }
        if (answered + dismissed > 0) {
            val byHabit = window.filter { it.type == UsageType.CHECKIN_ANSWER || it.type == UsageType.CHECKIN_DISMISS }
                .groupBy { it.target ?: "unknown" }
                .entries.joinToString("; ") { (id, list) ->
                    val a = list.count { it.type == UsageType.CHECKIN_ANSWER }
                    val d = list.count { it.type == UsageType.CHECKIN_DISMISS }
                    "$id: $a answered / $d dismissed"
                }
            append("Check-ins: $answered answered, $dismissed dismissed ($byHabit)\n")
        }

        val refl = window.filter { it.type == UsageType.REFLECTION_FEEDBACK }
        if (refl.isNotEmpty()) {
            val up = refl.count { (it.value ?: 0) > 0 }
            val down = refl.count { (it.value ?: 0) < 0 }
            append("Reflection ratings: $up helpful, $down not helpful\n")
            refl.filter { !it.text.isNullOrBlank() }.forEach {
                val label = if ((it.value ?: 0) > 0) "helpful" else "not helpful"
                append("- Reflection ${it.target ?: it.date} ($label): ${it.text!!.oneLine()}\n")
            }
        }

        val expActions = window.filter {
            it.type == UsageType.EXPERIMENT_ACCEPT ||
                it.type == UsageType.EXPERIMENT_REJECT ||
                it.type == UsageType.EXPERIMENT_REVERT
        }
        if (expActions.isNotEmpty()) {
            append("Experiment decisions:\n")
            expActions.forEach {
                val verb = when (it.type) {
                    UsageType.EXPERIMENT_ACCEPT -> "accepted"
                    UsageType.EXPERIMENT_REJECT -> "rejected"
                    UsageType.EXPERIMENT_REVERT -> "reverted"
                    else -> it.type.name
                }
                append("- ${it.date} $verb ${it.target ?: "?"}${it.text?.let { t -> " — ${t.oneLine()}" } ?: ""}\n")
            }
        }

        val feedback = window.filter { it.type == UsageType.FEEDBACK && !it.text.isNullOrBlank() }
        if (feedback.isNotEmpty()) {
            append("User friction / idea notes:\n")
            feedback.forEach {
                append("- ${it.date}: ${it.text!!.oneLine()}\n")
            }
        }
    }

    private fun String.oneLine() = replace('\n', ' ').trim()
}
