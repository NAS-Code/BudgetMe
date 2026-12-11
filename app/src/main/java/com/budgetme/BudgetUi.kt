package com.budgetme

import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter

// Month tab additions: the bank balance (the tracker's M14), Income and Monthly lines, paying off the card,
// and checking the balance against the real account.

fun parseCents(s: String): Long? = s.replace(Regex("""[$,\s]"""), "").takeIf { it.isNotEmpty() }?.toDoubleOrNull()?.let { Math.round(it * 100) }
private fun centsField(c: Long?) = c?.let { "%.2f".format(it / 100.0) }.orEmpty()

@Composable
private fun Line2(label: String, value: String, bold: Boolean = false, muted: Boolean = false) = Row(Modifier.fillMaxWidth().padding(vertical = 1.dp)) {
    val color = if (muted) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface
    Text(label, Modifier.weight(1f), fontWeight = if (bold) FontWeight.SemiBold else null, color = color)
    Text(value, fontWeight = if (bold) FontWeight.SemiBold else null, color = color)
}

private fun signed(c: Long) = (if (c < 0) "−" else "+") + money(Math.abs(c))

@Composable
fun BalanceCard(b: Balance?, unpaidCard: Long, isCurrent: Boolean, onPay: () -> Unit, onCheck: () -> Unit, bank: Brain.BankCheck? = null) {
    var details by rememberSaveable { mutableStateOf(false) }
    // Without a spreadsheet nothing else defines the balance, so the bank's own (from the last bank sync, under 6 hours
    // old) is the headline and BudgetMe's count is only shown when it differs. With the sheet, its N14 is the headline.
    val ctx = LocalContext.current
    val bankFirst = bank?.live == true && !Sheets.isOn(ctx) && System.currentTimeMillis() - bank.at < 6 * 3_600_000L
    Card(Modifier.fillMaxWidth().padding(vertical = 8.dp), shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.padding(16.dp)) {
            // BudgetMe's balance and the bank's, as two tiles (the mockup): they differ while the bank holds money counted
            // toward next month (an early paycheck) or set aside in Saving for
            if (b != null && bank != null && !bankFirst) Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                val monthName = bank.asOf.month.getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.US)
                val differs = (bank.live && bank.nextMonth != 0L) || bank.saved != 0L
                for ((label, cents, sub) in listOf(Triple(if (bank.saved != 0L) "After savings" else if (differs) "$monthName balance" else "BudgetMe", b.total, null),
                    Triple("Wells Fargo", bank.bankCents, if (bank.off == 0L) "Matches" else "Off by ${money(Math.abs(bank.off))}")))
                    Surface(Modifier.weight(1f), shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest) {
                        Column(Modifier.padding(14.dp)) {
                            Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(money(cents), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                            sub?.let { Text(it, style = MaterialTheme.typography.labelMedium,
                                color = if (bank.off == 0L) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error) }
                        }
                    }
            } else {
                Text("Wells Fargo balance", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text((if (bankFirst) money(bank!!.bankCents) else b?.let { money(it.total) }) ?: "—",
                    style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
            }
            if (bankFirst) bank!!.let { k ->
                val diff = k.off
                Text(if (diff == 0L) "✓ From Wells Fargo, and BudgetMe agrees"
                    else "From Wells Fargo · BudgetMe counts ${money(k.appCents)}, ${money(Math.abs(diff))} ${if (diff > 0) "less" else "more"}: tap Check bank",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (diff == 0L) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
            } else bank?.let { k ->
                val diff = k.off  // what's on its way to the bank isn't a difference
                // live: "available now" from the bank sync (with its time); else the daily alert's end-of-day balance
                val whenText = if (k.live) "available at " + java.time.Instant.ofEpochMilli(k.at).atZone(java.time.ZoneId.systemDefault())
                    .format(DateTimeFormatter.ofPattern("h:mm a")) else "on " + k.asOf.format(DateTimeFormatter.ofPattern("MMM d"))
                Text(if (diff == 0L && k.holds != 0L) "✓ Matches Wells Fargo ($whenText) apart from ${money(k.holds)} in temporary holds"
                    else if (diff == 0L && k.onItsWay != 0L) "✓ Matches Wells Fargo ($whenText) once ${money(k.onItsWay)} on its way arrives"
                    else if (diff == 0L && k.saved != 0L) "✓ Matches Wells Fargo ($whenText); ${money(k.saved)} set aside for ${k.savedFor.joinToString(", ")}"
                    else if (diff == 0L && k.nextMonth != 0L) "✓ Matches Wells Fargo ($whenText); ${money(Math.abs(k.nextMonth))} there already counts toward next month"
                    else if (diff == 0L) "✓ Matches Wells Fargo ($whenText)"
                    else "Wells Fargo says ${money(k.bankCents)} $whenText · off by ${money(Math.abs(diff))}",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (diff == 0L) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
            }
            if (b != null) {
                Spacer(Modifier.height(10.dp))
                Line2("Total Surplus", signed(b.surplus), bold = true)
                Line2("Including card and Inbox", signed(b.surplusWithCard), muted = true)
                if (details) {
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    Line2("Carried over from last month", money(b.carryIn), muted = true)
                    Line2("Income", "+" + money(b.income), muted = true)
                    Line2("Monthly bills", "−" + money(b.fixed), muted = true)
                    Line2("Spent from Wells Fargo", "−" + money(b.spentBank), muted = true)
                    if (b.unfiledDeposits != 0L) Line2("Deposits not filed yet", "+" + money(b.unfiledDeposits), muted = true)
                    if (b.unfiledBank != 0L) Line2("In the Inbox, not categorized yet", "−" + money(b.unfiledBank), muted = true)
                    if (b.transfers != 0L) Line2("Moved ${if (b.transfers > 0) "to" else "from"} your other accounts",
                        (if (b.transfers > 0) "−" else "+") + money(Math.abs(b.transfers)), muted = true)
                    Text("Surplus: income marked for it, minus bills and spending paid from Wells Fargo (categories without a budget, " +
                        "like Work Expenses, left out), as in your sheet. The second line also subtracts what's still on the card and " +
                        "uncategorized purchases.", Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                TextButton(onClick = { details = !details }, contentPadding = PaddingValues(0.dp)) {
                    Text(if (details) "Hide details" else "Details")
                }
            }
            HorizontalDivider(Modifier.padding(bottom = 8.dp))
            Line2("On the credit card, not paid off", money(unpaidCard))
            if (isCurrent && b != null) Line2("Balance after paying off the card", money(b.total - unpaidCard), muted = true)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                OutlinedButton(onClick = onPay, enabled = unpaidCard != 0L, modifier = Modifier.weight(1f)) { Text("Pay card", maxLines = 1) }
                OutlinedButton(onClick = onCheck, enabled = b != null, modifier = Modifier.weight(1f)) { Text("Check bank", maxLines = 1) }
            }
        }
    }
}

/** This month's unpaid bills with a due day, soonest first. Tap one to edit it (mark it paid, change the day). */
@Composable
fun UpcomingBills(month: String, lines: List<Line>) {
    val ctx = LocalContext.current
    val today = LocalDate.now()
    var editing by remember { mutableStateOf<Line?>(null) }
    Reminders.revision.intValue  // redraw after a due-day edit
    val bills = dueBills(lines, YearMonth.parse(month)) { Reminders.dueDay(ctx, it) }
    val noDay = lines.count { it.section == "fixed" && !isComputed(it) && it.actualCents == null } - bills.size
    if (bills.isEmpty() && noDay == 0) return
    Card(Modifier.fillMaxWidth().padding(vertical = 8.dp), shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.padding(16.dp)) {
            Text("Upcoming bills", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            for (b in bills) Row(Modifier.fillMaxWidth().clickable { editing = b.line }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                // the due date in a rounded square, like the mockup's row marks
                Surface(Modifier.size(44.dp), shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                        Text(b.due.format(DateTimeFormatter.ofPattern("MMM")).uppercase(), style = MaterialTheme.typography.labelSmall)
                        Text("${b.due.dayOfMonth}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    }
                }
                Column(Modifier.weight(1f).padding(start = 12.dp)) {
                    Text(b.line.name)
                    val days = java.time.temporal.ChronoUnit.DAYS.between(today, b.due)
                    Text(dueLabel(b.due, today), style = MaterialTheme.typography.bodySmall, color = when {
                        days < 0 -> MaterialTheme.colorScheme.error
                        days <= Reminders.BILL_SOON_DAYS -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    })
                }
                Text(b.line.estimateCents?.let { money(it) } ?: "—")
            }
            if (noDay > 0) Text("$noDay unpaid bill${if (noDay == 1) " has" else "s have"} no due day. Set one in Monthly bills to get a reminder.",
                Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    editing?.let { LineDialog(it) { editing = null } }
}

const val BILL = "__bill__"  // the detail dialog's "Monthly bill…" option, alongside the categories

/** Where a purchase goes when filed as a Monthly bill: a month and an existing line, or a new line's name. */
data class BillChoice(val month: String, val line: Line? = null, val newName: String = "") {
    val ready get() = line != null || newName.isNotBlank()
}

/** Which month a purchase counts toward (the detail dialog, between Note and the categories). */
@Composable
fun MonthDropdown(month: String, options: List<String>, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box(Modifier.padding(top = 8.dp)) {
        OutlinedButton(onClick = { open = true }) { Text("Counts toward: ${monthTitle(month)} ▾") }
        DropdownMenu(open, { open = false }) {
            for (m in options.distinct().sorted()) DropdownMenuItem(text = { Text(monthTitle(m)) }, onClick = { onPick(m); open = false })
        }
    }
}

/** One of the chosen month's bills, or a new one. */
@Composable
fun BillPicker(t: Txn, choice: BillChoice, onChange: (BillChoice) -> Unit) {
    val ctx = LocalContext.current
    val bills by produceState(emptyList<Line>(), choice.month) {
        value = AppDb.get(ctx).dao().lineList(choice.month).filter { it.section == "fixed" }.sortedBy { it.sort }
    }
    val onCard = isCard(t) && !t.cardPaid
    // the search box: shows the chosen bill's name, or what's being typed
    var query by remember(choice.month) { mutableStateOf(choice.line?.name ?: choice.newName) }
    val q = query.trim()
    val matches = bills.filter { q.isEmpty() || it.name.contains(q, true) }
    val exact = bills.any { it.name.equals(q, true) }
    Column(Modifier.padding(start = 16.dp)) {
        OutlinedTextField(query, { query = it; onChange(choice.copy(line = null, newName = "")) }, label = { Text("Bill (type to search)") },
            singleLine = true, modifier = Modifier.fillMaxWidth(),
            supportingText = { Text(when {
                choice.line != null -> "Adding to ${choice.line.name} (now ${choice.line.actualCents?.let { money(it) } ?: "—"})"
                choice.newName.isNotBlank() -> "New bill: ${choice.newName}"
                bills.isEmpty() -> "No bills for ${monthAbbr(choice.month)} yet: type a name to add one."
                else -> "Pick one below"
            }) })
        if (choice.line == null && choice.newName.isBlank()) Card(Modifier.fillMaxWidth()) {
            Column(Modifier.heightIn(max = 230.dp).verticalScroll(rememberScrollState())) {   // about five rows, then scrolls
                if (q.isNotEmpty() && !exact) BillRow("+ New bill \"$q\"", null, true) { onChange(choice.copy(line = null, newName = q)); query = q }
                for (l in matches) {
                    // a bill's actual sits in one column; adding a card charge to a bank-paid one (or the reverse) would mix them
                    val mixes = l.actualCents != null && l.actualCents != 0L && l.onCard != onCard
                    BillRow(l.name, if (mixes) "already paid ${if (l.onCard) "by card" else "from Wells Fargo"}; use a new bill"
                        else "now ${l.actualCents?.let { money(it) } ?: "—"}, estimate ${l.estimateCents?.let { money(it) } ?: "—"}", !mixes) {
                        onChange(choice.copy(line = l, newName = "")); query = l.name
                    }
                }
            }
        }
        Text("Its amount is added to the bill's actual${if (onCard) ", on the card until you pay it off" else ""}. It won't count as a purchase.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun BillRow(name: String, detail: String?, enabled: Boolean, onClick: () -> Unit) =
    Column(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick).padding(horizontal = 12.dp, vertical = 8.dp)) {
        Text(name, color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
        detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }

/** Pay schedule, plus a recent payday for every-two-weeks / weekly (to know which months get an extra paycheck). */
@Composable
fun PayPicker(schedule: PaySchedule?, anchor: String, more: @Composable () -> Unit = {}, onChange: (PaySchedule, String) -> Unit) {
    for (s in PaySchedule.entries) {
        Radio(s.label, schedule == s) { onChange(s, anchor) }
        // the payday goes right under the schedule it belongs to, indented to the radio's label
        if (s == schedule && (s == PaySchedule.BIWEEKLY || s == PaySchedule.WEEKLY)) {
            val ok = anchor.isBlank() || runCatching { LocalDate.parse(anchor.trim()) }.isSuccess
            OutlinedTextField(anchor, { onChange(s, it) }, Modifier.padding(start = 48.dp, bottom = 4.dp).fillMaxWidth(),
                label = { Text("A recent payday (yyyy-mm-dd)") }, singleLine = true, isError = !ok,
                supportingText = { Text("Months with a third (or fifth) payday get an extra paycheck line.") })
        }
    }
    more()
    Text("Each month gets that many income lines: Paycheck 1, Paycheck 2, and so on.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** Income or Monthly lines for a month: estimate vs actual, tap to edit. */
@Composable
fun LinesBlock(title: String, section: String, month: String, lines: List<Line>, bal: Balance? = null) {
    var editing by remember { mutableStateOf<Line?>(null) }
    // Plan's Income / Bills card is the drop-down; this lists everything in it
    val mine = lines.filter { it.section == section }
    Column {
        HorizontalDivider(Modifier.padding(bottom = 8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Total · actual / estimate", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("${money(mine.filter { !isComputed(it) }.sumOf { it.actualCents ?: 0 })} / ${money(mine.filter { !isComputed(it) }.sumOf { it.estimateCents ?: 0 })}",
                fontWeight = FontWeight.SemiBold)
        }
        for (l in mine) Row(Modifier.fillMaxWidth().clickable { editing = l }.padding(start = 8.dp, top = 4.dp, bottom = 4.dp)) {
            Text(l.name + if (isCarry(l)) " (rest of last month's balance)" else if (isSurplusIn(l)) " (last month's surplus)" else "", Modifier.weight(1f))
            Text(when {
                // the app's own split of last month's balance: the surplus can be negative here (the sheet shows 0)
                isCarry(l) -> bal?.takeIf { it.prevSurplus != null }?.let { money(it.leftoverIn) } ?: l.actualCents?.let { money(it) } ?: "—"
                isSurplusIn(l) -> bal?.prevSurplus?.let { signed(it) } ?: l.actualCents?.let { money(it) } ?: "—"
                else -> "${l.actualCents?.let { money(it) + if (l.onCard) " on card" else "" } ?: "—"} / ${l.estimateCents?.let { money(it) } ?: "—"}"
            }, color = if (l.actualCents == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
        }
        TextButton(onClick = { editing = Line(month = month, section = section, name = "", estimateCents = null, actualCents = null, sort = 1000 + mine.size) }) {
            Text(if (section == "income") "+ Add income" else "+ Add bill")
        }
    }
    editing?.let { LineDialog(it) { editing = null } }
}

@Composable
fun LineDialog(line: Line, onDone: () -> Unit) {
    val ctx = LocalContext.current
    val isNew = line.id == 0L
    var name by remember { mutableStateOf(line.name) }
    var estimate by remember { mutableStateOf(centsField(line.estimateCents)) }
    var actual by remember { mutableStateOf(centsField(line.actualCents)) }
    var onCard by remember { mutableStateOf(line.onCard) }
    var inSurplus by remember { mutableStateOf(if (line.id == 0L) line.section == "income" else line.inSurplus) }
    var confirmDelete by remember { mutableStateOf(false) }
    var everywhere by remember { mutableStateOf(true) }
    var dueDay by remember { mutableStateOf(Reminders.dueDay(ctx, line.name)?.toString().orEmpty()) }
    val carry = isComputed(line)
    AlertDialog(onDismissRequest = onDone,
        title = { Text(if (isNew) (if (line.section == "income") "New income" else "New bill") else line.name) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (isCarry(line)) Text("Last month's closing balance. It comes from the sheet (or the app's own total for last month), so it isn't edited here.")
                else if (carry) Text("Calculated by a formula in your sheet, so it isn't edited here.")
                else {
                    OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true)
                    if (!isNew && name.isNotBlank() && name.trim() != line.name) Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(everywhere, { everywhere = it }); Text("Rename in every month (and in the sheet's TEMPLATE)")
                    }
                    OutlinedTextField(estimate, { estimate = it }, label = { Text("Estimate ($)") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                    OutlinedTextField(actual, { actual = it }, label = { Text("Actual ($, blank until it's paid)") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                    if (line.section == "fixed") Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(onCard, { onCard = it }); Text("Charged to the credit card, not paid off yet")
                    }
                    if (line.section == "fixed") OutlinedTextField(dueDay, { dueDay = it.filter(Char::isDigit).take(2) },
                        label = { Text("Due day of the month (for reminders)") }, singleLine = true,
                        isError = dueDay.isNotEmpty() && dueDay.toInt() !in 1..31,
                        supportingText = { Text("Same day every month. Blank = no reminder.") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                    if (line.section == "income") Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(inSurplus, { inSurplus = it }); Text("Counts toward Total Surplus")
                    }
                }
            }
        },
        confirmButton = {
            if (!carry) TextButton(enabled = name.isNotBlank(), onClick = {
                if (line.section == "fixed") {
                    if (line.name.isNotBlank() && line.name != name.trim()) Reminders.setDueDay(ctx, line.name, null)
                    Reminders.setDueDay(ctx, name, dueDay.toIntOrNull())
                }
                Brain.scope.launch { Brain.saveLine(ctx, line.copy(name = name.trim(), estimateCents = parseCents(estimate), actualCents = parseCents(actual),
                    onCard = onCard, inSurplus = inSurplus), renamedFrom = if (!isNew && everywhere) line.name else null) }
                onDone()
            }) { Text("Save") }
        },
        dismissButton = {
            Row {
                if (!isNew && !carry) TextButton(onClick = { confirmDelete = true }) { Text("Delete") }
                TextButton(onClick = onDone) { Text(if (carry) "Close" else "Cancel") }
            }
        })
    if (confirmDelete) {
        // a Saving-for line can't be deleted on its own when its bucket is done: its lines balance each other
        val plan by produceState<List<Line>?>(listOf(line), line) { value = withContext(Dispatchers.IO) { Savings.deletePlan(ctx, line) } }
        val bucket = bucketName(line)
        AlertDialog(onDismissRequest = { confirmDelete = false },
            title = { Text("Delete ${line.name}?") },
            text = { Text(when {
                plan == null -> "This paid for $bucket from savings, so it can't be deleted: your balance counts on it."
                plan!!.size > 1 -> "Its lines for $bucket balance each other, so they're deleted together, as if it never happened: " +
                    plan!!.joinToString { "${it.name} (${monthAbbr(it.month)}, ${money(it.actualCents ?: 0)})" } + "."
                else -> "It's removed from this month in the app and from your sheet."
            }) },
            confirmButton = { if (plan != null) TextButton(onClick = { Brain.scope.launch { Brain.deleteLines(ctx, line) }; confirmDelete = false; onDone() }) {
                Text(if (plan!!.size > 1) "Delete all ${plan!!.size}" else "Delete") } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(if (plan == null) "OK" else "Cancel") } })
    }
}

/** Enter the payment; the oldest charges that add up to it are ticked (Budget.pickPayment); adjust, then confirm. */
@Composable
fun CardPaymentDialog(unpaid: List<CardItem>, onDone: () -> Unit) {
    val ctx = LocalContext.current
    var amount by remember { mutableStateOf("") }
    var picked by remember { mutableStateOf(emptySet<String>()) }
    val cents = parseCents(amount)
    LaunchedEffect(cents) { if (cents != null) picked = pickPayment(unpaid, cents) }
    val sum = unpaid.filter { it.key in picked }.sumOf { it.cents }
    val partial = cents?.let { partialPayment(unpaid, picked, it) }
    AlertDialog(onDismissRequest = onDone, title = { Text("Record card payment") },
        text = {
            Column {
                OutlinedTextField(amount, { amount = it }, label = { Text("Amount paid ($)") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth())
                Text("Oldest charges that add up to the payment are ticked. Leave a charge unticked to keep it on the card.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 6.dp))
                val all = picked.size == unpaid.size
                TextButton(onClick = { picked = if (all) emptySet() else unpaid.map { it.key }.toSet() }) {
                    Text(if (all) "Clear all" else "Select all (${money(unpaid.sumOf { it.cents })})")
                }
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(unpaid, key = { it.key }) { t ->
                        Row(Modifier.fillMaxWidth().clickable { picked = if (t.key in picked) picked - t.key else picked + t.key },
                            verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(t.key in picked, { on -> picked = if (on) picked + t.key else picked - t.key })
                            Text(if (t.key.startsWith("l")) monthAbbr(t.date.take(7)) + " bill" else LocalDate.parse(t.date).format(DateTimeFormatter.ofPattern("MMM d")),
                                Modifier.width(64.dp), style = MaterialTheme.typography.bodySmall)
                            Column(Modifier.weight(1f)) {
                                Text(t.label, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                                if (t.total != t.cents) Text("${money(t.total - t.cents)} of ${money(t.total)} paid already", style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                if (partial?.first?.key == t.key) Text("this payment covers ${money(partial.second)} of it", style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary)
                            }
                            Text(amountText(t.cents), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
                HorizontalDivider(Modifier.padding(vertical = 6.dp))
                Line2("Ticked (${picked.size})", money(sum), bold = true)
                if (partial != null) Text("The other ${money(partial.second)} goes toward ${partial.first.label}: ${money(partial.first.cents - partial.second)} " +
                    "of it stays on the card (one row in the sheet: Credit Card = still owed, WellsFargo = paid).",
                    color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
                else if (cents != null && cents != sum) Text("${money(Math.abs(cents - sum))} ${if (cents > sum) "more paid than ticked" else "more ticked than paid"}",
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(enabled = picked.isNotEmpty() || partial != null, onClick = {
                val txnIds = picked.filter { it.startsWith("t") }.map { it.drop(1).toLong() }
                val lineIds = picked.filter { it.startsWith("l") }.map { it.drop(1).toLong() }
                val part = partial?.let { (item, c) -> item.key.drop(1).toLong() to c }
                val total = sum + (partial?.second ?: 0)
                Brain.scope.launch { Brain.recordCardPayment(ctx, txnIds, lineIds, part); BankSync.noteManualPayment(ctx, total) }; onDone()
            }) {
                Text("Record ${money(sum + (partial?.second ?: 0))}")
            }
        },
        dismissButton = { TextButton(onClick = onDone) { Text("Cancel") } })
}

/**
 * Check bank: with a bank connected, the app's balance against the bank's, explained item by item (Reconcile.kt), each
 * with a fix. Without one, type the balance in (ManualBankCheckDialog).
 */
@Composable
fun BankCheckDialog(b: Balance, month: String, lines: List<Line>, unfiled: List<Txn>, unpaidCard: Long, onDone: () -> Unit) {
    val ctx = LocalContext.current
    val ym = YearMonth.parse(month)
    if (!BankSync.connected(ctx) || ym != YearMonth.now()) return ManualBankCheckDialog(b, month, lines, unfiled, unpaidCard, onDone)
    var run by remember { mutableIntStateOf(0) }  // bumped after a fix to check again
    var editing by remember { mutableStateOf<Line?>(null) }
    var removing by remember { mutableStateOf<Txn?>(null) }
    val state by produceState<Any?>(null, run) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val dao = AppDb.get(ctx).dao()
                val (feed, available) = BankSync.monthFeed(ctx, ym)
                available ?: error("The bank didn't send a balance")
                val bal = Brain.monthBalance(ctx, month) ?: error("No data for this month")
                Brain.setLiveBalance(ctx, available, System.currentTimeMillis())
                reconcile(ym, available, feed, bal, dao.monthList(month), dao.unfiledBankList(month), dao.depositsIn(month),
                    dao.lineList(month), LocalDate.now(), dao.transfersIn(month), BankSync.paymentsOnTheirWay(ctx, feed = feed),
                    dao.aheadList(month), Savings.state(ctx, month))
            }.getOrElse { it }
        }
    }
    fun fix(work: suspend () -> Unit) { Brain.scope.launch { work(); run++ } }
    AlertDialog(onDismissRequest = onDone, title = { Text("What's different") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (val r = state) {
                    null -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp); Text("Reading this month from the bank…")
                    }
                    is Throwable -> Text("Couldn't read the bank: ${r.message}", color = MaterialTheme.colorScheme.error)
                    is Reconciliation -> {
                        Line2("Wells Fargo (available now)", money(r.bankNow), bold = true)
                        Line2("BudgetMe", money(r.appNow), bold = true)
                        if (r.off == 0L) Text(if (r.onItsWay.isEmpty() && r.holds.isEmpty()) "✓ They match."
                            else "✓ They match once what's pending settles.",
                            color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                        else Text("Off by ${money(Math.abs(r.off))}: the bank has ${if (r.off > 0) "more" else "less"}.",
                            color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.SemiBold)
                        if (r.holds.isNotEmpty()) {
                            HorizontalDivider()
                            Text("Temporary holds", style = MaterialTheme.typography.labelLarge)
                            for (d in r.holds) Row {
                                Text(d.label.substringBefore(":"), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                Text(money(Math.abs(d.cents)), style = MaterialTheme.typography.bodySmall)
                            }
                            Text("A merchant's placeholder before the real charge (Citi Bike, Uber, gas stations, hotels). The bank takes it off " +
                                "your available balance for now; it clears by itself and the real charge comes in as a purchase.",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (r.onItsWay.isNotEmpty()) {
                            HorizontalDivider()
                            Text("On its way to the bank", style = MaterialTheme.typography.labelLarge)
                            for (d in r.onItsWay) Row {
                                Text(d.label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                Text(money(Math.abs(d.cents)), style = MaterialTheme.typography.bodySmall)
                            }
                            Text("BudgetMe has already counted these; the bank will in a day or two. Nothing to do.",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (r.saved.isNotEmpty()) {
                            HorizontalDivider()
                            Text("Saving for", style = MaterialTheme.typography.labelLarge)
                            for (d in r.saved) Row {
                                Text(d.label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                Text(money(d.cents), style = MaterialTheme.typography.bodySmall)
                            }
                            Text("Still in the bank, but set aside, so BudgetMe's balance doesn't count it. Nothing to do.",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (r.nextMonth.isNotEmpty()) {
                            HorizontalDivider()
                            Text("Counted toward next month", style = MaterialTheme.typography.labelLarge)
                            for (d in r.nextMonth) Row {
                                Text(d.label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                Text(money(Math.abs(d.cents)), style = MaterialTheme.typography.bodySmall)
                            }
                            Text("Already in the bank, and part of next month's budget, so not this month's. Nothing to do.",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (r.betweenMonths != 0L) {
                            HorizontalDivider()
                            Text("Last month's balance", style = MaterialTheme.typography.labelLarge)
                            Text("After counting card payments and purchases filed under another month, the balance BudgetMe carried " +
                                "into ${monthAbbr(month)} is ${money(Math.abs(r.betweenMonths))} ${if (r.betweenMonths > 0) "lower" else "higher"} " +
                                "than the bank's.", style = MaterialTheme.typography.bodySmall)
                            for (d in r.diffs.filter { it.betweenMonths && it.cents != 0L })
                                Text("• ${d.label}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (Sheets.isOn(ctx)) OutlinedButton(onClick = { fix { Sheets.sync(ctx, Sheets.Mode.MANUAL); kotlinx.coroutines.delay(1500); Sheets.sync(ctx, Sheets.Mode.MANUAL) } }) {
                                    Text("Sync the sheet")
                                }
                                OutlinedButton(onClick = { fix {
                                    Brain.saveLine(ctx, Line(month = month, section = "income", name = "Adjustment", estimateCents = null,
                                        actualCents = r.betweenMonths, sort = 1000 + lines.size))
                                } }) { Text("Add ${money(r.betweenMonths)} adjustment") }
                            }
                        }
                        if (r.items.isNotEmpty()) { HorizontalDivider(); Text("This month", style = MaterialTheme.typography.labelLarge) }
                        for (d in r.items) Column {
                            Row {
                                Text(d.label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                                Text((if (d.cents > 0) "+" else if (d.cents < 0) "−" else "") + money(Math.abs(d.cents)),
                                    style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            }
                            d.date?.let { Text(it.format(DateTimeFormatter.ofPattern("EEE MMM d")), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant) }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                val f = d.feed; val t = d.txn; val l = d.line
                                when (d.kind) {
                                    DiffKind.BANK_ONLY -> if (f != null) {
                                        for (o in d.options) FilledTonalButton(onClick = { fix {
                                            // money out: linked to the bank transaction (and remembered for next time); income: just the line
                                            if (f.cents > 0) Brain.payBillFromBank(ctx, f, o) else Brain.saveLine(ctx, o.copy(actualCents = -f.cents))
                                        } }) { Text(if (f.cents > 0) "Mark ${o.name} paid" else "Mark ${o.name} received") }
                                        if (isOwnTransfer(f)) OutlinedButton(onClick = { fix { Brain.addTransfer(ctx, f) } }) {
                                            Text(if (f.cents > 0) "Moved to my account" else "Moved from my account")
                                        }
                                        else if (f.cents > 0) OutlinedButton(onClick = { fix {
                                            Brain.ingest(ctx, f.merchant, f.cents, f.date, f.account, f.raw, "feed")?.let { AppDb.get(ctx).dao().setFeedId(it, f.id) }
                                        } }) { Text("Add to Inbox") }
                                        else OutlinedButton(onClick = { fix { Brain.addBankDeposit(ctx, f) } }) { Text("Add as deposit") }
                                    }
                                    DiffKind.APP_ONLY -> {
                                        if (t != null && t.status != "deposit") TextButton(onClick = { removing = t }) { Text("Remove") }
                                        if (t != null && t.status == "deposit") TextButton(onClick = { fix { Brain.delete(ctx, t.id) } }) { Text("Clear deposit") }
                                        if (l != null) TextButton(onClick = { editing = l }) { Text("Edit ${l.name}") }
                                    }
                                    DiffKind.AMOUNT -> if (f != null && t != null) OutlinedButton(onClick = { fix {
                                        val c = t.categoryId
                                        if (c != null && t.status != "needs_review")
                                            Brain.file(ctx, t.id, Choice(c, t.funWeek?.let { FunWeek(t.budgetMonth, it) }), t.status, cents = f.cents, budgetMonth = t.budgetMonth)
                                        else AppDb.get(ctx).dao().update(t.copy(amountCents = f.cents))
                                    } }) { Text("Use the bank's ${money(f.cents)}") }
                                    else -> {}
                                }
                            }
                        }
                        Text("Pending charges count on both sides. A purchase from the last 3 days can still be on its way to the bank.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDone) { Text("Close") } },
        dismissButton = { TextButton(onClick = { run++ }) { Text("Check again") } })
    editing?.let { LineDialog(it) { editing = null; run++ } }
    removing?.let { t ->
        AlertDialog(onDismissRequest = { removing = null }, title = { Text("Remove ${t.merchant}?") },
            text = { Text("${money(t.amountCents)} on ${t.date}. The bank has no transaction for it, so it comes out of BudgetMe and your sheet.") },
            confirmButton = { TextButton(onClick = { val id = t.id; removing = null; fix { Brain.delete(ctx, id) } }) { Text("Remove") } },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Cancel") } })
    }
}

/** No bank connected: type the real balance; show the difference and the usual reasons for one. */
@Composable
fun ManualBankCheckDialog(b: Balance, month: String, lines: List<Line>, unfiled: List<Txn>, unpaidCard: Long, onDone: () -> Unit) {
    var bank by remember { mutableStateOf("") }
    val actual = parseCents(bank)
    val pendingAmounts = unfiled.count { it.amountCents == 0L }
    val billsWaiting = lines.filter { it.section == "fixed" && it.actualCents == null && (it.estimateCents ?: 0) != 0L }
    val incomeWaiting = lines.filter { it.section == "income" && !isComputed(it) && it.actualCents == null && (it.estimateCents ?: 0) != 0L }
    AlertDialog(onDismissRequest = onDone, title = { Text("Check against Wells Fargo") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(bank, { bank = it }, label = { Text("Balance in the Wells Fargo app ($)") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth())
                Line2("App's balance for ${monthAbbr(month)}", money(b.total))
                if (actual != null) {
                    val diff = actual - b.total
                    if (diff == 0L) Text("They match.", fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
                    else {
                        Text("Off by ${money(Math.abs(diff))}: the bank has ${if (diff > 0) "more" else "less"} than the app.",
                            fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.error)
                        Text("Things to look at:", style = MaterialTheme.typography.labelLarge)
                        if (pendingAmounts > 0) Text("• $pendingAmounts Inbox purchase(s) with no amount yet (Wells Fargo online purchases)")
                        if (billsWaiting.isNotEmpty()) Text("• Bills with no actual yet: ${billsWaiting.joinToString { it.name }} " +
                            "(${money(billsWaiting.sumOf { it.estimateCents ?: 0 })} estimated)")
                        if (incomeWaiting.isNotEmpty()) Text("• Income with no actual yet: ${incomeWaiting.joinToString { it.name }}")
                        if (diff < 0 && unpaidCard != 0L) Text("• A card payment not recorded yet? ${money(unpaidCard)} is still on the card.")
                        Text("• Tips: a restaurant charge can settle higher than its alert said.")
                        Text("• Purchases not in the app at all (cash withdrawals, checks, transfers).")
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDone) { Text("Close") } })
}

/**
 * Month tab: Saving-for buckets. Add / Take back changes this month's "Save: <name>" line; Bought it pays a purchase from
 * the bucket and closes it; Stop saving brings everything back. Shown on any month; money goes into the month on screen.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SavingForCard(month: String, lines: List<Line>) {
    val ctx = LocalContext.current
    val dao = remember { AppDb.get(ctx).dao() }
    var refresh by remember { mutableIntStateOf(0) }
    val buckets = remember(refresh) { Savings.buckets(ctx) }
    val saveLines by produceState(emptyList<Line>(), lines, refresh) { value = withContext(Dispatchers.IO) { dao.saveLines() } }
    var adding by remember { mutableStateOf(false) }
    var moving by remember { mutableStateOf<Pair<Bucket, Int>?>(null) }  // +1 add, -1 take back
    var buying by remember { mutableStateOf<Bucket?>(null) }
    var stopping by remember { mutableStateOf<Bucket?>(null) }
    var editing by remember { mutableStateOf<Bucket?>(null) }
    fun act(work: suspend () -> Unit) { Brain.scope.launch { work(); refresh++ } }
    val mon = monthAbbr(month)
    if (buckets.isEmpty()) {
        // a bubble like Plan's other rows
        Card(Modifier.fillMaxWidth().padding(vertical = 6.dp).clickable { adding = true }, shape = RoundedCornerShape(20.dp)) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Save up for something", fontWeight = FontWeight.SemiBold)
                    Text("Set money aside for a purchase without moving it to another account", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text("+", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary)
            }
        }
    } else Card(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Saving for", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = { adding = true }) { Text("+ New") }
            }
            Text("${money(buckets.sumOf { savedIn(it.name, saveLines) })} set aside · still in Wells Fargo",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                for (b in buckets.take(4)) Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val f = if (b.targetCents > 0) savedIn(b.name, saveLines).toFloat() / b.targetCents else 0f
                    Jar(f, MaterialTheme.colorScheme.primary, 72.dp, 100.dp, if (f >= 1f) "Ready" else "${(f * 100).toInt()}%")
                    Text(b.name, style = MaterialTheme.typography.labelLarge, maxLines = 1)
                }
            }
            for (b in buckets) {
                val saved = savedIn(b.name, saveLines)
                // the last amount put in, offered again as one tap
                val last = saveLines.filter { isSaveLine(it) && bucketOf(it).equals(b.name, true) && (it.actualCents ?: 0) > 0 }
                    .maxByOrNull { it.month }?.actualCents
                Column {
                    if (saved >= b.targetCents) Text("Fully saved. Bought it? Pay it from here.", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                    Row(Modifier.clickable { editing = b }) {
                        Text(b.name, Modifier.weight(1f), fontWeight = FontWeight.SemiBold); Text("${money(saved)} of ${money(b.targetCents)}")
                        Icon(Icons.Filled.Edit, "Rename or change the target", Modifier.padding(start = 6.dp).size(18.dp))
                    }
                    LinearProgressIndicator(progress = { if (b.targetCents > 0) (saved.toFloat() / b.targetCents).coerceIn(0f, 1f) else 0f },
                        Modifier.fillMaxWidth().padding(vertical = 4.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (last != null && saved < b.targetCents) FilledTonalButton(onClick = { act { Savings.putIn(ctx, b.name, month, last) } }) {
                            Text("Add ${money(last)} ($mon)") }
                        OutlinedButton(onClick = { moving = b to 1 }) { Text(if (last != null) "Other amount" else "Add ($mon)") }
                        if (saved > 0) OutlinedButton(onClick = { moving = b to -1 }) { Text("Take back") }
                        if (saved > 0) Button(onClick = { buying = b }) { Text("Bought it") }
                        TextButton(onClick = { if (saved == 0L) act { Savings.remove(ctx, b.name) } else stopping = b }) {
                            Text(if (saved == 0L) "Remove" else "Stop saving")
                        }
                    }
                }
            }
        }
    }

    if (adding) {
        var name by remember { mutableStateOf("") }; var target by remember { mutableStateOf("") }
        AlertDialog(onDismissRequest = { adding = false }, title = { Text("Save up for") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(name, { name = it }, label = { Text("What (e.g. TV)") }, singleLine = true)
                    OutlinedTextField(target, { target = it }, label = { Text("How much it costs") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                    Text("The money stays in Wells Fargo. Each month, put some in with Add: it shows as a \"Save: ${name.ifBlank { "…" }}\" bill.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = { TextButton(enabled = name.isNotBlank() && (parseCents(target) ?: 0) > 0,
                onClick = { Savings.add(ctx, name, parseCents(target)!!); adding = false; refresh++ }) { Text("Start") } },
            dismissButton = { TextButton(onClick = { adding = false }) { Text("Cancel") } })
    }

    moving?.let { (b, sign) ->
        var amount by remember { mutableStateOf("") }
        val saved = savedIn(b.name, saveLines)
        val cents = parseCents(amount)
        val ok = cents != null && cents > 0 && (sign > 0 || cents <= saved)
        AlertDialog(onDismissRequest = { moving = null },
            title = { Text(if (sign > 0) "Put money toward ${b.name}" else "Take back from ${b.name}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(amount, { amount = it }, label = { Text("Amount") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                    Text(if (sign > 0) "Goes on $mon's \"Save: ${b.name}\" line. ${money((b.targetCents - saved).coerceAtLeast(0))} to go."
                        else "Comes off $mon's \"Save: ${b.name}\" line. ${money(saved)} is saved.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = { TextButton(enabled = ok, onClick = { act { Savings.putIn(ctx, b.name, month, sign * cents!!) }; moving = null }) {
                Text(if (sign > 0) "Add" else "Take back") } },
            dismissButton = { TextButton(onClick = { moving = null }) { Text("Cancel") } })
    }

    buying?.let { b ->
        val saved = savedIn(b.name, saveLines)
        val recent by produceState(emptyList<Txn>()) {
            value = withContext(Dispatchers.IO) {
                dao.txnsSince(LocalDate.now().minusDays(60).toString()).filter { t ->
                    t.amountCents > 0 && t.source != "history" && t.status in setOf("needs_review", "auto_filed", "confirmed")
                }.sortedByDescending { it.date }
            }
        }
        var picked by remember { mutableStateOf<Txn?>(null) }
        AlertDialog(onDismissRequest = { buying = null }, title = { Text("Which purchase was ${b.name}?") },
            text = {
                val p = picked
                if (p == null) LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(recent, key = { it.id }) { t ->
                        Row(Modifier.fillMaxWidth().clickable { picked = t }.padding(vertical = 10.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(t.merchant, maxLines = 1)
                                Text("${LocalDate.parse(t.date).format(DateTimeFormatter.ofPattern("MMM d"))} · ${t.account ?: ""}",
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Text(money(t.amountCents))
                        }
                    }
                } else Text("Pay ${money(p.amountCents)} at ${p.merchant} from ${b.name} (${money(saved)} saved)? It won't count against " +
                    "any category or this month's surplus. " + when {
                        saved > p.amountCents -> "The ${money(saved - p.amountCents)} left over comes back as income."
                        p.amountCents > saved -> "The ${money(p.amountCents - saved)} over what you saved shows as an \"Over savings: ${b.name}\" bill."
                        else -> ""
                    } + " ${b.name} is then done and leaves Saving for.")
            },
            confirmButton = { picked?.let { p -> TextButton(onClick = { act { Savings.bought(ctx, b.name, p.id) }; buying = null }) { Text("Pay from savings") } } },
            dismissButton = { TextButton(onClick = { if (picked != null) picked = null else buying = null }) { Text(if (picked != null) "Back" else "Cancel") } })
    }

    editing?.let { b ->
        var name by remember { mutableStateOf(b.name) }; var target by remember { mutableStateOf(centsField(b.targetCents)) }
        var taken by remember { mutableStateOf(false) }
        AlertDialog(onDismissRequest = { editing = null }, title = { Text("Edit ${b.name}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(name, { name = it; taken = false }, label = { Text("Name") }, singleLine = true,
                        isError = taken, supportingText = if (taken) ({ Text("Another bucket has that name") }) else null)
                    OutlinedTextField(target, { target = it }, label = { Text("How much it costs") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                    if (name.trim() != b.name) Text("Its \"Save: ${b.name}\" lines become \"Save: ${name.trim()}\" in every month.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = { TextButton(enabled = name.isNotBlank() && (parseCents(target) ?: 0) > 0, onClick = {
                Brain.scope.launch {
                    if (Savings.edit(ctx, b.name, name, parseCents(target)!!)) { editing = null; refresh++ } else taken = true
                } }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("Cancel") } })
    }

    stopping?.let { b ->
        val saved = savedIn(b.name, saveLines)
        AlertDialog(onDismissRequest = { stopping = null }, title = { Text("Stop saving for ${b.name}?") },
            text = { Text("The ${money(saved)} you set aside comes back as income this month (\"Left over from ${b.name}\"), and ${b.name} leaves Saving for. Your past Save lines stay as they are.") },
            confirmButton = { TextButton(onClick = { act { Savings.bought(ctx, b.name, null) }; stopping = null }) { Text("Stop saving") } },
            dismissButton = { TextButton(onClick = { stopping = null }) { Text("Keep it") } })
    }
}

/**
 * Split a purchase across categories. The first row is the purchase itself and gets whatever the other rows don't take;
 * each other row (a category and an amount) becomes its own purchase, linked to it. A weekend category's part goes into
 * the week the weekend rule suggests for the purchase's date.
 */
@Composable
fun SplitDialog(t: Txn, cats: List<Category>, onDone: () -> Unit) {
    val ctx = LocalContext.current
    val active = cats.filter { !it.archived }
    val date = LocalDate.parse(t.date)
    fun choice(id: String) = Choice(id, if (active.firstOrNull { it.id == id }?.period == "weekend_month") funWeekOptions(date).last() else null)
    var keepCat by remember { mutableStateOf(t.categoryId ?: Choice.list(t.choices).firstOrNull()?.categoryId) }
    val parts = remember { mutableStateListOf<Pair<String?, String>>(null to "") }  // category, amount as typed
    val taken = parts.sumOf { parseCents(it.second) ?: 0L }
    val rest = t.amountCents - taken
    val ok = keepCat != null && parts.all { it.first != null && (parseCents(it.second) ?: 0) > 0 } && rest > 0

    @Composable fun CategoryPick(selected: String?, onPick: (String) -> Unit) = Box {
        var open by remember { mutableStateOf(false) }
        OutlinedButton(onClick = { open = true }, Modifier.fillMaxWidth()) {
            Text(active.firstOrNull { it.id == selected }?.name ?: "Pick a category…", Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(Icons.Filled.ArrowDropDown, null)
        }
        DropdownMenu(open, { open = false }) {
            for (c in active) DropdownMenuItem(text = { Text(c.name) }, onClick = { onPick(c.id); open = false })
        }
    }

    AlertDialog(onDismissRequest = onDone, title = { Text("Split ${amountText(t.amountCents)} · ${t.merchant}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("One bank charge, several categories. Each part is filed (and goes to your sheet) on its own.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                // each part stacked: the category full width, the amount (and Remove) under it, so nothing gets squeezed
                Text("This purchase", style = MaterialTheme.typography.labelLarge)
                CategoryPick(keepCat) { keepCat = it }
                Text(if (rest > 0) "Keeps the rest: ${money(rest)}" else "Nothing left for it", style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold, color = if (rest > 0) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error)
                parts.forEachIndexed { i, (cat, amt) ->
                    HorizontalDivider()
                    Text("Part ${i + 1}", style = MaterialTheme.typography.labelLarge)
                    CategoryPick(cat) { parts[i] = it to amt }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(amt, { parts[i] = cat to it }, Modifier.weight(1f), label = { Text("Amount ($)") }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                        if (parts.size > 1) TextButton(onClick = { parts.removeAt(i) }) { Text("Remove") }
                    }
                }
                TextButton(onClick = { parts += null to "" }) { Text("+ Add a part") }
                if (rest <= 0 && taken > 0) Text("The parts add up to the whole purchase or more: leave something for the first row.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(enabled = ok, onClick = {
                val keep = choice(keepCat!!)
                val split = parts.map { (c, a) -> choice(c!!) to parseCents(a)!! }
                Brain.scope.launch { Brain.split(ctx, t.id, keep, split) }
                onDone()
            }) { Text("Split") }
        },
        dismissButton = { TextButton(onClick = onDone) { Text("Cancel") } })
}
