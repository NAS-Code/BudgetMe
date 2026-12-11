package com.budgetme

import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit
import kotlin.math.abs

// "What's different": the app's bank balance against the bank's, explained item by item. Pure (tested in ReconcileTest).
//
// The bank's balance now, minus this month's bank transactions, is what it had when the month started. So the gap splits
// into the starting balance (the bank's against the carry-over the app used) and this month's items: every bank
// transaction matched to the app's purchases, bills, income and card payments, and whatever doesn't match. The items
// always add up to the whole gap; anything left over is listed as not explained.

enum class DiffKind {
    START,        // starting balance: the bank's on the 1st against the app's carry-over
    OTHER_MONTH,  // the same money on both sides, but counted toward a different month than its bank date (no fix needed)
    CARD_TIMING,  // card payments this month against the card charges marked paid this month (paying last month's charges)
    BANK_ONLY,    // in the bank, not in the app
    APP_ONLY,     // in the app, not in the bank
    AMOUNT,       // in both, different amounts
    HOLD,         // a merchant's temporary charge the bank is holding; BudgetMe doesn't count it, and it clears by itself
    ON_ITS_WAY,   // counted by the app, not by the bank yet: a recorded card payment it hasn't taken, a purchase from the last 3 days
    NEXT_MONTH,   // in the bank this month, counted toward next month (an end-of-month paycheck): no fix needed
    SAVED,        // set aside in a Saving-for bucket: still in the bank, not in BudgetMe's balance
    UNEXPLAINED,  // what's left
}

/**
 * One reason for the gap. cents: how much of (bank - app) it accounts for. feed / txn / line: what it's about, for the fix.
 * betweenMonths: the starting balance, items counted toward another month, and card payments for earlier charges. These
 * move the same money between months and usually cancel out; only their sum says something is off.
 */
data class Diff(val kind: DiffKind, val label: String, val cents: Long, val date: LocalDate? = null,
                val feed: FeedTxn? = null, val txn: Txn? = null, val line: Line? = null, val options: List<Line> = emptyList()) {
    val betweenMonths get() = kind == DiffKind.START || kind == DiffKind.OTHER_MONTH || kind == DiffKind.CARD_TIMING
}

data class Reconciliation(val bankNow: Long, val appNow: Long, val bankStart: Long, val diffs: List<Diff>) {
    val gap get() = bankNow - appNow
    /** Net of the between-months group: 0 when the carry-over agrees with the bank once timing is counted. */
    val betweenMonths get() = diffs.filter { it.betweenMonths }.sumOf { it.cents }
    /** The items to look at: this month's differences (what's on its way is listed apart). */
    val items get() = diffs.filter { !it.betweenMonths && it.kind !in setOf(DiffKind.ON_ITS_WAY, DiffKind.HOLD, DiffKind.NEXT_MONTH, DiffKind.SAVED) }
    val saved get() = diffs.filter { it.kind == DiffKind.SAVED }
    val onItsWay get() = diffs.filter { it.kind == DiffKind.ON_ITS_WAY }
    val holds get() = diffs.filter { it.kind == DiffKind.HOLD }
    val nextMonth get() = diffs.filter { it.kind == DiffKind.NEXT_MONTH }
    /** The gap once what's on its way has arrived: 0 means nothing to fix. */
    val off get() = gap - onItsWay.sumOf { it.cents } - holds.sumOf { it.cents } - nextMonth.sumOf { it.cents } - saved.sumOf { it.cents }
}

// "CHASE CREDIT CRD EPAY ...": a credit card payment leaving the bank account
private val CARD_PAY = Regex("""(?i)credit\s*(?:crd|card)\b|\bcard\s*(?:pmt|payment)\b""")
private const val DAYS = 3L  // a purchase and its bank transaction can be this many days apart

/**
 * bankNow: the checking account's available balance. feed: its transactions from a little before the month started to
 * today (cents > 0 = out), pending ones included, like the balance. b: the app's balance for the month. filed: purchases
 * budgeted to the month. unfiled: Inbox purchases dated in the month. deposits: deposits not filed yet. lines: the month's
 * Income and Monthly lines. ahead: dated this month, counted toward a later one. Bank-account purchases only; card
 * charges count as the card payments that paid them.
 */
fun reconcile(month: YearMonth, bankNow: Long, feed: List<FeedTxn>, b: Balance, filed: List<Txn>, unfiled: List<Txn>,
              deposits: List<Txn>, lines: List<Line>, today: LocalDate, transfers: List<Txn> = emptyList(),
              paymentsOnTheirWay: Long = 0, ahead: List<Txn> = emptyList(), savings: SavingsState = SavingsState()): Reconciliation {
    val first = month.atDay(1)
    val diffs = mutableListOf<Diff>()
    val bankFeed = feed.filter { !it.account.contains("Credit") }
    val inMonth = bankFeed.filter { !it.date.isBefore(first) }
    val bankStart = bankNow + inMonth.sumOf { it.cents }  // undo this month's transactions (out is +cents)
    val unused = bankFeed.toMutableList()
    fun take(f: FeedTxn) = unused.remove(f)

    // --- purchases paid straight from the bank (alerts, the bank feed, Venmo from the bank, typed in) ---
    // a split purchase is one bank charge: the original carries its parts' amounts, the parts aren't matched on their own
    val partsBank = splitSums(filed + unfiled, ::bankPart)
    val direct = (filed + unfiled).filter { it.splitOf == null && !isCard(it) && bankPart(it) + (partsBank[it.id] ?: 0L) != 0L }
    // an item counted in this month whose bank date is last month: the bank's starting balance already has it
    for (t in direct.sortedBy { it.feedId == null }) {
        val cents = bankPart(t) + (partsBank[t.id] ?: 0L)
        val f = unused.firstOrNull { it.id == t.feedId }
            ?: unused.filter { it.cents == cents && within(it.date, t.date) && (it.account == t.account || t.account == "Venmo" || t.account == null) }
                .minByOrNull { (if (nameFits(t.merchant, it.merchant)) 0 else 10) + abs(ChronoUnit.DAYS.between(it.date, LocalDate.parse(t.date))) }
        if (f == null) {
            if (LocalDate.parse(t.date).isBefore(today.minusDays(DAYS)))
                diffs += Diff(DiffKind.APP_ONLY, "${t.merchant} isn't in the bank", cents, LocalDate.parse(t.date), txn = t)
            else diffs += Diff(DiffKind.ON_ITS_WAY, "${t.merchant} hasn't reached the bank yet", cents, LocalDate.parse(t.date), txn = t)
            continue
        }
        take(f)
        if (f.cents != cents) diffs += Diff(DiffKind.AMOUNT, "${t.merchant}: the bank says ${money(f.cents)}, BudgetMe ${money(cents)}",
            cents - f.cents, f.date, feed = f, txn = t)
        if (f.date.isBefore(first))
            diffs += Diff(DiffKind.OTHER_MONTH, "${t.merchant} (${f.date.format(SHORT)}) counts toward ${monthAbbr(month.toString())}", f.cents, f.date, f, t)
    }

    // --- purchases paid from a Saving-for bucket: the Save lines counted them; the bank pays them now (or with the card) ---
    for (t in savings.buys) {
        if (isCard(t)) { if (cardPart(t) != 0L) diffs += Diff(DiffKind.ON_ITS_WAY, "${t.merchant} (from savings) is still on the card", cardPart(t), LocalDate.parse(t.date), txn = t); continue }
        unused.firstOrNull { it.id == t.feedId }?.let(::take)
            ?: unused.filter { it.cents == t.amountCents && within(it.date, t.date) }.minByOrNull { abs(ChronoUnit.DAYS.between(it.date, LocalDate.parse(t.date))) }?.let(::take)
    }
    if (savings.before != 0L) diffs += Diff(DiffKind.OTHER_MONTH, "Set aside for Saving for before ${monthAbbr(month.toString())}", -savings.before)
    if (savings.setAside != 0L) diffs += Diff(DiffKind.SAVED, "Set aside: " + savings.names.joinToString(", ").ifEmpty { "Saving for" }, savings.setAside)

    // --- card payments against card charges marked paid this month ---
    val cardPaid = filed.filter(::isCard).sumOf(::bankPart) + savings.buys.filter(::isCard).sumOf(::bankPart)
    val payments = unused.filter { it.cents > 0 && CARD_PAY.containsMatchIn(it.raw) && !it.date.isBefore(first) }
    payments.forEach(::take)
    val paidOut = payments.sumOf { it.cents }
    // a payment recorded from the card company's alert that the bank hasn't taken yet is on its way, not timing
    if (paymentsOnTheirWay != 0L) diffs += Diff(DiffKind.ON_ITS_WAY,
        "Card payment of ${money(paymentsOnTheirWay)}: recorded, but the bank hasn't taken it yet", paymentsOnTheirWay)
    val timing = cardPaid - paidOut - paymentsOnTheirWay
    if (timing != 0L) diffs += Diff(DiffKind.CARD_TIMING,
        "Card payments this month ${money(paidOut)}, card charges marked paid in ${monthAbbr(month.toString())} ${money(cardPaid - paymentsOnTheirWay)}",
        timing)

    // --- Monthly bills and income (no dates: a bank transaction with the amount, this month first; one in the days before
    // the 1st is a bill or paycheck counted toward this month, like an end-of-month paycheck) ---
    for (l in lines.filter { !it.deleted && !isComputed(it) && !isTransfersLine(it) && !isSavingsLine(it) && it.actualCents != null && it.actualCents != 0L }) {
        if (l.section == "fixed" && l.onCard) continue
        val out = l.section == "fixed"
        val cents = if (out) l.actualCents!! else -l.actualCents!!
        val f = unused.filter { it.cents == cents }.minByOrNull { (if (it.date.isBefore(first)) 10 else 0) + if (nameFits(l.name, it.merchant)) 0 else 1 }
        when {
            f == null -> diffs += Diff(DiffKind.APP_ONLY, "${l.name} (${if (out) "bill" else "income"}) isn't in the bank this month", cents, line = l)
            f.date.isBefore(first) -> { take(f); diffs += Diff(DiffKind.OTHER_MONTH, "${l.name} (${f.date.format(SHORT)}) counts toward ${monthAbbr(month.toString())}", cents, f.date, f, line = l) }
            else -> take(f)
        }
    }
    for (d in deposits) {
        val f = unused.filter { it.cents == -d.amountCents && within(it.date, d.date) }.minByOrNull { abs(ChronoUnit.DAYS.between(it.date, LocalDate.parse(d.date))) }
        if (f != null) take(f) else diffs += Diff(DiffKind.APP_ONLY, "${d.merchant} deposit isn't in the bank", -d.amountCents, LocalDate.parse(d.date), txn = d)
    }
    // transfers between your own accounts (out +, in -, like the bank)
    for (t in transfers) {
        val f = unused.firstOrNull { it.id == t.feedId }
            ?: unused.filter { it.cents == t.amountCents && within(it.date, t.date) }.minByOrNull { abs(ChronoUnit.DAYS.between(it.date, LocalDate.parse(t.date))) }
        if (f != null) take(f) else diffs += Diff(DiffKind.APP_ONLY, "${t.merchant} (transfer) isn't in the bank", t.amountCents, LocalDate.parse(t.date), txn = t)
    }

    // in the bank this month, counted toward next month: an end-of-month paycheck filed to next month's line
    for (t in ahead) {
        val e = bankEffect(t).takeIf { it != 0L } ?: continue
        val f = unused.firstOrNull { it.id == t.feedId }
            ?: unused.filter { it.cents == -e && within(it.date, t.date) }.minByOrNull { abs(ChronoUnit.DAYS.between(it.date, LocalDate.parse(t.date))) }
            ?: continue  // not in the bank yet either: nothing to explain
        take(f)
        diffs += Diff(DiffKind.NEXT_MONTH, "${t.merchant} (${f.date.format(SHORT)}) counts toward ${monthAbbr(t.budgetMonth)}", e, f.date, f, t)
    }

    // a charge and its REVERSAL both still pending: they cancel, and neither is in the app (the app followed the re-charge)
    for (r in unused.filter { it.cents < 0 && REVERSED.containsMatchIn(it.raw) }.toList()) {
        // the bank can date the reversal a day or two after the charge
        val c = unused.filter { it.cents == -r.cents && abs(ChronoUnit.DAYS.between(it.date, r.date)) <= DAYS &&
            nameFits(it.merchant, r.merchant.replace(REVERSED, "").trim()) }.minByOrNull { abs(ChronoUnit.DAYS.between(it.date, r.date)) }
        if (c != null) { take(c); take(r) }
    }

    // a merchant's temporary charge: not counted by BudgetMe, gone once the real charge posts
    for (f in unused.filter(::isHold).toList()) {
        take(f)
        diffs += Diff(DiffKind.HOLD, "${f.merchant}: ${money(f.cents)} temporary hold", -f.cents, f.date, feed = f)
    }

    // --- bank transactions nothing in the app accounts for; a bill or income line still waiting is the likely home ---
    val waiting = lines.filter { !it.deleted && !isComputed(it) && !isSavingsLine(it) && it.actualCents == null && !it.onCard }.toMutableList()
    for (f in unused.filter { !it.date.isBefore(first) }.sortedBy { it.date }) {
        // money out: every bill that fits equally well (two $150 funds are both offered); money in: an income line
        val options = if (f.cents > 0) billSuggestions(f.merchant, f.cents, waiting)
            else listOfNotNull(waiting.filter { it.section == "income" }.firstOrNull { l ->
                nameFits(l.name, f.merchant) || l.estimateCents?.let { e -> e != 0L && abs(abs(f.cents) - e) * 10 <= e } == true })
        if (options.size == 1) waiting -= options[0]  // a clear match isn't offered for a second transaction too
        diffs += Diff(DiffKind.BANK_ONLY, (if (f.cents > 0) "${f.merchant}: ${money(f.cents)} out" else "${f.merchant}: ${money(-f.cents)} in") +
            (if (f.pending) " (pending)" else "") + (if (options.isEmpty()) "" else " · probably " + options.joinToString(" or ") { it.name }),
            -f.cents, f.date, feed = f, line = options.singleOrNull(), options = options)
    }

    diffs += Diff(DiffKind.START, "Starting balance for ${monthAbbr(month.toString())}: the bank had ${money(bankStart)}, " +
        "BudgetMe carried over ${money(b.carryIn)}", bankStart - b.carryIn)
    val rest = (bankNow - b.total) - diffs.sumOf { it.cents }
    if (rest != 0L) diffs += Diff(DiffKind.UNEXPLAINED, "Not explained by the items above", rest)
    return Reconciliation(bankNow, b.total, bankStart, diffs.filter { it.cents != 0L || it.kind == DiffKind.APP_ONLY })
}

private val SHORT = java.time.format.DateTimeFormatter.ofPattern("MMM d")
private val REVERSED = Regex("""(?i)\breversal\b""")
private fun within(a: LocalDate, b: String) = abs(ChronoUnit.DAYS.between(a, LocalDate.parse(b))) <= DAYS
