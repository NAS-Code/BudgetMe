package com.budgetme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.YearMonth

// Made-up amounts (public repo). A $300 TV: $200 saved in October, $100 in November, bought in November.
class SavingsTest {
    private val nov = YearMonth.of(2026, 11)
    private val today = LocalDate.of(2026, 11, 20)
    private fun line(id: Long, month: String, section: String, name: String, actual: Long?) = Line(id, month, section, name, null, actual, id.toInt())
    private val carry = line(1, "2026-11", "income", "Extra Leftover", 100000)
    private val pay = line(2, "2026-11", "income", "Paycheck 1st", 200000)
    private val rent = line(3, "2026-11", "fixed", "Rent", 150000)
    private val octSave = line(4, "2026-10", "fixed", "Save: TV", 20000)
    private val novSave = line(5, "2026-11", "fixed", "Save: TV", 10000)
    private fun bank(id: String, cents: Long, date: String, raw: String) = FeedTxn(id, BANK_ACCOUNT, cents, LocalDate.parse(date), cleanMerchant(raw), raw, false, null)
    private val usual = listOf(bank("p1", -200000, "2026-11-01", "ACME CORP PAYROLL"), bank("r1", 150000, "2026-11-02", "OAK PROPERTY MGMT"))
    // October's $200 stayed in the bank: the bank started November $200 above BudgetMe's carry-over
    private val bankStart = 100000L + 20000

    private fun check(feed: List<FeedTxn>, lines: List<Line>, sv: SavingsState): Reconciliation {
        val bankNow = bankStart - feed.sumOf { it.cents }
        val r = reconcile(nov, bankNow, feed, balance(lines, emptyList(), emptyList(), null), emptyList(), emptyList(), emptyList(), lines, today, savings = sv)
        assertEquals("differences add up to the gap", r.gap, r.diffs.sumOf { it.cents })
        assertEquals("nothing to fix: ${r.diffs}", 0L, r.off)
        assertTrue(r.items.isEmpty())
        return r
    }

    @Test fun aFinishedBucketsLinesAreDeletedTogether() {
        val stopped = settleLine("TV", 30000, 0, "2026-11", 9)!!  // Stop saving: all of it back as income
        val lines = listOf(octSave, novSave, stopped, line(6, "2026-11", "fixed", "Rent", 150000))
        // still saving: a Save line alone (that just takes the money back)
        assertEquals(listOf(novSave), linesToDelete(novSave, lines, listOf("TV"), emptySet()))
        // done (Stop saving): every TV line, from either end, nothing else
        assertEquals(setOf(octSave, novSave, stopped), linesToDelete(novSave, lines, emptyList(), emptySet())!!.toSet())
        assertEquals(setOf(octSave, novSave, stopped), linesToDelete(stopped, lines, emptyList(), emptySet())!!.toSet())
        // paid for a purchase: can't be deleted
        assertEquals(null, linesToDelete(novSave, lines, emptyList(), setOf("TV")))
        // an ordinary line is just itself
        assertEquals(listOf(lines[3]), linesToDelete(lines[3], lines, emptyList(), emptySet()))
        assertEquals("TV", bucketName(stopped))
    }

    @Test fun savingIsInTheBankButNotInBudgetMe() {
        val sv = savingsState(listOf(Bucket("TV", 30000)), listOf(octSave, novSave), emptyList(), "2026-11")
        assertEquals(SavingsState(30000, 20000, emptyList(), listOf("TV")), sv)
        val r = check(usual, listOf(carry, pay, rent, novSave), sv)
        assertEquals(30000L, r.gap); assertEquals("Set aside: TV", r.saved.single().label)
        assertEquals(30000L, savedIn("tv", listOf(octSave, novSave)))
    }

    @Test fun boughtWithTheDebitCardForLessThanSaved() {
        val tv = Txn(id = 9, source = "alert", account = BANK_ACCOUNT, rawDescriptor = "", merchant = "Screen Shop", amountCents = 27000,
            date = "2026-11-15", budgetMonth = "2026-11", status = "saved_buy", tier = "saved:TV", feedId = "tv")
        val leftover = settleLine("TV", 30000, 27000, "2026-11", 9)!!
        assertEquals("income" to 3000L, leftover.section to leftover.actualCents)
        val sv = savingsState(emptyList(), listOf(octSave, novSave), listOf(tv), "2026-11")
        check(usual + bank("tv", 27000, "2026-11-15", "SCREEN SHOP"), listOf(carry, pay, rent, novSave, leftover), sv)
    }

    @Test fun boughtOnTheCardForMoreThanSaved() {
        val tv = Txn(id = 9, source = "alert", account = CARD_ACCOUNT, rawDescriptor = "", merchant = "Screen Shop", amountCents = 32000,
            date = "2026-11-15", budgetMonth = "2026-11", status = "saved_buy", tier = "saved:TV")
        val over = settleLine("TV", 30000, 32000, "2026-11", 9)!!
        assertEquals("fixed" to 2000L, over.section to over.actualCents)
        val sv = savingsState(emptyList(), listOf(octSave, novSave), listOf(tv), "2026-11")
        val r = check(usual, listOf(carry, pay, rent, novSave, over), sv)
        assertEquals(32000L, r.onItsWay.single().cents)  // until the card is paid
        assertEquals(null, settleLine("TV", 30000, 30000, "2026-11", 9))
    }
}
