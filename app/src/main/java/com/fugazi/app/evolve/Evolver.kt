package com.fugazi.app.evolve

import android.content.Context
import com.fugazi.app.journal.EventType
import com.fugazi.app.journal.JournalStore
import com.fugazi.app.journal.Kind
import com.fugazi.app.journal.ThoughtStore
import com.fugazi.app.journal.nowStamp
import com.fugazi.app.journal.reduce
import com.fugazi.app.sense.SignalStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * The daily closed loop:
 *   usage telemetry + habit adherence + explicit friction notes -> Gemini (structured JSON)
 *   -> pending Policy/Experiment proposals waiting for 1-tap Accept / Reject.
 *
 * Nothing changes automatically without user approval.
 */
object Evolver {
    private const val WINDOW_DAYS = 14L
    private const val MAX_PROPOSALS = 2

    data class ReviewResult(
        val summary: String,
        val reviews: List<ExperimentReview>,
        val proposals: List<Proposal>,
    )

    data class ExperimentReview(
        val experimentId: String,
        val verdict: String,
        val reason: String,
    )

    private val mutex = Mutex()
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError

    /** Runs automatically once per day from CheckWorker if a Gemini key is configured. */
    suspend fun maybeDaily(ctx: Context, now: LocalDateTime = LocalDateTime.now()) {
        if (GeminiSettings.key(ctx).isBlank() || !GeminiSettings.daily(ctx)) return
        if (now.hour < PolicyStore.current.morningReflectHour) return
        val today = now.toLocalDate().toString()
        if (GeminiSettings.lastRunDate(ctx) == today) return
        run(ctx, now.toLocalDate())
    }

    suspend fun run(ctx: Context, today: LocalDate = LocalDate.now()): Result<ReviewResult> =
        mutex.withLock {
            _busy.value = true
            _lastError.value = null
            try {
                JournalStore.init(ctx)
                SignalStore.init(ctx)
                ThoughtStore.init(ctx)
                AppUsageLog.init(ctx)
                PolicyStore.init(ctx)

                val key = GeminiSettings.key(ctx)
                if (key.isBlank()) {
                    return@withLock Result.failure<ReviewResult>(IllegalStateException("Add a Gemini API key in Settings first."))
                }

                val model = GeminiSettings.model(ctx)
                val thinking = GeminiSettings.thinkingLevel(ctx)
                val includeThoughts = GeminiSettings.includeThoughts(ctx)
                val prompt = buildPrompt(today, includeThoughts)
                val raw = Gemini.generateJson(key, model, SYSTEM, prompt, RESPONSE_SCHEMA, thinkingLevel = thinking)
                    .getOrElse {
                        _lastError.value = it.message ?: "Evolution review failed"
                        return@withLock Result.failure(it)
                    }

                val parsed = parseResponse(raw, PolicyStore.current, JournalStore.habits.value.filter { !it.archived })
                val stampedProposals = parsed.proposals.filter { candidate ->
                    // Avoid re-proposing the exact same patch that's already pending or active.
                    PolicyStore.proposals.value.none { it.status == ProposalStatus.PENDING && it.patch == candidate.patch } &&
                        PolicyStore.current.activeExperiments.none { it.patch == candidate.patch }
                }

                PolicyStore.addProposals(stampedProposals)
                withContext(Dispatchers.IO) {
                    val dir = File(ctx.filesDir, "journal").apply { mkdirs() }
                    File(dir, "evolve-log.jsonl").appendText(
                        JSONObject()
                            .put("t", nowStamp())
                            .put("date", today.toString())
                            .put("model", model)
                            .put("summary", parsed.summary)
                            .put("proposalsAdded", stampedProposals.size)
                            .toString() + "\n",
                    )
                }
                GeminiSettings.setLastRunDate(ctx, today.toString())
                GeminiSettings.setLastSummary(ctx, parsed.summary)
                Result.success(parsed.copy(proposals = stampedProposals))
            } catch (t: Throwable) {
                val msg = t.message ?: "Evolution review failed"
                _lastError.value = msg
                Result.failure(t)
            } finally {
                _busy.value = false
            }
        }

    internal fun buildPrompt(today: LocalDate, includeThoughts: Boolean): String {
        val from = today.minusDays(WINDOW_DAYS - 1)
        val policy = PolicyStore.current
        val habits = JournalStore.habits.value.filter { !it.archived }
        val events = JournalStore.events.value

        return buildString {
            append("Today is ").append(today).append(".\n\n")
            append("# Current policy\n")
            append(JournalStore.json.encodeToString(Policy.serializer(), policy)).append("\n\n")

            if (policy.activeExperiments.isNotEmpty()) {
                append("# Active experiments\n")
                policy.activeExperiments.forEach { exp ->
                    val status = if (today.toString() >= exp.endsAt) "ENDED — evaluate now" else "running until ${exp.endsAt}"
                    append("- ${exp.id} ($status): ${exp.title}\n")
                    append("  hypothesis: ${exp.hypothesis}\n")
                    append("  metric: ${exp.metric}\n")
                }
                append('\n')
            }

            append("# App usage & explicit feedback (last $WINDOW_DAYS days)\n")
            append(AppUsageLog.summarize(AppUsageLog.events.value, from, today)).append('\n')

            append("# Habit adherence summary (last $WINDOW_DAYS days)\n")
            habits.forEach { h ->
                val st = reduce(h, events, today)
                val doneCount = st.done.count { !it.isBefore(from) && !it.isAfter(today) }
                val skipCount = st.skips.keys.count { !it.isBefore(from) && !it.isAfter(today) }
                val slipCount = st.slips.count { !it.isBefore(from) && !it.isAfter(today) }
                val observed = events.filter {
                    it.habit == h.id && it.type == EventType.OBSERVED &&
                        it.date?.let { d -> d >= from.toString() && d <= today.toString() } == true
                }
                append("- id=${h.id}, name=${h.name}, kind=${h.kind.name.lowercase()}, target=${h.target.times}/${h.target.days}d")
                h.auto?.let { append(", auto=${it.type.name.lowercase()}(${it.minutes}m)") }
                append(": done=$doneCount, skipped=$skipCount")
                if (h.kind == Kind.AVOID) append(", slips=$slipCount")
                if (observed.isNotEmpty()) {
                    append(", auto_observed_not_done=${observed.size}")
                    observed.takeLast(3).forEach { o -> o.text?.let { append(" [").append(it).append("]") } }
                }
                append('\n')
            }
            append('\n')

            val signals = SignalStore.days.value.values
                .filter { it.date >= from.toString() && it.date <= today.toString() }
                .sortedBy { it.date }
            if (signals.isNotEmpty()) {
                append("# Phone / wearable signal coverage\n")
                val wakes = signals.count { it.wake != null }
                val screens = signals.count { it.screenMin != null }
                val steps = signals.count { it.steps != null }
                append("${signals.size} days logged: wake=$wakes, screen=$screens, steps=$steps\n")
                val avgScreen = signals.mapNotNull { it.screenMin }.takeIf { it.isNotEmpty() }?.average()?.toInt()
                val avgLate = signals.mapNotNull { it.lateNightMin }.takeIf { it.isNotEmpty() }?.average()?.toInt()
                if (avgScreen != null) append("avg screen=${avgScreen}m/day")
                if (avgLate != null) append(", avg late-night=${avgLate}m/night")
                append("\n\n")
            }

            if (includeThoughts) {
                append("# Recent thoughts (user opted in)\n")
                var d = today.minusDays(2)
                while (!d.isAfter(today)) {
                    val t = ThoughtStore.read(d).trim()
                    if (t.isNotBlank()) append("## $d\n").append(t.take(1500)).append("\n\n")
                    d = d.plusDays(1)
                }
            }

            append("Return 0 to $MAX_PROPOSALS small, concrete, reversible experiments only when the data justifies it. If data is sparse, explain what to log next and return zero proposals.")
        }
    }

    @kotlinx.serialization.Serializable
    private data class RawReviewResponse(
        val summary: String = "",
        val reviews: List<RawReview> = emptyList(),
        val proposals: List<RawProposal> = emptyList(),
    )

    @kotlinx.serialization.Serializable
    private data class RawReview(
        val experimentId: String = "",
        val verdict: String = "extend",
        val reason: String = "",
    )

    @kotlinx.serialization.Serializable
    private data class RawProposal(
        val title: String = "",
        val rationale: String = "",
        val hypothesis: String = "",
        val durationDays: Int = 7,
        val metric: String = "",
        val patch: PolicyPatch = PolicyPatch(),
    )

    /** Pure parser for Gemini's structured JSON output. Drops no-op or invalid proposals. */
    fun parseResponse(
        rawJson: String,
        currentPolicy: Policy,
        habits: List<com.fugazi.app.journal.Habit>,
        nowId: () -> String = PolicyStore::newId,
        stamp: String = nowStamp(),
    ): ReviewResult {
        val parsed = JournalStore.json.decodeFromString(RawReviewResponse.serializer(), rawJson)
        val summary = parsed.summary.trim().ifBlank { "No summary returned." }

        val reviews = parsed.reviews.mapNotNull { r ->
            val id = r.experimentId.trim()
            if (id.isBlank()) null
            else ExperimentReview(id, r.verdict.lowercase().ifBlank { "extend" }, r.reason.trim())
        }

        val habitIds = habits.filter { it.auto != null }.map { it.id }.toSet()
        val proposals = mutableListOf<Proposal>()
        for (p in parsed.proposals) {
            if (proposals.size >= MAX_PROPOSALS) break
            val sanitized = p.patch.sanitized()
            val validHabitId = sanitized.habitId?.takeIf { it in habitIds }
            val cleanPatch = if (validHabitId == null || sanitized.autoMinutes == null) {
                sanitized.copy(habitId = null, autoMinutes = null)
            } else sanitized.copy(habitId = validHabitId)
            if (cleanPatch.isEmpty()) continue

            val applied = PolicyStore.applyPatch(currentPolicy, cleanPatch)
            val policyChanged = applied.copy(activeExperiments = currentPolicy.activeExperiments) != currentPolicy
            val habitChanged = if (cleanPatch.habitId != null && cleanPatch.autoMinutes != null) {
                habits.firstOrNull { it.id == cleanPatch.habitId }?.auto?.minutes != cleanPatch.autoMinutes
            } else false
            if (!policyChanged && !habitChanged) continue

            val title = p.title.trim()
            val rationale = p.rationale.trim()
            if (title.isBlank() || rationale.isBlank()) continue
            proposals += Proposal(
                id = nowId(),
                t = stamp,
                title = title,
                rationale = rationale,
                hypothesis = p.hypothesis.trim(),
                durationDays = p.durationDays.coerceIn(2, 30),
                metric = p.metric.trim(),
                patch = cleanPatch,
                status = ProposalStatus.PENDING,
            )
        }
        return ReviewResult(summary, reviews, proposals)
    }

    private val SYSTEM = """
        You are the personal experiment designer for fugazi, a calm single-user Android habit journal.
        Your job is NOT to soften the user's goals or spam changes — it is to propose at most 2 tiny,
        measurable, reversible adjustments grounded in actual usage telemetry, friction notes, and habit patterns.

        Allowed patch fields (omit or set null for anything you are not changing):
        - evalHour (12..23): hour when "today" closes for ladder check-ins
        - morningReflectHour (0..12): earliest hour for automatic morning reflection/evolution
        - lateStartHour (18..23), lateEndHour (0..6): late-night phone radar window
        - radarCooldownDays (3..21): minimum days between late-night radar alerts
        - doWinWindow (5..30): days on pace before a win check-in fires
        - pendingTtlDays (2..14): how long unanswered check-ins remain on Home
        - habitId + autoMinutes (5..240): adjust an existing auto-marked habit's minute threshold

        Rules:
        - Prefer 0 proposals over guessing when data is sparse.
        - Never propose changing something that is already working well.
        - Keep summary short, direct, and grounded in numbers (2-4 sentences).
        - For any active experiment that has ended, include a review entry with verdict keep/revert/extend.
    """.trimIndent()

    private val RESPONSE_SCHEMA: JSONObject by lazy {
        JSONObject()
        .put("type", "OBJECT")
        .put(
            "properties",
            JSONObject()
                .put("summary", JSONObject().put("type", "STRING"))
                .put(
                    "reviews",
                    JSONObject()
                        .put("type", "ARRAY")
                        .put(
                            "items",
                            JSONObject()
                                .put("type", "OBJECT")
                                .put(
                                    "properties",
                                    JSONObject()
                                        .put("experimentId", JSONObject().put("type", "STRING"))
                                        .put("verdict", JSONObject().put("type", "STRING"))
                                        .put("reason", JSONObject().put("type", "STRING")),
                                )
                                .put("required", JSONArray().put("experimentId").put("verdict").put("reason")),
                        ),
                )
                .put(
                    "proposals",
                    JSONObject()
                        .put("type", "ARRAY")
                        .put(
                            "items",
                            JSONObject()
                                .put("type", "OBJECT")
                                .put(
                                    "properties",
                                    JSONObject()
                                        .put("title", JSONObject().put("type", "STRING"))
                                        .put("rationale", JSONObject().put("type", "STRING"))
                                        .put("hypothesis", JSONObject().put("type", "STRING"))
                                        .put("durationDays", JSONObject().put("type", "INTEGER"))
                                        .put("metric", JSONObject().put("type", "STRING"))
                                        .put(
                                            "patch",
                                            JSONObject()
                                                .put("type", "OBJECT")
                                                .put(
                                                    "properties",
                                                    JSONObject()
                                                        .put("evalHour", JSONObject().put("type", "INTEGER").put("nullable", true))
                                                        .put("morningReflectHour", JSONObject().put("type", "INTEGER").put("nullable", true))
                                                        .put("lateStartHour", JSONObject().put("type", "INTEGER").put("nullable", true))
                                                        .put("lateEndHour", JSONObject().put("type", "INTEGER").put("nullable", true))
                                                        .put("radarCooldownDays", JSONObject().put("type", "INTEGER").put("nullable", true))
                                                        .put("doWinWindow", JSONObject().put("type", "INTEGER").put("nullable", true))
                                                        .put("pendingTtlDays", JSONObject().put("type", "INTEGER").put("nullable", true))
                                                        .put("habitId", JSONObject().put("type", "STRING").put("nullable", true))
                                                        .put("autoMinutes", JSONObject().put("type", "INTEGER").put("nullable", true)),
                                                ),
                                        ),
                                )
                                .put("required", JSONArray().put("title").put("rationale").put("hypothesis").put("durationDays").put("metric").put("patch")),
                        ),
                ),
        )
        .put("required", JSONArray().put("summary").put("reviews").put("proposals"))
    }
}
