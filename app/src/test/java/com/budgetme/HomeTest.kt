package com.budgetme

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.YearMonth

// Made-up budgets (public repo).
class HomeTest {
    private fun cat(id: String, budget: Long?, period: String = "month") =
        Category(id = id, name = id, description = "", budgetCents = budget, period = period, predict = "auto")

    @Test fun safeToSpendSpreadsMonthlyBudgetsOverTheDaysLeft() {
        val cats = listOf(cat("food", 60000), cat("bus", 9000), cat("fun", 80000, "weekend_month"), cat("misc", null))
        // Dec 20: 12 days left, today included; fun is weekend-budgeted, bus is over (counts as 0, not negative)
        val safe = safeToday(cats, mapOf("food" to 36000L, "bus" to 9500L, "fun" to 10000L), YearMonth.of(2026, 12), LocalDate.of(2026, 12, 20))
        assertEquals(24000L / 12, safe)
    }

    @Test fun markerLabelsSitUnderThePaceRingUnlessTheSpendingLineIsThere() {
        // ring at y=100, label 20 tall, gap 10: under it is 110..130, above it is 70..90
        assertEquals(110f, labelY(100f, 20f, 10f, emptyList(), 0f, 300f))           // nothing in the way
        assertEquals(110f, labelY(100f, 20f, 10f, listOf(40f), 0f, 300f))           // the line is far above
        assertEquals(70f, labelY(100f, 20f, 10f, listOf(120f), 0f, 300f))           // the line runs through the spot under it
        assertEquals(110f, labelY(100f, 20f, 10f, listOf(80f, 131f), 0f, 300f))     // both crowded: the roomier one
        assertEquals(280f, labelY(290f, 20f, 10f, emptyList(), 0f, 300f))           // kept inside the chart
    }

    @Test fun streakCountsDaysInARowEndingTodayOrYesterday() {
        val today = LocalDate.of(2026, 12, 10)
        val days = setOf("2026-12-07", "2026-12-08", "2026-12-09")
        assertEquals(3, streakDays(days, today))  // today isn't done yet
        assertEquals(4, streakDays(days + "2026-12-10", today))
        assertEquals(0, streakDays(setOf("2026-12-07"), today))  // a missed day ends it
    }
}
