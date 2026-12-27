package com.fugazi.app.evolve

import com.fugazi.app.journal.AutoRule
import com.fugazi.app.journal.AutoType
import com.fugazi.app.journal.Habit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class EvolveTest {

    @Test
    fun patchClampsAndRevertsCleanly() {
        val base = Policy(evalHour = 19, radarCooldownDays = 7, pendingTtlDays = 7)
        val patch = PolicyPatch(evalHour = 99, radarCooldownDays = 1, pendingTtlDays = 10)
        val snapshot = PolicyStore.snapshotPrevious(base, patch)
        val applied = PolicyStore.applyPatch(base, patch)

        assertEquals(23, applied.evalHour)
        assertEquals(3, applied.radarCooldownDays)
        assertEquals(10, applied.pendingTtlDays)

        val reverted = PolicyStore.applyPatch(applied, snapshot)
        assertEquals(base, reverted)
    }

    @Test
    fun describePatchFormatsPolicyAndHabitDiffs() {
        val base = Policy(evalHour = 19)
        val patch = PolicyPatch(evalHour = 21, habitId = "walk", autoMinutes = 20)
        val lines = PolicyStore.describePatch(base, patch, habitName = "Walk", prevAutoMinutes = 30)
        assertEquals(
            listOf(
                "Day ends for check-ins: 19:00 → 21:00",
                "Walk auto threshold: 30m → 20m",
            ),
            lines,
        )
    }

    @Test
    fun usageSummarizeAggregatesWindowOnly() {
        val today = LocalDate.of(2026, 12, 27)
        val events = listOf(
            UsageEvent("t1", "2026-12-01", UsageType.TAB_OPEN, target = "habits"),
            UsageEvent("t2", "2026-12-25", UsageType.TAB_OPEN, target = "thoughts"),
            UsageEvent("t3", "2026-12-26", UsageType.TAB_OPEN, target = "thoughts"),
            UsageEvent("t4", "2026-12-26", UsageType.CHECKIN_ANSWER, target = "vitb", value = 1),
            UsageEvent("t5", "2026-12-27", UsageType.CHECKIN_DISMISS, target = "radar", value = 0),
            UsageEvent("t6", "2026-12-27", UsageType.REFLECTION_FEEDBACK, target = "2026-12-26", value = 1),
            UsageEvent("t7", "2026-12-27", UsageType.FEEDBACK, text = "Check-ins feel too early"),
        )
        val out = AppUsageLog.summarize(events, today.minusDays(6), today)
        assertTrue(out.contains("thoughts=2"))
        assertTrue(!out.contains("habits="))
        assertTrue(out.contains("Check-ins: 1 answered, 1 dismissed"))
        assertTrue(out.contains("Reflection ratings: 1 helpful, 0 not helpful"))
        assertTrue(out.contains("Check-ins feel too early"))
    }

    @Test
    fun parseResponseFiltersNoOpsAndUnknownHabitsAndCapsAtTwo() {
        val habits = listOf(
            Habit(id = "walk", name = "Walk", auto = AutoRule(AutoType.WALK, 30), created = "2026-12-01"),
            Habit(id = "read", name = "Read", created = "2026-12-01"),
        )
        val json = """
            {
              "summary": "Late check-ins get dismissed often.",
              "reviews": [{"experimentId": "exp-1", "verdict": "keep", "reason": "Higher reply rate"}],
              "proposals": [
                {
                  "title": "No-op evalHour",
                  "rationale": "Same as current value",
                  "hypothesis": "none",
                  "durationDays": 7,
                  "metric": "none",
                  "patch": {"evalHour": 19}
                },
                {
                  "title": "Invalid habit auto",
                  "rationale": "No auto rule on read",
                  "hypothesis": "none",
                  "durationDays": 7,
                  "metric": "none",
                  "patch": {"habitId": "read", "autoMinutes": 20}
                },
                {
                  "title": "Later check-in cutoff",
                  "rationale": "You log habits after 20:00",
                  "hypothesis": "Fewer premature ladder pings",
                  "durationDays": 7,
                  "metric": "check-in answer rate",
                  "patch": {"evalHour": 21}
                },
                {
                  "title": "Shorter walk threshold",
                  "rationale": "Observed 20-25m walks missed",
                  "hypothesis": "More accurate auto-marking",
                  "durationDays": 10,
                  "metric": "manual overrides",
                  "patch": {"habitId": "walk", "autoMinutes": 20}
                },
                {
                  "title": "Third valid proposal ignored",
                  "rationale": "Exceeds cap",
                  "hypothesis": "none",
                  "durationDays": 5,
                  "metric": "none",
                  "patch": {"pendingTtlDays": 4}
                }
              ]
            }
        """.trimIndent()

        var seq = 0
        val res = Evolver.parseResponse(json, Policy(), habits, nowId = { "exp-${++seq}" }, stamp = "2026-12-27T10:00:00")
        assertEquals("Late check-ins get dismissed often.", res.summary)
        assertEquals(1, res.reviews.size)
        assertEquals(2, res.proposals.size)
        assertEquals("exp-1", res.proposals[0].id)
        assertEquals(21, res.proposals[0].patch.evalHour)
        assertEquals("walk", res.proposals[1].patch.habitId)
        assertEquals(20, res.proposals[1].patch.autoMinutes)
    }
}
