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
import java.util.UUID

/**
 * Runtime-tunable knobs that let fugazi evolve daily without recompiling.
 * Every field is clamped to safe bounds so a bad proposal can never break the app.
 */
@Serializable
data class Policy(
    val evalHour: Int = 19,
    val morningReflectHour: Int = 4,
    val lateStartHour: Int = 23,
    val lateEndHour: Int = 3,
    val radarCooldownDays: Int = 7,
    val doWinWindow: Int = 7,
    val pendingTtlDays: Int = 7,
    val activeExperiments: List<Experiment> = emptyList(),
) {
    fun clamped(): Policy = copy(
        evalHour = evalHour.coerceIn(12, 23),
        morningReflectHour = morningReflectHour.coerceIn(0, 12),
        lateStartHour = lateStartHour.coerceIn(18, 23),
        lateEndHour = lateEndHour.coerceIn(0, 6),
        radarCooldownDays = radarCooldownDays.coerceIn(3, 21),
        doWinWindow = doWinWindow.coerceIn(5, 30),
        pendingTtlDays = pendingTtlDays.coerceIn(2, 14),
    )
}

/** Optional typed changes to [Policy] or to one habit's auto-mark minute threshold. */
@Serializable
data class PolicyPatch(
    val evalHour: Int? = null,
    val morningReflectHour: Int? = null,
    val lateStartHour: Int? = null,
    val lateEndHour: Int? = null,
    val radarCooldownDays: Int? = null,
    val doWinWindow: Int? = null,
    val pendingTtlDays: Int? = null,
    val habitId: String? = null,
    val autoMinutes: Int? = null,
) {
    fun isEmpty(): Boolean =
        evalHour == null &&
            morningReflectHour == null &&
            lateStartHour == null &&
            lateEndHour == null &&
            radarCooldownDays == null &&
            doWinWindow == null &&
            pendingTtlDays == null &&
            (habitId.isNullOrBlank() || autoMinutes == null)

    fun sanitized(): PolicyPatch = copy(
        evalHour = evalHour?.coerceIn(12, 23),
        morningReflectHour = morningReflectHour?.coerceIn(0, 12),
        lateStartHour = lateStartHour?.coerceIn(18, 23),
        lateEndHour = lateEndHour?.coerceIn(0, 6),
        radarCooldownDays = radarCooldownDays?.coerceIn(3, 21),
        doWinWindow = doWinWindow?.coerceIn(5, 30),
        pendingTtlDays = pendingTtlDays?.coerceIn(2, 14),
        habitId = habitId?.trim()?.takeIf { it.isNotBlank() },
        autoMinutes = autoMinutes?.coerceIn(5, 240),
    )
}

/** One active experiment being tried for a fixed window, with snapshot values for 1-tap revert. */
@Serializable
data class Experiment(
    val id: String,
    val title: String,
    val hypothesis: String,
    val metric: String,
    val started: String,
    val endsAt: String,
    val patch: PolicyPatch,
    /** Exact previous values so reverting restores only what this experiment changed. */
    val previous: PolicyPatch = PolicyPatch(),
)

@Serializable
enum class ProposalStatus {
    @SerialName("pending") PENDING,
    @SerialName("accepted") ACCEPTED,
    @SerialName("rejected") REJECTED,
    @SerialName("reverted") REVERTED,
}

@Serializable
data class Proposal(
    val id: String,
    val t: String,
    val title: String,
    val rationale: String,
    val hypothesis: String,
    val durationDays: Int = 7,
    val metric: String = "",
    val patch: PolicyPatch,
    val status: ProposalStatus = ProposalStatus.PENDING,
)

@Serializable
data class PolicyHistoryEntry(
    val t: String,
    val action: String,
    val experimentId: String,
    val title: String,
    val patch: PolicyPatch,
    val previous: PolicyPatch = PolicyPatch(),
)

/**
 * Stores:
 *   journal/policy.json          — current runtime knobs + active experiments
 *   journal/proposals.jsonl      — append-only proposals and status updates (latest id wins)
 *   journal/policy-history.jsonl — audit trail of every accepted/reverted change
 */
object PolicyStore {
    private val mutex = Mutex()
    private lateinit var dir: File
    private val policyFile get() = File(dir, "policy.json")
    private val proposalsFile get() = File(dir, "proposals.jsonl")
    private val historyFile get() = File(dir, "policy-history.jsonl")

    private val _policy = MutableStateFlow(Policy())
    private val _proposals = MutableStateFlow<List<Proposal>>(emptyList())

    val policy: StateFlow<Policy> = _policy
    val proposals: StateFlow<List<Proposal>> = _proposals

    /** Safe synchronous snapshot for workers/pure callers. */
    val current: Policy get() = _policy.value

    fun init(ctx: Context) {
        if (::dir.isInitialized) return
        dir = File(ctx.filesDir, "journal").apply { mkdirs() }
        _policy.value = if (policyFile.exists()) {
            runCatching { JournalStore.json.decodeFromString(Policy.serializer(), policyFile.readText()).clamped() }
                .getOrDefault(Policy())
        } else Policy()
        _proposals.value = loadProposals()
    }

    suspend fun addProposals(items: List<Proposal>) = withContext(Dispatchers.IO) {
        if (items.isEmpty()) return@withContext
        mutex.withLock {
            proposalsFile.appendText(
                items.joinToString("") { JournalStore.json.encodeToString(Proposal.serializer(), it) + "\n" },
            )
            val map = LinkedHashMap<String, Proposal>()
            _proposals.value.forEach { map[it.id] = it }
            items.forEach { map[it.id] = it }
            _proposals.value = map.values.toList()
        }
    }

    suspend fun acceptProposal(proposal: Proposal, today: LocalDate = LocalDate.now()): Result<Experiment> =
        withContext(Dispatchers.IO) {
            runCatching {
                val cleanPatch = proposal.patch.sanitized()
                if (cleanPatch.isEmpty()) error("Proposal has no tunable change.")

                var prevHabitMinutes: Int? = null
                if (cleanPatch.habitId != null && cleanPatch.autoMinutes != null) {
                    val habit = JournalStore.habits.value.firstOrNull { it.id == cleanPatch.habitId && !it.archived }
                        ?: error("Habit '${cleanPatch.habitId}' was not found.")
                    val rule = habit.auto ?: error("Habit '${habit.name}' does not have an auto-mark rule.")
                    prevHabitMinutes = rule.minutes
                    JournalStore.saveHabit(habit.copy(auto = rule.copy(minutes = cleanPatch.autoMinutes)))
                }

                val exp = mutex.withLock {
                    val prevPolicy = _policy.value
                    val previous = snapshotPrevious(prevPolicy, cleanPatch, prevHabitMinutes)
                    val duration = proposal.durationDays.coerceIn(2, 30)
                    val experiment = Experiment(
                        id = proposal.id,
                        title = proposal.title,
                        hypothesis = proposal.hypothesis,
                        metric = proposal.metric,
                        started = today.toString(),
                        endsAt = today.plusDays(duration.toLong()).toString(),
                        patch = cleanPatch,
                        previous = previous,
                    )
                    val nextPolicy = applyPatch(prevPolicy, cleanPatch)
                        .copy(activeExperiments = prevPolicy.activeExperiments.filterNot { it.id == experiment.id } + experiment)
                        .clamped()
                    writePolicyAtomically(nextPolicy)
                    _policy.value = nextPolicy
                    appendHistory(
                        PolicyHistoryEntry(
                            t = nowStamp(),
                            action = "accept",
                            experimentId = experiment.id,
                            title = experiment.title,
                            patch = cleanPatch,
                            previous = previous,
                        ),
                    )
                    updateProposalStatusLocked(proposal, ProposalStatus.ACCEPTED)
                    experiment
                }
                AppUsageLog.record(UsageType.EXPERIMENT_ACCEPT, target = exp.id, text = exp.title, day = today)
                exp
            }
        }

    suspend fun rejectProposal(proposal: Proposal, today: LocalDate = LocalDate.now()) = withContext(Dispatchers.IO) {
        mutex.withLock { updateProposalStatusLocked(proposal, ProposalStatus.REJECTED) }
        AppUsageLog.record(UsageType.EXPERIMENT_REJECT, target = proposal.id, text = proposal.title, day = today)
    }

    suspend fun revertExperiment(experimentId: String, today: LocalDate = LocalDate.now()): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val exp = _policy.value.activeExperiments.firstOrNull { it.id == experimentId }
                    ?: error("Experiment not found.")

                val prevHabitId = exp.previous.habitId
                val prevMinutes = exp.previous.autoMinutes
                if (prevHabitId != null && prevMinutes != null) {
                    val habit = JournalStore.habits.value.firstOrNull { it.id == prevHabitId }
                    val rule = habit?.auto
                    if (habit != null && rule != null) {
                        JournalStore.saveHabit(habit.copy(auto = rule.copy(minutes = prevMinutes)))
                    }
                }

                mutex.withLock {
                    val restored = applyPatch(_policy.value, exp.previous)
                        .copy(activeExperiments = _policy.value.activeExperiments.filterNot { it.id == experimentId })
                        .clamped()
                    writePolicyAtomically(restored)
                    _policy.value = restored
                    appendHistory(
                        PolicyHistoryEntry(
                            t = nowStamp(),
                            action = "revert",
                            experimentId = exp.id,
                            title = exp.title,
                            patch = exp.previous,
                            previous = exp.patch,
                        ),
                    )
                    _proposals.value.firstOrNull { it.id == experimentId }?.let {
                        updateProposalStatusLocked(it, ProposalStatus.REVERTED)
                    }
                }
                AppUsageLog.record(UsageType.EXPERIMENT_REVERT, target = exp.id, text = exp.title, day = today)
            }
        }

    suspend fun keepExperiment(experimentId: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val exp = _policy.value.activeExperiments.firstOrNull { it.id == experimentId } ?: return@withLock
            val next = _policy.value.copy(
                activeExperiments = _policy.value.activeExperiments.filterNot { it.id == experimentId },
            )
            writePolicyAtomically(next)
            _policy.value = next
            appendHistory(
                PolicyHistoryEntry(
                    t = nowStamp(),
                    action = "keep",
                    experimentId = exp.id,
                    title = exp.title,
                    patch = exp.patch,
                    previous = exp.previous,
                ),
            )
        }
    }

    suspend fun resetDefaults() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val prev = _policy.value
            val next = Policy()
            writePolicyAtomically(next)
            _policy.value = next
            appendHistory(
                PolicyHistoryEntry(
                    t = nowStamp(),
                    action = "reset",
                    experimentId = "defaults",
                    title = "Reset policy to defaults",
                    patch = PolicyPatch(
                        evalHour = next.evalHour,
                        morningReflectHour = next.morningReflectHour,
                        lateStartHour = next.lateStartHour,
                        lateEndHour = next.lateEndHour,
                        radarCooldownDays = next.radarCooldownDays,
                        doWinWindow = next.doWinWindow,
                        pendingTtlDays = next.pendingTtlDays,
                    ),
                    previous = PolicyPatch(
                        evalHour = prev.evalHour,
                        morningReflectHour = prev.morningReflectHour,
                        lateStartHour = prev.lateStartHour,
                        lateEndHour = prev.lateEndHour,
                        radarCooldownDays = prev.radarCooldownDays,
                        doWinWindow = prev.doWinWindow,
                        pendingTtlDays = prev.pendingTtlDays,
                    ),
                ),
            )
        }
    }

    /** Pure helper: applies non-null fields from [patch] onto [policy], safely clamped. */
    fun applyPatch(policy: Policy, patch: PolicyPatch): Policy {
        val clean = patch.sanitized()
        return policy.copy(
            evalHour = clean.evalHour ?: policy.evalHour,
            morningReflectHour = clean.morningReflectHour ?: policy.morningReflectHour,
            lateStartHour = clean.lateStartHour ?: policy.lateStartHour,
            lateEndHour = clean.lateEndHour ?: policy.lateEndHour,
            radarCooldownDays = clean.radarCooldownDays ?: policy.radarCooldownDays,
            doWinWindow = clean.doWinWindow ?: policy.doWinWindow,
            pendingTtlDays = clean.pendingTtlDays ?: policy.pendingTtlDays,
        ).clamped()
    }

    /** Pure helper: captures the prior values for every field targeted by [patch]. */
    fun snapshotPrevious(policy: Policy, patch: PolicyPatch, habitAutoMinutes: Int? = null): PolicyPatch = PolicyPatch(
        evalHour = patch.evalHour?.let { policy.evalHour },
        morningReflectHour = patch.morningReflectHour?.let { policy.morningReflectHour },
        lateStartHour = patch.lateStartHour?.let { policy.lateStartHour },
        lateEndHour = patch.lateEndHour?.let { policy.lateEndHour },
        radarCooldownDays = patch.radarCooldownDays?.let { policy.radarCooldownDays },
        doWinWindow = patch.doWinWindow?.let { policy.doWinWindow },
        pendingTtlDays = patch.pendingTtlDays?.let { policy.pendingTtlDays },
        habitId = if (patch.habitId != null && habitAutoMinutes != null) patch.habitId else null,
        autoMinutes = if (patch.habitId != null && habitAutoMinutes != null) habitAutoMinutes else null,
    )

    /** Pure helper: concise human-readable diff for proposal cards. */
    fun describePatch(policy: Policy, patch: PolicyPatch, habitName: String? = null, prevAutoMinutes: Int? = null): List<String> =
        buildList {
            patch.evalHour?.let { add("Day ends for check-ins: ${policy.evalHour}:00 → ${it}:00") }
            patch.morningReflectHour?.let { add("Morning reflection hour: ${policy.morningReflectHour}:00 → ${it}:00") }
            patch.lateStartHour?.let { add("Late-night window start: ${policy.lateStartHour}:00 → ${it}:00") }
            patch.lateEndHour?.let { add("Late-night window end: ${policy.lateEndHour}:00 → ${it}:00") }
            patch.radarCooldownDays?.let { add("Radar cooldown: ${policy.radarCooldownDays}d → ${it}d") }
            patch.doWinWindow?.let { add("Win check-in window: ${policy.doWinWindow}d → ${it}d") }
            patch.pendingTtlDays?.let { add("Unanswered check-in TTL: ${policy.pendingTtlDays}d → ${it}d") }
            if (patch.habitId != null && patch.autoMinutes != null) {
                val label = habitName ?: patch.habitId
                val from = prevAutoMinutes?.let { "${it}m → " } ?: ""
                add("$label auto threshold: $from${patch.autoMinutes}m")
            }
        }

    fun newId(): String = "exp-" + UUID.randomUUID().toString().take(8)

    private fun updateProposalStatusLocked(proposal: Proposal, status: ProposalStatus) {
        val updated = proposal.copy(status = status)
        proposalsFile.appendText(JournalStore.json.encodeToString(Proposal.serializer(), updated) + "\n")
        _proposals.value = _proposals.value.map { if (it.id == proposal.id) updated else it }
    }

    private fun appendHistory(entry: PolicyHistoryEntry) {
        historyFile.appendText(JournalStore.json.encodeToString(PolicyHistoryEntry.serializer(), entry) + "\n")
    }

    private fun writePolicyAtomically(policy: Policy) {
        val tmp = File(dir, "policy.json.tmp")
        tmp.writeText(JournalStore.json.encodeToString(Policy.serializer(), policy) + "\n")
        if (!tmp.renameTo(policyFile)) {
            policyFile.writeText(tmp.readText())
            tmp.delete()
        }
    }

    private fun loadProposals(): List<Proposal> {
        if (!proposalsFile.exists()) return emptyList()
        val map = LinkedHashMap<String, Proposal>()
        proposalsFile.readLines().filter { it.isNotBlank() }.forEach { line ->
            runCatching { JournalStore.json.decodeFromString(Proposal.serializer(), line) }.getOrNull()
                ?.let { map[it.id] = it }
        }
        return map.values.toList()
    }
}
