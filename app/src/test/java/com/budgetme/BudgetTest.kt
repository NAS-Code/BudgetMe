package com.budgetme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BudgetTest {
    private val cats = categoriesFromJson(File("../config/categories.json").readText()).filter { !it.archived }

    private fun t(id: Long, cents: Long, account: String, paid: Boolean = false, date: String = "2026-10-0${id % 9 + 1}") =
        Txn(id = id, source = "alert", account = account, rawDescriptor = "", merchant = "M$id", amountCents = cents, date = date,
            budgetMonth = "2026-10", categoryId = "fun", status = "confirmed", cardPaid = paid)
    private fun line(id: Long, section: String, name: String, est: Long?, act: Long?, hash: String? = null, deleted: Boolean = false, onCard: Boolean = false) =
        Line(id, "2026-10", section, name, est, act, id.toInt(), hash, deleted, onCard)

    @Test fun balanceIsTheTrackersM14() {
        val lines = listOf(line(1, "income", "Paycheck 1st", 270000, 268000), line(2, "income", "Extra Leftover", null, 50000),
            line(3, "fixed", "Rent", 180000, 180000), line(4, "fixed", "Internet", 5000, null), line(5, "fixed", "Spotify", 1299, 1299, onCard = true))
        val filed = listOf(t(1, 2000, BANK_ACCOUNT), t(2, 3000, CARD_ACCOUNT), t(3, 4000, CARD_ACCOUNT, paid = true))
        val b = balance(lines, filed, unfiled = listOf(t(4, 500, BANK_ACCOUNT), t(5, 900, CARD_ACCOUNT)), prevBalance = 999)
        assertEquals(50000L, b.carryIn)                       // the carry-over line beats the computed previous balance
        assertEquals(50000L + 268000 - 180000 - 2000 - 4000 - 500, b.total)   // unpaid card charge and unfiled card alert excluded
        assertEquals(b.surplus - 3000 - 1299 - 500, b.surplusWithCard)  // card (incl. the bill on card) and Inbox counted here
        assertEquals(999L, balance(lines.filter { it.id != 2L }, filed, emptyList(), 999).carryIn)
    }

    @Test fun theAccountTransfersLineIsForTheSheetOnly() {
        // $90 moved out, $30 moved back in: the sheet's line says -$60; the app counts the transfers themselves, once
        val out = t(1, 9000, BANK_ACCOUNT).copy(status = "transfer_filed"); val back = t(2, -3000, BANK_ACCOUNT).copy(status = "transfer_filed")
        assertEquals(-6000L, transfersLineCents(listOf(out, back)))
        val lines = listOf(line(1, "income", "Extra Leftover", 0, 50000), line(2, "income", TRANSFERS_LINE, null, -6000))
        val b = balance(lines, emptyList(), emptyList(), null, transfers = listOf(out, back))
        assertEquals(44000L, b.total); assertEquals(0L, b.income)
        assertTrue(depositGuess(lines, 1000, "deposit").none(::isTransfersLine))
    }

    @Test fun aCardRefundLowersWhatsOwed() {
        val charge = t(1, 4000, CARD_ACCOUNT); val refund = t(2, -1500, CARD_ACCOUNT)
        assertEquals(0L, bankPart(refund)); assertEquals(-1500L, cardPart(refund))
        assertEquals(2500L, cardItems(listOf(charge, refund), emptyList()).sumOf { it.cents })
        assertEquals(-1500L, bankPart(refund.copy(cardPaid = true)))  // paid off: the bank paid that much less
    }

    @Test fun paymentPicksOldestFirstOrSkipsOneLargeCharge() {
        val unpaid = cardItems(listOf(t(1, 1000, CARD_ACCOUNT, date = "2026-09-01"), t(2, 50000, CARD_ACCOUNT, date = "2026-09-05"),
            t(3, 2000, CARD_ACCOUNT, date = "2026-09-09"), t(4, 700, CARD_ACCOUNT, date = "2026-10-02")),
            listOf(line(9, "fixed", "Spotify", 1299, 1299, onCard = true)))   // a bill on the card, dated the 1st of its month
        assertEquals(setOf("t1", "t2", "t3"), pickPayment(unpaid, 53000))       // the full statement
        assertEquals(setOf("t1", "t3"), pickPayment(unpaid, 3000))              // paid around the big one
        assertEquals(setOf("t1"), pickPayment(unpaid, 1500))                    // no exact match: oldest while it fits
        assertEquals(setOf("t1", "t2", "t3", "l9"), pickPayment(unpaid, 54299))
    }

    @Test fun linesSyncBothWays() {
        fun row(r: Int, name: String, est: Long?, act: Long?, id: Long? = null) = SheetLine("October 2026", "2026-10", "fixed", r, name, est, act, id)
        val agreed = lineState("Rent", 180000, null, false)
        // app filled in the actual; the sheet didn't change: write it
        planLines(listOf(row(25, "Rent", 180000, null, 1)), listOf(line(1, "fixed", "Rent", 180000, 180000, agreed)), setOf("2026-10")).let {
            assertEquals(1L, it.write.single().second.id)
        }
        // the sheet filled it in: the sheet wins
        planLines(listOf(row(25, "Rent", 180000, 180000, 1)), listOf(line(1, "fixed", "Rent", 180000, null, agreed)), setOf("2026-10")).let {
            assertEquals(1L, it.fromSheet.single().second!!.id)
        }
        // first sync: an app line links to the sheet row with the same name; an unknown row is imported; an app-only line is pushed
        planLines(listOf(row(25, "rent", 180000, null), row(26, "Gym", 10000, null)),
            listOf(line(1, "fixed", "Rent", 180000, null), line(2, "fixed", "Spotify", 1299, null)), setOf("2026-10")).let {
            assertEquals(listOf(1L, null), it.fromSheet.map { p -> p.second?.id })
            assertEquals(listOf(2L), it.push.map { l -> l.id })
        }
        // deleted in the app: clear the row; gone from the sheet: remove the line
        planLines(listOf(row(25, "Rent", 180000, null, 1)), listOf(line(1, "fixed", "Rent", 180000, null, agreed, deleted = true),
            line(2, "fixed", "Gym", 10000, null, "x")), setOf("2026-10")).let {
            assertEquals(listOf(25), it.clear.map { r -> r.row }); assertEquals(setOf(1L, 2L), it.remove.map { l -> l.id }.toSet())
        }
        // id from another install (new phone): a new line, not a clear
        planLines(listOf(row(25, "Rent", 180000, null, 9)), emptyList(), setOf("2026-10")).let {
            assertTrue(it.clear.isEmpty()); assertEquals(listOf(null), it.fromSheet.map { p -> p.first.lineId })
        }
    }

    @Test fun readsIncomeMonthlyAndSumRanges() {
        val values = listOf(
            listOf("", "INCOME"),
            listOf("", "DESCRIPTION", "DATE", "", "ESTIMATE", "ACTUAL"),
            listOf("", "Paycheck 1st", "", "", 2700, 2680.5),
            listOf("", "Extra Leftover", "", "", 0, 500),
            listOf(),
            listOf("", "", "", "TOTAL", 2700, 3180.5),
            listOf("", "MONTHLY EXPENSES"),
            listOf("", "DESCRIPTION", "DATE", "", "ESTIMATE", "WellsFargo"),
            listOf(),
            listOf("#L4", "Rent", "", "", 1800, ""),
            listOf(),
            listOf(),
            listOf("", "", "", "TOTAL"),
            listOf("", "Week 1 Fun", "DATE", "", "Credit Card", "WellsFargo"),
            listOf("", "Corner Bar", "", "", 24.5, ""),
            listOf("", "Arcade", "", "", "", 10),
            listOf(),
            listOf("", "", "", "TOTAL", 200),
        )
        val formulas = List(values.size) { i -> listOf(null, null, null, null, null, when (i + 1) { 13 -> "=SUM(F10:F11)"; 18 -> "=SUM(F15:F17)"; else -> null }) }
        val tab = parseTab("October 2026", "2026-10", values, cats, formulas)
        assertEquals(listOf("income" to "Paycheck 1st", "income" to "Extra Leftover", "fixed" to "Rent"), tab.lines.map { it.section to it.name })
        assertEquals(268050L, tab.lines[0].actual); assertEquals(4L, tab.lines[2].lineId)
        assertEquals(listOf(11), tab.lineSections[1].free)   // rows 9 and 12 are outside the TOTAL's SUM(F10:F11)
        assertEquals(listOf(17), tab.sections.single().free)
        val (bar, arcade) = tab.rows
        assertTrue(bar.onCard && !arcade.onCard)
        // an app card charge the user moved to the bank column comes back as paid off
        val charge = Txn(id = 9, source = "alert", account = CARD_ACCOUNT, rawDescriptor = "", merchant = "Arcade", amountCents = 1000,
            date = "2026-10-15", budgetMonth = "2026-10", categoryId = "fun", funWeek = 1, status = "confirmed")
        assertTrue(Sheets.txnFromRow(arcade, charge).cardPaid)
    }

    @Test fun readsTheOctober2026Layout() {
        // Estimate column added: E Estimate, F Credit Card, G WellsFargo (Income: E ESTIMATE, G ACTUAL)
        val values = listOf(
            listOf("App ID"),
            listOf("", "INCOME"),
            listOf("", "DESCRIPTION", "DATE", "", "ESTIMATE", "", "ACTUAL"),
            listOf("#L1", "Paycheck 1st", "", "", 3100.00, "", 3050.50),
            listOf("", "", "", "TOTAL", 3100.00, "", 3050.50),
            listOf("", "Transportation", "DATE", "", "Estimate", "Credit Card", "WellsFargo"),
            listOf("", "Subway", "", "", 150),                       // a planned amount, not a charge
            listOf("#5", "Citi Bike", "", "", "", 1.47),              // on the card
            listOf("#6", "Citi Bike", 46310, "", "", 1.00, 2.94),     // partly paid: 1.00 still owed, 2.94 paid
            listOf("", "Train", "", "", "", "", 10.25),               // from Wells Fargo
            listOf(),
            listOf("", "", "", "TOTAL", 150, 4.41, 13.19),
        )
        val formulas = List(values.size) { i -> if (i + 1 == 12) listOf(null, null, null, null, null, "=SUM(F7:F11)", "=SUM(G7:G11)") else emptyList() }
        val tab = parseTab("October 2026", "2026-10", values, cats, formulas)
        assertEquals(305050L, tab.lines.single().actual)
        assertEquals(310000L, tab.lines.single().estimate)
        val (sub, onCard, paid, train) = tab.rows
        assertEquals(null, sub.cents)                                 // the estimate is never read as a purchase
        assertTrue(onCard.onCard && onCard.cents == 147L)
        assertTrue(!paid.onCard && paid.paidCents == 294L && paid.cents == 394L)
        assertTrue(!train.onCard && train.paidCents == null && train.account == BANK_ACCOUNT)
        assertEquals(Cols(2, 4, 5, 6), tab.sections.single().cols)
        assertEquals(listOf(11), tab.sections.single().free)
        Sheets.txnFromRow(paid).let { assertTrue(!it.cardPaid && it.cardPaidCents == 294L && it.amountCents == 394L) }
    }

    @Test fun sectionsWithoutABankColumnAreLeftAlone() {
        val tab = parseTab("October 2026", "2026-10", listOf(listOf("", "Transportation", "DATE", "", "Estimate", "Credit Card", "Bank"),
            listOf("#5", "Citi Bike", "", "", "", 1.47), listOf("", "", "", "TOTAL")), cats)
        assertTrue(tab.sections.isEmpty() && tab.rows.isEmpty())
        assertEquals(listOf("Transportation"), tab.skipped)
    }

    @Test fun monthlyBillsOnTheCardWorkLikePurchases() {
        val values = listOf(
            listOf("", "MONTHLY EXPENSES"),
            listOf("", "DESCRIPTION", "DATE", "", "ESTIMATE", "Credit Card", "WellsFargo"),
            listOf("#L1", "Spotify", "", "", 12.99, 12.99, ""),   // on the card
            listOf("#L2", "Rent", "", "", 1800, "", 1800),         // paid from Wells Fargo
            listOf("", "", "", "TOTAL"),
        )
        val (spotify, rent) = parseTab("October 2026", "2026-10", values, cats).lines
        assertTrue(spotify.onCard && spotify.actual == 1299L)
        assertTrue(!rent.onCard && rent.actual == 180000L)
        // the app paying it off is an app-side change: the row gets rewritten (moved to WellsFargo)
        val l = line(1, "fixed", "Spotify", 1299, 1299, hash = lineState(spotify), onCard = false)
        assertEquals(1L, planLines(listOf(spotify), listOf(l), setOf("2026-10")).write.single().second.id)
    }

    @Test fun totalSurplusIsTheTrackersN47() {
        // N47: paychecks (+ Venmo) minus bills and budgeted categories paid from Wells Fargo; Work Expenses and one-offs left out
        val lines = listOf(line(1, "income", "Paycheck 1st", 310000, 305050).copy(inSurplus = true),
            line(2, "income", "Paycheck 2nd", 300000, 305050).copy(inSurplus = true),
            line(3, "income", "Other", null, 7500), line(4, "income", "Extra Leftover", null, 42000),
            line(5, "fixed", "Rent", 180000, 180000), line(6, "fixed", "Spotify", 1299, 1299, onCard = true))
        val work = t(7, 4000, BANK_ACCOUNT).copy(categoryId = "work_expenses")
        val filed = listOf(t(1, 2000, BANK_ACCOUNT), t(2, 3000, CARD_ACCOUNT), work)
        val b = balance(lines, filed, emptyList(), null, budgeted = setOf("fun", "grocery_food"))
        assertEquals(305050L * 2 - 180000 - 2000, b.surplus)
        assertEquals(b.surplus - 3000 - 1299, b.surplusWithCard)
        assertEquals(42000L + 305050 * 2 + 7500 - 180000 - 2000 - 4000, b.total)   // the bank balance still counts everything
        assertTrue(defaultInSurplus("income", "Paycheck 1st", 310000) && !defaultInSurplus("income", "Other", 0) &&
            !defaultInSurplus("income", "Monthly Surplus", -13116))
    }

    @Test fun depositsCountAndGoToTheLikelyLine() {
        val lines = listOf(line(1, "income", "Paycheck 1st", 310000, 305050), line(2, "income", "Paycheck 2nd", 300000, null),
            line(3, "income", "Refunds", null, null), line(4, "income", "Other", null, null), line(5, "income", "Extra Leftover", null, 42000))
        assertEquals(listOf(2L, 1L, 3L, 4L), depositGuess(lines, 298000, "paycheck").map { it.id })   // the empty paycheck line first
        assertEquals(4L, depositGuess(lines, 4500, "deposit").first().id)                          // a one-off: the catch-all line
        val deposit = t(9, 4500, BANK_ACCOUNT).copy(status = "deposit", categoryId = null)
        val b = balance(lines, emptyList(), emptyList(), null, deposits = listOf(deposit))
        assertEquals(42000L + 305050 + 4500, b.total)                                               // already in the account
        assertEquals(305050L, b.income)                                                             // not income until filed
    }

    @Test fun carryOverSplitsIntoSurplusAndLeftover() {
        // the sheet: Monthly Surplus = MAX(0, last month's surplus), Extra Leftover = last month's balance - that
        val lines = listOf(line(1, "income", "Monthly Surplus", null, 0), line(2, "income", "Extra Leftover", null, 42000),
            line(3, "income", "Paycheck", 300000, 300000))
        val b = balance(lines, emptyList(), emptyList(), prevBalance = null, prevSurplus = -15000)
        assertEquals(42000L, b.carryIn)            // both rows together: last month's balance
        assertEquals(57000L, b.leftoverIn)         // in the app the deficit shows: -150.00 surplus, 570.00 leftover
        assertEquals(300000L, b.income)            // neither row is income

        val prev = listOf(listOf(null, null, null, null, null, null, null, null, null, null, null, "BANK SUMMARY"),
            listOf(null, null, null, null, null, null, null, null, null, null, null, "Total", null, "=N12-N13"),
            listOf(null, null, null, "TOTAL", "=SUM(E7:E18)"),
            listOf(null, null, null, null, null, null, null, null, null, null, null, "Total Surplus", null, "=N33+SUM(N34:N44)"))
        assertEquals("=MAX(0, 'October 2026'!N4)" to "='October 2026'!N2 - G9", carryOverFormulas("October 2026", prev, "G9"))
    }

    @Test fun payScheduleDecidesPaycheckLines() {
        val nov = java.time.YearMonth.parse("2026-11"); val anchor = java.time.LocalDate.parse("2026-10-02")   // a Friday payday
        assertEquals(1, paychecksIn(nov, PaySchedule.MONTHLY, null))
        assertEquals(2, paychecksIn(nov, PaySchedule.SEMIMONTHLY, null))
        assertEquals(2, paychecksIn(nov, PaySchedule.BIWEEKLY, anchor))                           // Nov 13, 27
        assertEquals(3, paychecksIn(java.time.YearMonth.parse("2027-04"), PaySchedule.BIWEEKLY, anchor))  // Apr 2, 16, 30
        assertEquals(4, paychecksIn(nov, PaySchedule.WEEKLY, anchor))

        val lines = listOf(line(1, "income", "Paycheck 1", 300000, 300000), line(2, "income", "Paycheck 2", 300000, null),
            line(3, "income", "Other", null, null))
        val (add, remove) = paycheckChanges(lines, "2026-10", 3)
        assertEquals(listOf("Paycheck 3"), add.map { it.name }); assertEquals(300000L, add.single().estimateCents); assertTrue(add.single().inSurplus)
        assertTrue(remove.isEmpty())
        val (add2, remove2) = paycheckChanges(lines + line(4, "income", "Paycheck 3", 300000, null), "2026-10", 2)
        assertTrue(add2.isEmpty()); assertEquals(listOf(4L), remove2.map { it.id })                  // only an unpaid extra goes
        assertEquals(listOf("Paycheck 1", "Paycheck 2"), paycheckChanges(emptyList(), "2026-10", 2).first.map { it.name })
        // paychecks under other names already count: nothing added
        val named = listOf(line(1, "income", "Employer 1st", 300000, null).copy(inSurplus = true), line(2, "income", "Employer 2nd", 300000, null).copy(inSurplus = true))
        assertTrue(paycheckChanges(named, "2026-11", 2).first.isEmpty())
        assertEquals(listOf("Paycheck 3"), paycheckChanges(named, "2026-11", 3).first.map { it.name })
    }

    @Test fun endOfMonthPaycheckGoesToNextMonth() {
        val paid = listOf(line(1, "income", "Paycheck 1", 300000, 300000).copy(inSurplus = true), line(2, "income", "Paycheck 2", 300000, 300000).copy(inSurplus = true))
        assertTrue(paycheckGoesToNextMonth(paid))                                        // both in: the next one is next month's
        assertTrue(!paycheckGoesToNextMonth(paid.take(1) + line(2, "income", "Paycheck 2", 300000, null).copy(inSurplus = true)))
        assertTrue(!paycheckGoesToNextMonth(emptyList()))
    }

    @Test fun aFreshTemplateRowDoesNotWipeTheAppsAmount() {
        val row = SheetLine("November 2026", "2026-10", "income", 7, "Paycheck 1", 300000, null, null)   // just copied from TEMPLATE
        val plan = planLines(listOf(row), listOf(line(1, "income", "Paycheck 1", 300000, 298000)), setOf("2026-10"))
        assertEquals(1L, plan.write.single().second.id); assertTrue(plan.fromSheet.isEmpty())
    }

    @Test fun partialCardPayments() {
        val lsu = t(1, 4382, CARD_ACCOUNT, date = "2026-10-24").copy(cardPaidCents = 1463)
        assertEquals(1463L, bankPart(lsu)); assertEquals(2919L, cardPart(lsu))
        val b = balance(emptyList(), listOf(lsu), emptyList(), prevBalance = 0)
        assertEquals(-1463L, b.total)                                    // only the paid part has left the bank
        assertEquals(2919L, b.spentCard)

        // $250 against charges that can't add up to it exactly: the rest goes toward the next charge in line
        val items = cardItems(listOf(t(2, 23537, CARD_ACCOUNT, date = "2026-10-15"), t(3, 4382, CARD_ACCOUNT, date = "2026-10-23")), emptyList())
        val picked = pickPayment(items, 25000)
        assertEquals(setOf("t2"), picked)
        val (item, cents) = partialPayment(items, picked, 25000)!!
        assertEquals("t3", item.key); assertEquals(1463L, cents)
        assertEquals(null, partialPayment(items, setOf("t2", "t3"), 25000))  // ticked more than paid: nothing to split

        // the sheet row: both columns = partly paid, and it reads back as the same state
        val values = listOf(listOf("", "Week 4 Fun", "DATE", "", "Estimate", "Credit Card", "WellsFargo"),
            listOf("#1", "LSU", "", "", "", 29.19, 14.63), listOf("", "", "", "TOTAL"))
        val row = parseTab("October 2026", "2026-10", values, cats).rows.single()
        assertEquals(4382L, row.cents); assertEquals(1463L, row.paidCents); assertEquals(2919L, row.cardCents)
        val fromRow = Sheets.txnFromRow(row, lsu.copy(cardPaidCents = 0))
        assertEquals(1463L, fromRow.cardPaidCents); assertTrue(!fromRow.cardPaid)
        assertEquals(rowState(row), txnState(fromRow))
    }

    @Test fun weekRollover() {
        val spent = listOf(2000L, 6000L, 0L, 0L)                                // $40 budget a week
        assertEquals(listOf(4000L, 4000L, 4000L, 4000L), weekBudgets(16000, spent, rollover = false))
        assertEquals(listOf(4000L, 6000L, 4000L, 8000L), weekBudgets(16000, spent, rollover = true))  // wk 1 left $20; wk 2 used all $60
        assertEquals(listOf(4000L, 6000L, 4000L, 4000L), weekBudgets(16000, spent, rollover = true, finished = 2))  // wk 3 not over yet
        assertEquals(listOf(4000L, 2000L), weekBudgets(8000, listOf(6000L, 0L), rollover = true))     // overspending carries too
        assertEquals(25003L, weekBudgets(25003, List(5) { 0L }, rollover = false).sum())          // no cents lost to the split
    }

    @Test fun currentFunWeek() {
        val oct = java.time.YearMonth.of(2026, 10)
        val txns = listOf(t(1, 5000, BANK_ACCOUNT).copy(funWeek = 1))
        val weeks = weekStatuses(oct, 100000, txns, rollover = true, today = java.time.LocalDate.of(2026, 10, 7))
        assertEquals(5, weeks.size)
        val now = currentWeek(weeks, java.time.LocalDate.of(2026, 10, 7))!!
        assertEquals(2, now.week)                                    // Wed after the Oct 3-4 weekend leads up to Oct 10-11
        assertEquals(20000L + 15000, now.budget)                     // $200 share + $150 left from week 1
        assertEquals(5, currentWeek(weeks, java.time.LocalDate.of(2026, 11, 3))!!.week)
    }

    @Test fun upcomingBills() {
        val nov = java.time.YearMonth.of(2026, 11); val today = java.time.LocalDate.of(2026, 11, 3)
        val lines = listOf(line(1, "fixed", "Rent", 180000, null), line(2, "fixed", "Internet", 5000, 5000),
            line(3, "fixed", "Phone", 4000, null), line(4, "fixed", "Gym", 3000, null), line(5, "income", "Paycheck 1st", 1, null))
        val days = mapOf("Rent" to 1, "Internet" to 5, "Phone" to 31, "Paycheck 1st" to 15)
        val due = dueBills(lines, nov) { days[it] }
        assertEquals(listOf("Rent", "Phone"), due.map { it.line.name })   // Internet paid, Gym has no day, income isn't a bill
        assertEquals(java.time.LocalDate.of(2026, 11, 30), due[1].due)   // day 31 in a 30-day month
        assertEquals("2 days overdue", dueLabel(due[0].due, today))
        assertEquals("due in 3 days", dueLabel(java.time.LocalDate.of(2026, 11, 6), today))
        assertEquals("due Nov 30", dueLabel(due[1].due, today))
    }

    @Test fun searchAndTrends() {
        val a = t(1, 2500, BANK_ACCOUNT, date = "2026-10-02").copy(merchant = "Corner Store", note = "birthday")
        val b = t(2, 9000, BANK_ACCOUNT, date = "2026-09-20").copy(merchant = "Bike Shop", categoryId = "miscellaneous", budgetMonth = "2026-09")
        val all = listOf(a, b)
        assertEquals(listOf(a), searchTxns(all, "corner", emptySet(), null, null, null))
        assertEquals(listOf(a), searchTxns(all, "BIRTH", emptySet(), null, null, null))          // notes match too
        assertEquals(listOf(b), searchTxns(all, "", setOf("miscellaneous"), null, null, null))
        assertEquals(listOf(a), searchTxns(all, "", emptySet(), java.time.LocalDate.of(2026, 10, 1), null, null))
        assertEquals(listOf(b), searchTxns(all, "", emptySet(), null, 5000, 9000))
        val months = listOf(java.time.YearMonth.of(2026, 9), java.time.YearMonth.of(2026, 10))
        assertEquals(listOf(9000L, 2500L), monthlyTotals(all, setOf("fun", "miscellaneous"), months))
        assertEquals(listOf(0L, 2500L), monthlyTotals(all, setOf("fun"), months))
    }

    @Test fun transfersMoveTheBalanceNotTheSurplus() {
        val lines = listOf(line(1, "income", "Paycheck 1st", 270000, 270000))
        val out = t(1, 15000, BANK_ACCOUNT).copy(categoryId = null, status = "transfer_filed")
        val back = t(2, -5000, BANK_ACCOUNT).copy(categoryId = null, status = "transfer")
        val plain = balance(lines, emptyList(), emptyList(), 0)
        val moved = balance(lines, emptyList(), emptyList(), 0, transfers = listOf(out, back))
        assertEquals(plain.total - 10000, moved.total)
        assertEquals(plain.surplus, moved.surplus)
    }

    @Test fun billSuggestionsOfferEveryEqualFitAndLearnedFirst() {
        val vacation = line(1, "fixed", "Vacation Fund", 12000, null); val rainy = line(2, "fixed", "Rainy Day Fund", 12000, null)
        val rent = line(3, "fixed", "Rent", 180000, null); val paid = line(4, "fixed", "Book Club", 12000, 12000)
        val all = listOf(vacation, rainy, rent, paid)
        assertEquals(listOf(vacation, rainy), billSuggestions("Online Transfer To Savings", 12000, all))   // both, not the first
        assertEquals(listOf(rainy, vacation), billSuggestions("Online Transfer To Savings", 12000, all, learned = "Rainy Day Fund"))
        assertEquals(listOf(rent), billSuggestions("Rent Payment Portal", 179000, all))                       // name, and within 10%
        assertEquals(emptyList<Line>(), billSuggestions("Online Transfer To Savings", 4200, all))
    }
}
