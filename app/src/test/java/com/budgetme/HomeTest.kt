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

    @Test fun streakCountsDaysInARowEndingTodayOrYesterday() {
        val today = LocalDate.of(2026, 12, 10)
        val days = setOf("2026-12-07", "2026-12-08", "2026-12-09")
        assertEquals(3, streakDays(days, today))  // today isn't done yet
        assertEquals(4, streakDays(days + "2026-12-10", today))
        assertEquals(0, streakDays(setOf("2026-12-07"), today))  // a missed day ends it
    }
}
