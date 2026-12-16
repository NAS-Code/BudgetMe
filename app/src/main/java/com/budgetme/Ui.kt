package com.budgetme

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter

class MainActivity : ComponentActivity() {
    private val openTxn = mutableStateOf<Long?>(null)
    private val openTab = mutableStateOf<Int?>(null)  // a notification can open a tab: 2 Plan (bills), 3 Insights (recap)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) Lock.lock()  // opened anew, e.g. after being swiped away; a rotation keeps its state
        funWeekMode = Brain.loadFunWeekMode(this)
        Appearance.load(this)
        Brain.setUpChannels(this)
        Widgets.watch(this)
        openTxn.value = intent.getLongExtra("txn", -1).takeIf { it > 0 }
        openTab.value = intent.getIntExtra("tab", -1).takeIf { it >= 0 }
        setContent {
            BudgetTheme { Surface(Modifier.fillMaxSize()) { LockGate { App(openTxn, openTab) } } }
        }
    }

    override fun onResume() {
        super.onResume()
        Sheets.request(this, 0)  // pick up sheet edits whenever the app is opened
        Sheets.schedule(this)
        Reminders.schedule(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getLongExtra("txn", -1).takeIf { it > 0 }?.let { openTxn.value = it }
        intent.getIntExtra("tab", -1).takeIf { it >= 0 }?.let { openTab.value = it }
    }
}

// Settings and Categories open from the gear on Today (and go back with Back).
private val TABS: List<Pair<String, @Composable () -> Unit>> = listOf(
    "Today" to { Icon(Icons.Default.Home, null) }, "Sort" to { Icon(TrayIcon, null) },
    "Plan" to { Icon(Icons.Default.DateRange, null) }, "Insights" to { Icon(painterResource(R.drawable.ic_trends), null) })

@Composable
fun App(openTxn: MutableState<Long?>, openTab: MutableState<Int?> = mutableStateOf(null)) {
    val ctx = LocalContext.current
    val dao = remember { AppDb.get(ctx).dao() }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var searching by rememberSaveable { mutableStateOf(false) }
    var page by rememberSaveable { mutableStateOf<String?>(null) }  // "settings" | "categories", over the tabs
    openTab.value?.let { tab = it; page = null; openTab.value = null }
    androidx.activity.compose.BackHandler(enabled = page != null) { page = if (page == "categories") "settings" else null }
    val toSort by remember { dao.inboxCountFlow() }.collectAsState(initial = 0)
    val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) {
        notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        Brain.scope.launch { Brain.categories(ctx) }  // builds the model off the main thread
    }
    val cats by remember { dao.categories() }.collectAsState(initial = emptyList())
    var setUp by remember { mutableStateOf(Brain.isSetUp(ctx)) }
    if (!setUp) return SetupScreen { setUp = true }

    Scaffold(bottomBar = {
        NavigationBar {
            TABS.forEachIndexed { i, (t, icon) ->
                NavigationBarItem(selected = tab == i && page == null, onClick = { tab = i; page = null; searching = false },
                    icon = { if (i == 1 && toSort > 0) BadgedBox(badge = { Badge { Text("$toSort") } }) { icon() } else icon() },
                    label = { Text(t, maxLines = 1) })
            }
        }
    }) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when {
                page == "settings" -> SettingsScreen(onCategories = { page = "categories" })
                page == "categories" -> CategoriesScreen(cats)
                tab == 0 -> TodayScreen(cats, onSort = { tab = 1 }, onPlan = { tab = 2 }, onSettings = { page = "settings" })
                tab == 1 -> if (searching) SearchScreen(cats, onOpen = { openTxn.value = it }) { searching = false }
                    else InboxScreen(cats, onOpen = { openTxn.value = it }, onSearch = { searching = true })
                tab == 2 -> MonthScreen(cats, onOpen = { openTxn.value = it })
                else -> TrendsScreen(cats) { LastWeekCard() }
            }
        }
    }
    openTxn.value?.let { id -> TxnDialog(id, cats) { openTxn.value = null } }
}

// ---------- Inbox ----------

@Composable
fun InboxScreen(cats: List<Category>, onOpen: (Long) -> Unit, onSearch: () -> Unit) {
    val ctx = LocalContext.current
    val dao = remember { AppDb.get(ctx).dao() }
    val inbox by remember { dao.inbox() }.collectAsState(initial = emptyList())
    val deposits by remember { dao.deposits() }.collectAsState(initial = emptyList())
    val transfers by remember { dao.transfersToFile() }.collectAsState(initial = emptyList())
    var clearDeposit by remember { mutableStateOf<Txn?>(null) }
    val recent by remember { dao.recent() }.collectAsState(initial = emptyList())
    val history by remember { dao.historyCount() }.collectAsState(initial = -1)
    var adding by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    var clearOne by remember { mutableStateOf<Txn?>(null) }
    val names = cats.associate { it.id to it.name }
    var listening by remember { mutableStateOf(true) }
    LifecycleResumeEffectCompat { listening = ctx.packageName in NotificationManagerCompat.getEnabledListenerPackages(ctx) }
    // this visit's run: how many were waiting, when it started; the payoff when they're all sorted
    var started by remember { mutableIntStateOf(0) }
    var startedAt by remember { mutableLongStateOf(0L) }
    var tookSeconds by remember { mutableLongStateOf(0L) }
    LaunchedEffect(inbox.size) {
        if (inbox.size > started) { if (started == 0) startedAt = System.currentTimeMillis(); started = inbox.size }
        if (inbox.isEmpty() && started > 0 && tookSeconds == 0L) { tookSeconds = (System.currentTimeMillis() - startedAt) / 1000; Streak.mark(ctx) }
    }
    val streak = remember(inbox.size) { Streak.current(ctx) }

    Scaffold(contentWindowInsets = WindowInsets(0), floatingActionButton = {
        FloatingActionButton(onClick = { adding = true }) { Icon(Icons.Default.Add, "Add purchase") } }) { pad ->
        LazyColumn(Modifier.padding(pad).fillMaxSize(), contentPadding = PaddingValues(16.dp, 16.dp, 16.dp, 96.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Sort", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    StreakChip(streak)
                    IconButton(onClick = onSearch) { Icon(Icons.Default.Search, "Search purchases") }
                }
            }
            // Off after a restore to a new phone (it's a system setting, not backed up), or if it was never turned on.
            if (!listening) item {
                Card(Modifier.fillMaxWidth().clickable { ctx.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }) {
                    Text("Notification access is off, so purchases aren't being caught. Tap to turn it on. " +
                        "New phone? See Settings > Switching phones.", Modifier.padding(16.dp))
                }
            }
            if (history == 0) item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                    Text("No purchase history yet, so predictions start from category keywords. Have a labeled CSV? " +
                        "Import it in Settings > History.", Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
                }
            }
            // money moved between your own accounts: already in the balance, never spending; say what it was for
            if (transfers.isNotEmpty()) item { Text("Transfers to file (${transfers.size})", style = MaterialTheme.typography.titleMedium) }
            items(transfers, key = { "x${it.id}" }) { t ->
                val out = t.amountCents > 0
                // suggested bills first; every other unpaid bill of the month behind "Pays another bill…"
                val billLists by produceState(emptyList<Line>() to emptyList<Line>(), t.id) {
                    value = if (!out) emptyList<Line>() to emptyList() else withContext(Dispatchers.IO) {
                        val lines = dao.lineList(t.budgetMonth)
                        val best = billSuggestions(t.merchant, t.amountCents, lines, Brain.learnedBill(ctx, t.rawDescriptor))
                        best to lines.filter { it.section == "fixed" && !it.deleted && !isComputed(it) && !isSavingsLine(it) && !it.onCard &&
                            (it.actualCents ?: 0L) == 0L && it !in best }.sortedBy { it.sort }
                    }
                }
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(t.merchant, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(LocalDate.parse(t.date).format(DateTimeFormatter.ofPattern("EEE MMM d")) + " · " + (t.account ?: ""),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Text((if (out) "−" else "+") + money(Math.abs(t.amountCents)), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                        }
                        Text(if (out) "Money moved out to another account. It's in your balance already; what was it for?"
                            else "Money moved in from another account. It's in your balance already; what was it?",
                            Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val (bills, others) = billLists
                            for (l in bills) FilledTonalButton(onClick = { Brain.scope.launch { Brain.transferPaysBill(ctx, t.id, l) } }) { Text("Pays ${l.name}") }
                            if (others.isNotEmpty()) Box {
                                var menu by remember { mutableStateOf(false) }
                                OutlinedButton(onClick = { menu = true }) { Text(if (bills.isEmpty()) "Pays a bill…" else "Pays another bill…") }
                                DropdownMenu(menu, { menu = false }) {
                                    for (l in others) DropdownMenuItem(text = { Text(l.name) },
                                        onClick = { menu = false; Brain.scope.launch { Brain.transferPaysBill(ctx, t.id, l) } })
                                }
                            }
                            Button(onClick = { Brain.scope.launch { Brain.fileTransfer(ctx, t.id) } }) {
                                Text(if (out) "Moved to my account" else "Moved from my account")
                            }
                            OutlinedButton(onClick = { Brain.scope.launch { Brain.transferIsntOne(ctx, t.id) } }) {
                                Text(if (out) "It's spending" else "It's income")
                            }
                        }
                    }
                }
            }
            if (deposits.isNotEmpty()) item { Text("Deposits to file (${deposits.size})", style = MaterialTheme.typography.titleMedium) }
            items(deposits, key = { "d${it.id}" }) { t ->
                var month by remember(t.id) { mutableStateOf<String?>(null) }
                LaunchedEffect(t.id) { if (month == null) month = withContext(Dispatchers.IO) { Brain.depositMonth(ctx, t) } }
                val choices by produceState(emptyList<Line>(), t.id, month) {
                    value = month?.let { m -> withContext(Dispatchers.IO) { Brain.startMonthLines(ctx, m); Brain.depositChoices(ctx, t, m) } }.orEmpty()
                }
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Row {
                            Text("${t.merchant} · ${LocalDate.parse(t.date).format(DateTimeFormatter.ofPattern("EEE MMM d"))}", Modifier.weight(1f), fontWeight = FontWeight.Medium)
                            Text("+" + money(t.amountCents), fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.primary)
                        }
                        month?.let { m -> MonthDropdown(m, YearMonth.parse(t.budgetMonth).let { d -> listOf(d.minusMonths(1), d, d.plusMonths(1)).map { it.toString() } }) { month = it } }
                        Text("Which income line is this?", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            for (l in choices) AssistChip(onClick = { Brain.scope.launch { Brain.fileDeposit(ctx, t.id, l.id) } },
                                label = { Text(l.name + (l.actualCents?.takeIf { it != 0L }?.let { " (has ${money(it)})" } ?: "")) })
                            AssistChip(onClick = { Brain.scope.launch { Brain.fileDeposit(ctx, t.id, null, month) } }, label = { Text("+ New line") })
                            AssistChip(onClick = { clearDeposit = t }, label = { Text("Clear") })
                        }
                    }
                }
            }
            if (inbox.isNotEmpty()) item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("${inbox.size} purchase${if (inbox.size == 1) "" else "s"} to sort", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        TextButton(onClick = { clearing = true }) { Text("Clear all") }
                    }
                    if (started > 1) LinearProgressIndicator(progress = { (started - inbox.size).toFloat() / started }, Modifier.fillMaxWidth().height(6.dp),
                        drawStopIndicator = {})
                    Text("Tap where it goes. Swipe right for the first one, left to clear.", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (inbox.isEmpty()) item {
                Card(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge) {
                    Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Default.CheckCircle, null, Modifier.size(56.dp), tint = MaterialTheme.colorScheme.primary)
                        Text("All sorted", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                        if (started > 0) Text("$started purchase${if (started == 1) "" else "s"} in $tookSeconds seconds",
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        StreakChip(streak, best = started > 0 && streak > 1 && streak >= Streak.best(ctx))
                    }
                }
            }
            // one at a time: the next shows when this one is filed
            items(inbox.take(1), key = { "i${it.id}" }) { t ->
                val first = Choice.list(t.choices).firstOrNull()
                val filed = remember(t.id) { java.util.concurrent.atomic.AtomicBoolean(false) }  // a swipe can report twice; file (and learn) once
                val swipe = rememberSwipeToDismissBoxState(confirmValueChange = { v ->
                    when (v) {
                        SwipeToDismissBoxValue.StartToEnd -> if (first != null && filed.compareAndSet(false, true)) Brain.scope.launch { Brain.file(ctx, t.id, first) }
                        SwipeToDismissBoxValue.EndToStart -> clearOne = t
                        else -> {}
                    }
                    false  // snap back; filing removes the row, Clear asks first
                })
                SwipeToDismissBox(swipe, enableDismissFromStartToEnd = first != null, backgroundContent = {
                    val toFile = swipe.dismissDirection == SwipeToDismissBoxValue.StartToEnd
                    Box(Modifier.fillMaxSize().background(
                        if (toFile) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.errorContainer,
                        MaterialTheme.shapes.medium).padding(horizontal = 20.dp),
                        contentAlignment = if (toFile) Alignment.CenterStart else Alignment.CenterEnd) {
                        Text(if (toFile) first?.let { "File: ${Brain.label(it)}" }.orEmpty() else "Clear",
                            color = if (toFile) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onErrorContainer,
                            fontWeight = FontWeight.Medium)
                    }
                }) {
                Card(Modifier.fillMaxWidth().clickable { onOpen(t.id) }) {
                    Column(Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(amountText(t.amountCents), style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold)
                                Text(t.merchant, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(listOfNotNull(LocalDate.parse(t.date).format(DateTimeFormatter.ofPattern("EEE MMM d")), t.account, t.note)
                                    .joinToString(" · "), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        val twin by produceState<Txn?>(null, t.id, inbox.size) { value = Brain.sheetTwin(ctx, t) }
                        twin?.let { tw ->
                            Text("Already in your sheet? \"${describe(tw.merchant, tw.note)}\" · ${names[tw.categoryId] ?: ""} · " +
                                if (maybeUndated(tw)) "${monthAbbr(tw.budgetMonth)}, no date" else LocalDate.parse(tw.date).format(DateTimeFormatter.ofPattern("MMM d")),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                            TextButton(onClick = { Brain.scope.launch { Brain.mergeIntoSheet(ctx, t.id, tw.id) } }) { Text("Same purchase") }
                        }
                        FlowRow(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Choice.list(t.choices).forEachIndexed { i, c ->
                                val file = { Brain.scope.launch { Brain.file(ctx, t.id, c) }; Unit }
                                if (i == 0) Button(onClick = file) { Text(Brain.label(c)) }
                                else FilledTonalButton(onClick = file) { Text(Brain.label(c)) }
                            }
                            OutlinedButton(onClick = { onOpen(t.id) }) { Text("More…") }
                            TextButton(onClick = { clearOne = t }) { Text(if (t.account == "Venmo") "From Venmo balance" else "Clear") }
                        }
                    }
                }
                }
            }
            item { Spacer(Modifier.height(8.dp)); Text("Recently filed", style = MaterialTheme.typography.titleMedium) }
            for ((date, day) in recent.groupBy { it.date }) {
                item(key = "day$date") {
                    Text(dayHeader(LocalDate.parse(date)), Modifier.padding(top = 8.dp), style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary)
                }
                items(day, key = { "r${it.id}" }) { t ->
                    Row(Modifier.fillMaxWidth().clickable { onOpen(t.id) }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) { TxnLine(t, names[t.categoryId], showDate = false) }
                        if (t.status == "auto_filed") TextButton(onClick = { Brain.scope.launch { Brain.undo(ctx, t.id) } }) { Text("Undo") }
                    }
                }
            }
        }
    }
    if (adding) AddDialog { adding = false }
    if (clearing) AlertDialog(onDismissRequest = { clearing = false },
        title = { Text("Clear ${inbox.size} purchases?") },
        text = { Text("They're removed from the Inbox without a category: not added to your sheet, not counted in the Month view, " +
            "and not learned from. Use this when they're already in your sheet. Filed purchases aren't affected.") },
        confirmButton = { TextButton(onClick = { Brain.scope.launch { Brain.clearInbox(ctx) }; clearing = false }) { Text("Clear") } },
        dismissButton = { TextButton(onClick = { clearing = false }) { Text("Cancel") } })
    clearDeposit?.let { t ->
        AlertDialog(onDismissRequest = { clearDeposit = null },
            title = { Text("Clear the ${money(t.amountCents)} deposit?") },
            text = { Text("It's removed without being added to any income line. Use this if it's already recorded.") },
            confirmButton = { TextButton(onClick = { Brain.scope.launch { Brain.delete(ctx, t.id) }; clearDeposit = null }) { Text("Clear") } },
            dismissButton = { TextButton(onClick = { clearDeposit = null }) { Text("Cancel") } })
    }
    clearOne?.let { t ->
        AlertDialog(onDismissRequest = { clearOne = null },
            title = { Text("Clear ${amountText(t.amountCents)} · ${t.merchant}?") },
            text = { Text(if (t.account == "Venmo") "Paid from your Venmo balance, not your bank: it's removed and won't be counted in the app or your sheet."
                else "It's removed from the Inbox without a category: not added to your sheet and not learned from. Use this when it's already in your sheet.") },
            confirmButton = { TextButton(onClick = { Brain.scope.launch { Brain.delete(ctx, t.id) }; clearOne = null }) { Text("Clear") } },
            dismissButton = { TextButton(onClick = { clearOne = null }) { Text("Cancel") } })
    }
}

/** "Today", "Yesterday", or "Sun, Nov 1". */
fun dayHeader(d: LocalDate, today: LocalDate = LocalDate.now()) = when (d) {
    today -> "Today"
    today.minusDays(1) -> "Yesterday"
    else -> d.format(DateTimeFormatter.ofPattern("EEE, MMM d"))
}

@Composable
fun TxnLine(t: Txn, category: String?, showDate: Boolean = true) {
    Row {
        Text(t.merchant, Modifier.weight(1f), fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(amountText(t.amountCents), fontWeight = FontWeight.Medium)
    }
    val date = if (showDate) LocalDate.parse(t.date).format(DateTimeFormatter.ofPattern("EEE MMM d")) else null
    val bits = listOfNotNull(date, t.account, category?.let { c -> if (t.funWeek != null) "$c · ${monthAbbr(t.budgetMonth)} Wk ${t.funWeek}" else c },
        if (t.status == "auto_filed") "auto" else null, t.note)
    Text(bits.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
fun AddDialog(onDone: () -> Unit) {
    val ctx = LocalContext.current
    var merchant by remember { mutableStateOf("") }
    var amount by remember { mutableStateOf("") }
    var date by remember { mutableStateOf(LocalDate.now().toString()) }
    val cents = amount.toDoubleOrNull()?.let { Math.round(it * 100) }
    val d = runCatching { LocalDate.parse(date) }.getOrNull()
    AlertDialog(onDismissRequest = onDone, title = { Text("Add purchase") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(merchant, { merchant = it }, label = { Text("Merchant") }, singleLine = true)
                OutlinedTextField(amount, { amount = it }, label = { Text("Amount ($)") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                OutlinedTextField(date, { date = it }, label = { Text("Date (yyyy-mm-dd)") }, singleLine = true, isError = d == null)
            }
        },
        confirmButton = {
            TextButton(enabled = merchant.isNotBlank() && cents != null && d != null, onClick = {
                Brain.scope.launch { Brain.ingest(ctx, merchant.trim(), cents!!, d!!, null, merchant.trim(), "manual") }
                onDone()
            }) { Text("Add") }
        },
        dismissButton = { TextButton(onClick = onDone) { Text("Cancel") } })
}

/** Full category list, Fun week, merchant name correction, note. */
@Composable
fun TxnDialog(id: Long, cats: List<Category>, onDone: () -> Unit) {
    val ctx = LocalContext.current
    val t by produceState<Txn?>(null, id) { value = AppDb.get(ctx).dao().txn(id) }
    val txn = t ?: return
    val date = LocalDate.parse(txn.date)
    var merchant by remember(txn.id) { mutableStateOf(txn.merchant) }
    var note by remember(txn.id) { mutableStateOf(txn.note.orEmpty()) }
    var amount by remember(txn.id) { mutableStateOf(if (txn.amountCents == 0L) "" else "%.2f".format(txn.amountCents / 100.0)) }
    val placeholder = txn.merchant in PLACEHOLDER_MERCHANTS
    var cat by remember(txn.id) { mutableStateOf(txn.categoryId ?: Choice.list(txn.choices).firstOrNull()?.categoryId) }
    val suggested = remember(txn.id) { funWeekOptions(date) }  // the Fun week rule's choice(s)
    var month by remember(txn.id) { mutableStateOf(txn.budgetMonth) }
    var monthPicked by remember(txn.id) { mutableStateOf(false) }
    val weekend = cats.firstOrNull { it.id == cat }?.period == "weekend_month"
    // Fun with the month not picked by hand: start on the month the weekend rule suggests
    LaunchedEffect(weekend) { if (weekend && !monthPicked && txn.funWeek == null) month = suggested.last().budgetMonth }
    val weeks = remember(month) { funWeekRanges(YearMonth.parse(month)).indices.map { FunWeek(month, it + 1) } }
    var week by remember(txn.id, month) { mutableStateOf(
        weeks.firstOrNull { it.week == txn.funWeek && it.budgetMonth == txn.budgetMonth } ?: suggested.lastOrNull { it.budgetMonth == month } ?: weeks.first()) }
    var confirmDelete by remember(txn.id) { mutableStateOf(false) }
    var splitting by remember(txn.id) { mutableStateOf(false) }
    var bill by remember(txn.id, month) { mutableStateOf(BillChoice(month)) }
    val original by produceState<Txn?>(null, txn.splitOf) { value = txn.splitOf?.let { AppDb.get(ctx).dao().txn(it) } }

    AlertDialog(onDismissRequest = onDone,
        title = { Text("${amountText(txn.amountCents)} · ${date.format(DateTimeFormatter.ofPattern("EEE MMM d"))}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(merchant, { merchant = it }, label = { Text("Merchant") }, singleLine = true,
                    supportingText = { if (placeholder) Text("The bank didn't say where. Type the merchant.") else if (merchant.trim() != txn.merchant) Text("Future \"${txn.merchant}\" alerts will be treated as this merchant") })
                if (txn.rawDescriptor != txn.merchant) Text("Bank: ${txn.rawDescriptor}", style = MaterialTheme.typography.bodySmall)
                original?.let { o -> Text("Split off ${o.merchant} (${LocalDate.parse(o.date).format(DateTimeFormatter.ofPattern("MMM d"))}). Un-split puts it back into the original.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
                OutlinedTextField(amount, { amount = it }, label = { Text("Amount ($)") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                OutlinedTextField(note, { note = it }, label = { Text("Note") }, singleLine = true)
                if (isCard(txn)) {
                    var paid by remember(txn.id) { mutableStateOf(txn.cardPaid) }
                    var asking by remember(txn.id) { mutableStateOf<Boolean?>(null) }  // the value waiting for a yes
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // asks first: a stray tap moved money out of the balance once (two identical charges side by side)
                        Checkbox(paid, { on -> asking = on })
                        Text("Card paid off (counts toward the Wells Fargo balance)")
                    }
                    asking?.let { on -> AlertDialog(onDismissRequest = { asking = null },
                        title = { Text(if (on) "Mark ${amountText(txn.amountCents)} as paid off?" else "Mark ${amountText(txn.amountCents)} as not paid off?") },
                        text = { Text(if (on) "It then counts as money that left Wells Fargo. Recording a card payment usually does this for you; " +
                            "only mark it by hand if that payment is already in the bank." else "It then counts as still on the card, not out of Wells Fargo yet.") },
                        confirmButton = { TextButton(onClick = { paid = on; asking = null; Brain.scope.launch { Brain.setCardPaid(ctx, listOf(txn.id), on) } }) {
                            Text(if (on) "Paid off" else "Not paid off") } },
                        dismissButton = { TextButton(onClick = { asking = null }) { Text("Cancel") } }) }
                }
                MonthDropdown(month, YearMonth.from(date).let { d -> listOf(d.minusMonths(1), d, d.plusMonths(1)).map { it.toString() } + txn.budgetMonth }) {
                    month = it; monthPicked = true
                }
                Spacer(Modifier.height(8.dp))
                for (c in cats.filter { !it.archived || it.id == txn.categoryId }) Radio(c.name, cat == c.id) { cat = c.id }
                Radio("Monthly bill…", cat == BILL) { cat = BILL }
                if (cat == BILL) BillPicker(txn, bill) { bill = it }
                if (weekend) {
                    Text("Which week?", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
                    val ym = YearMonth.parse(month)
                    for ((w, days) in weeks.zip(funWeekRanges(ym))) Radio("Wk ${w.week} · ${dayRange(days)}" +
                        if (w in suggested) "  (suggested)" else "", week == w) { week = w }
                }
                Text("tier: ${txn.tier ?: "-"} · confidence ${txn.confidence?.let { "%.2f".format(it) } ?: "-"}",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
            }
        },
        confirmButton = {
            TextButton(enabled = cat != null && (cat != BILL || bill.ready), onClick = {
                val cents = amount.toDoubleOrNull()?.let { Math.round(it * 100) }
                Brain.scope.launch {
                    if (cat == BILL) Brain.fileAsBill(ctx, txn.id, bill.month, bill.line?.id, bill.newName.trim(), cents)
                    else Brain.file(ctx, txn.id, Choice(cat!!, if (weekend) week else null), merchant = merchant, note = note.ifBlank { null },
                        cents = cents, budgetMonth = month)
                }
                onDone()
            }) { Text("Save") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = { confirmDelete = true }) { Text(if (txn.splitOf != null) "Un-split" else "Delete") }
                // one charge, several categories: only an original purchase (not a part, not a refund) can be split
                if (txn.splitOf == null && txn.amountCents > 1) TextButton(onClick = { splitting = true }) { Text("Split…") }
                TextButton(onClick = onDone) { Text("Cancel") }
            }
        })
    if (splitting) SplitDialog(txn, cats) { splitting = false; onDone() }
    if (confirmDelete) AlertDialog(onDismissRequest = { confirmDelete = false },
        title = { Text(if (txn.splitOf != null) "Un-split this ${amountText(txn.amountCents)} part?" else "Delete ${amountText(txn.amountCents)} · ${txn.merchant}?") },
        text = { Text(when {
            txn.splitOf != null -> "This part is removed and its ${amountText(txn.amountCents)} goes back into the original purchase."
            filed(txn) -> "It's removed from the app, from your sheet (if it's there), and from what the app has learned. " +
                "If it was split, its parts go too. This can't be undone."
            else -> "It's removed from the Inbox. This can't be undone."
        }) },
        confirmButton = { TextButton(onClick = { Brain.scope.launch { Brain.delete(ctx, txn.id) }; confirmDelete = false; onDone() }) { Text("Delete") } },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } })
}

@Composable
fun Radio(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().selectable(selected, onClick = onClick).padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onClick); Text(label)
    }
}

// ---------- Month (spreadsheet layout) ----------

@Composable
fun MonthScreen(cats: List<Category>, onOpen: (Long) -> Unit) {
    val ctx = LocalContext.current
    var ym by rememberSaveable { mutableStateOf(YearMonth.now().toString()) }
    val dao = remember { AppDb.get(ctx).dao() }
    val txns by remember(ym) { dao.month(ym) }.collectAsState(initial = emptyList())
    val lines by remember(ym) { dao.lines(ym) }.collectAsState(initial = emptyList())
    val unfiled by remember(ym) { dao.unfiledBank(ym) }.collectAsState(initial = emptyList())
    val unpaidTxns by remember { dao.unpaidCard() }.collectAsState(initial = emptyList())
    val unpaidLines by remember { dao.unpaidCardLines() }.collectAsState(initial = emptyList())
    val unpaid = cardItems(unpaidTxns, unpaidLines)
    LaunchedEffect(ym) { Brain.scope.launch { Brain.startMonthLines(ctx, ym) } }
    val monthTransfers by remember(ym) { dao.transfers(ym) }.collectAsState(initial = emptyList())
    val bal by produceState<Balance?>(null, ym, txns, lines, unfiled, unpaidTxns, monthTransfers) { value = withContext(Dispatchers.IO) { Brain.monthBalance(ctx, ym) } }
    val bankCheck by produceState<Brain.BankCheck?>(null, ym, bal) { value = withContext(Dispatchers.IO) { Brain.bankCheck(ctx, ym) } }
    var paying by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    val m = YearMonth.parse(ym)
    val today = LocalDate.now()
    val isCurrent = m == YearMonth.from(today)
    val shown = cats.filter { c -> !c.archived || txns.any { it.categoryId == c.id } }
    val byCat = shown.associate { c -> c.id to txns.filter { it.categoryId == c.id } }
    val rollover = Brain.weekRollover(ctx)
    val weeksOf = shown.filter { it.period == "weekend_month" && it.budgetCents != null }
        .associate { c -> c.id to weekStatuses(m, c.budgetCents!!, byCat[c.id]!!, rollover, today) }
    val budgetTotal = shown.sumOf { it.budgetCents ?: 0L }
    val spentTotal = byCat.values.sumOf { l -> l.sumOf { it.amountCents } }
    val open = remember(ym) { mutableStateListOf<String>() }  // expanded rows
    fun toggle(key: String) { if (key in open) open -= key else open += key }

    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { ym = m.minusMonths(1).toString() }) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, "Previous month") }
            Row(Modifier.weight(1f).clickable { picking = true }.padding(vertical = 8.dp), horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically) {
                Text(m.format(DateTimeFormatter.ofPattern("MMMM yyyy")), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Icon(Icons.Filled.ArrowDropDown, "Pick a month")
            }
            IconButton(onClick = { ym = m.plusMonths(1).toString() }) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "Next month") }
        }
        if (!isCurrent) TextButton(onClick = { ym = YearMonth.now().toString() }, Modifier.align(Alignment.CenterHorizontally)) { Text("Back to this month") }
        if (picking) MonthPicker(m, onDone = { picking = false }) { ym = it.toString(); picking = false }
        // ponytail: the rings moved to Today; Plan shows the pace line and the bars below
        val budgetedIds = shown.filter { (it.budgetCents ?: 0) > 0 }.map { it.id }.toSet()
        PaceCard(budgetTotal, txns.filter { it.categoryId in budgetedIds }, m, if (isCurrent) today else null)
        BalanceCard(bal, unpaid.sumOf { it.cents }, isCurrent, { paying = true }, { checking = true }, bankCheck)
        SavingForCard(ym, lines)
        if (isCurrent) UpcomingBills(ym, lines)
        val income = lines.filter { it.section == "income" && !it.deleted && !isComputed(it) }
        Fold("income", "Income: ${money(income.sumOf { it.actualCents ?: 0L })} in", "${income.count { (it.actualCents ?: 0L) != 0L }} of ${income.size} lines",
            mark = { RowMark("$") }) {
            LinesBlock("Income", "income", ym, lines, bal)
        }
        val bills = lines.filter { it.section == "fixed" && !it.deleted && !isComputed(it) }
        val next = dueBills(lines, m) { Reminders.dueDay(ctx, it) }.filter { !it.due.isBefore(today) }.minByOrNull { it.due }
        Fold("bills", "Bills: ${bills.count { it.actualCents != null }} of ${bills.size} paid",
            next?.let { "Next: ${it.line.name}, ${dueLabel(it.due, today)}" } ?: "${money(bills.sumOf { it.actualCents ?: 0L })} paid",
            mark = { if (bills.all { it.actualCents != null }) RowMark(icon = Icons.Default.Check) else RowMark("${bills.count { it.actualCents == null }}") }) {
            LinesBlock("Monthly bills", "fixed", ym, lines)
        }
        Text("Spending", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp))
        Text("Tap a category to see its charges.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        // one card, as in the mockup: a row per category with a short bar in its color (the same colors as Today's rings)
        val colors = categoryColors()
        val budgetedList = cats.filter { !it.archived && (it.budgetCents ?: 0) > 0 }
        fun leftOf(spent: Long, budget: Long) = if (spent > budget) "${money(spent - budget)} over" else "${money(budget - spent)} left"
        Card(Modifier.fillMaxWidth().padding(vertical = 8.dp), shape = RoundedCornerShape(20.dp)) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                shown.forEachIndexed { i, c ->
                    if (i > 0) HorizontalDivider()
                    val mine = byCat[c.id]!!; val spent = mine.sumOf { it.amountCents }; val budget = c.budgetCents
                    val color = budgetedList.indexOf(c).takeIf { it >= 0 }?.let { colors[it % colors.size] } ?: MaterialTheme.colorScheme.onSurfaceVariant
                    val weeks = weeksOf[c.id]
                    val cw = weeks?.let { if (isCurrent) currentWeek(it, today) else null }
                    PlanRow(c.name, when {
                        budget == null -> "${mine.size} charge${if (mine.size == 1) "" else "s"}"
                        cw != null -> "Weekend ${cw.week} of ${weeks.size} · ${leftOf(cw.spent, cw.budget)}"
                        else -> leftOf(spent, budget) + " of ${money(budget)}"
                    }, cw?.spent ?: spent, cw?.budget ?: budget, color, { toggle(c.id) }, expanded = c.id in open)  // a weekend budget's bar shows this weekend
                    if (c.id in open) {
                        weeks?.forEach { w ->
                            PlanRow("Wk ${w.week} · ${dayRange(w.days)}", leftOf(w.spent, w.budget) + " of ${money(w.budget)}", w.spent, w.budget, color,
                                { toggle("${c.id}#${w.week}") }, indent = true, expanded = "${c.id}#${w.week}" in open)
                            if ("${c.id}#${w.week}" in open) Charges(mine.filter { it.funWeek == w.week }, onOpen)
                        }
                        if (weeks == null) Charges(mine, onOpen) else mine.filter { it.funWeek == null }.takeIf { it.isNotEmpty() }?.let { Charges(it, onOpen) }
                    }
                }
                HorizontalDivider()
                Row(Modifier.fillMaxWidth().padding(vertical = 14.dp)) {
                    Text("Variable spending", Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                    Text("${money(spentTotal)} of ${money(budgetTotal)}", fontWeight = FontWeight.SemiBold)
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
    if (paying) CardPaymentDialog(unpaid) { paying = false }
    if (checking) bal?.let { BankCheckDialog(it, ym, lines, unfiled, unpaid.sumOf { u -> u.cents }) { checking = false } }
}

/** A category's budget as a ring. week: the current Fun week, shown instead of the month's leftover. */
@Composable
fun BudgetRing(name: String, spent: Long, budget: Long, week: WeekStatus?, modifier: Modifier, onClick: () -> Unit, color: Color? = null) {
    Column(modifier.clickable(onClick = onClick).padding(horizontal = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(76.dp), contentAlignment = Alignment.Center) {
            // the category's own color until it's near or over budget (amber, red)
            CircularProgressIndicator(progress = { (spent.toFloat() / budget).coerceIn(0f, 1f) }, Modifier.fillMaxSize(),
                color = if (color != null && spent * 10 < budget * 9) color else budgetColor(spent, budget),
                trackColor = MaterialTheme.colorScheme.surface, strokeWidth = 8.dp, gapSize = 0.dp)
        }
        Text(name, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        val (b, s) = week?.let { it.budget to it.spent } ?: (budget to spent)
        Text((if (s > b) "${money(s - b)} over" else "${money(b - s)} left") + (week?.let { " · Wk ${it.week}" } ?: ""),
            style = MaterialTheme.typography.bodySmall, color = if (s > b) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
fun BudgetRow(label: String, spent: Long, budget: Long?, bold: Boolean, expanded: Boolean? = null, onClick: (() -> Unit)? = null) {
    Column((if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(vertical = 3.dp)) {
        Row {
            Text((expanded?.let { if (it) "▾ " else "▸ " } ?: "") + label, Modifier.weight(1f), fontWeight = if (bold) FontWeight.SemiBold else null)
            Text(if (budget != null) "${money(spent)} / ${money(budget)}" else money(spent), fontWeight = if (bold) FontWeight.SemiBold else null)
        }
        if (budget != null) {
            val over = spent > budget
            // a rollover week can have a zero or negative budget: no bar, but still say it's over
            if (budget > 0) LinearProgressIndicator(progress = { (spent.toFloat() / budget).coerceIn(0f, 1f) }, Modifier.fillMaxWidth().padding(top = 2.dp),
                color = budgetColor(spent, budget), drawStopIndicator = {})
            Text(if (over) "${money(spent - budget)} over" else "${money(budget - spent)} left",
                style = MaterialTheme.typography.bodySmall, color = if (over) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The charges behind a Month row, oldest first; tap one to open it. */
@Composable
fun Charges(charges: List<Txn>, onOpen: (Long) -> Unit) {
    if (charges.isEmpty()) Text("No charges yet.", Modifier.padding(start = 16.dp, bottom = 6.dp),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    for (t in charges.sortedWith(compareBy({ it.date }, { it.id }))) Row(
        Modifier.fillMaxWidth().clickable { onOpen(t.id) }.padding(start = 16.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(LocalDate.parse(t.date).format(DateTimeFormatter.ofPattern("MMM d")), Modifier.width(52.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Column(Modifier.weight(1f)) {
            Text(describe(t.merchant, t.note), style = MaterialTheme.typography.bodyMedium)
            t.account?.let { Text(it + when {
                    !isCard(t) || t.cardPaid -> ""
                    bankPart(t) > 0 -> " · ${money(bankPart(t))} of ${money(t.amountCents)} paid off"
                    else -> " · on card, not paid off"
                },
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        Text(amountText(t.amountCents), style = MaterialTheme.typography.bodyMedium)
    }
}

// ---------- Categories ----------

@Composable
fun CategoriesScreen(cats: List<Category>) {
    var editing by remember { mutableStateOf<Category?>(null) }
    Scaffold(floatingActionButton = {
        FloatingActionButton(onClick = { editing = Category("", "", "", null, "month", "auto", sort = cats.size) }) { Icon(Icons.Default.Add, "Add category") }
    }) { pad ->
        LazyColumn(Modifier.padding(pad).fillMaxSize(), contentPadding = PaddingValues(16.dp, 16.dp, 16.dp, 96.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(cats, key = { it.id }) { c ->
                Card(Modifier.fillMaxWidth().clickable { editing = c }) {
                    Column(Modifier.padding(12.dp)) {
                        Row {
                            Text(c.name + if (c.archived) " (archived)" else "", Modifier.weight(1f), fontWeight = FontWeight.Medium,
                                color = if (c.archived) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface)
                            Text(c.budgetCents?.let { money(it) + if (c.period == "weekend_month") " / mo by weekend" else " / mo" } ?: "")
                        }
                        Text(c.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
    editing?.let { CategoryDialog(it, cats) { editing = null } }
}

private fun slug(name: String, taken: Set<String>): String {
    val base = name.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').ifEmpty { "category" }
    return generateSequence(1) { it + 1 }.map { if (it == 1) base else "${base}_$it" }.first { it !in taken }
}

@Composable
fun CategoryDialog(c: Category, all: List<Category>, onDone: () -> Unit) {
    val ctx = LocalContext.current
    val isNew = c.id.isEmpty()
    var name by remember { mutableStateOf(c.name) }
    var desc by remember { mutableStateOf(c.description) }
    var budget by remember { mutableStateOf(c.budgetCents?.let { "%.2f".format(it / 100.0) } ?: "") }
    var period by remember { mutableStateOf(c.period) }
    var predict by remember { mutableStateOf(c.predict) }
    var keywords by remember { mutableStateOf(c.keywords.replace("|", ", ")) }
    var requireKw by remember { mutableStateOf(c.requireKeyword) }
    var archived by remember { mutableStateOf(c.archived) }
    var mergeInto by remember { mutableStateOf<Category?>(null) }

    AlertDialog(onDismissRequest = onDone, title = { Text(if (isNew) "New category" else "Edit category") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true)
                OutlinedTextField(desc, { desc = it }, label = { Text("Description (in your words; the LLM reads this)") }, minLines = 2)
                OutlinedTextField(budget, { budget = it }, label = { Text("Monthly budget ($, blank = none)") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                Text("Budget period", style = MaterialTheme.typography.labelLarge)
                Radio("Calendar month", period == "month") { period = "month" }
                Radio("By weekend (Fun week rule)", period == "weekend_month") { period = "weekend_month" }
                Text("Prediction", style = MaterialTheme.typography.labelLarge)
                Radio("Auto: can be suggested", predict == "auto") { predict = "auto" }
                Radio("Fallback: the \"not sure\" button", predict == "fallback_only") { predict = "fallback_only" }
                Radio("Manual: only once a merchant's history shows it", predict == "manual_only") { predict = "manual_only" }
                OutlinedTextField(keywords, { keywords = it }, label = { Text("Keywords (comma separated)") })
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(requireKw, { requireKw = it }); Text("Only suggest for new merchants on a keyword match")
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(archived, { archived = it }); Spacer(Modifier.width(8.dp)); Text("Archived (hidden from buttons, history kept)")
                }
                if (!isNew) {
                    Text("Merge into…", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (o in all.filter { it.id != c.id && !it.archived }) AssistChip(onClick = { mergeInto = o }, label = { Text(o.name) })
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = name.isNotBlank(), onClick = {
                val saved = c.copy(
                    id = if (isNew) slug(name, all.map { it.id }.toSet()) else c.id,
                    name = name.trim(), description = desc.trim(),
                    budgetCents = budget.toDoubleOrNull()?.let { Math.round(it * 100) }, period = period, predict = predict,
                    keywords = keywords.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.joinToString("|"),
                    requireKeyword = requireKw, archived = archived)
                Brain.scope.launch { AppDb.get(ctx).dao().save(saved); Brain.reload(ctx) }
                onDone()
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDone) { Text("Cancel") } })

    mergeInto?.let { target ->
        AlertDialog(onDismissRequest = { mergeInto = null }, title = { Text("Merge ${c.name} into ${target.name}?") },
            text = { Text("Every transaction filed as ${c.name} moves to ${target.name}, and ${c.name} is archived. This can't be undone.") },
            confirmButton = { TextButton(onClick = { Brain.scope.launch { Brain.merge(ctx, c, target.id) }; mergeInto = null; onDone() }) { Text("Merge") } },
            dismissButton = { TextButton(onClick = { mergeInto = null }) { Text("Cancel") } })
    }
}

// ---------- Settings ----------

@Composable
fun SettingsScreen(onCategories: () -> Unit = {}) {
    val ctx = LocalContext.current
    val dao = remember { AppDb.get(ctx).dao() }
    val prefs = remember { Brain.prefs(ctx) }
    var threshold by remember { mutableFloatStateOf(Brain.threshold(ctx).toFloat()) }
    var light by remember { mutableStateOf(Brain.isLight(ctx)) }
    var banks by remember { mutableStateOf(Brain.enabledBanks(ctx)) }
    var sheetLink by remember { mutableStateOf(Sheets.sheetId(ctx)?.let { "https://docs.google.com/spreadsheets/d/$it" }.orEmpty()) }
    var connected by remember { mutableStateOf(prefs.getBoolean("google_connected", false)) }
    var sheetStatus by remember { mutableStateOf(prefs.getString("sheet_status", "").orEmpty()) }
    fun onConnected(ok: Boolean) {
        connected = ok; prefs.edit().putBoolean("google_connected", ok).apply()
        if (ok) { Sheets.schedule(ctx); Brain.scope.launch { sheetStatus = Sheets.sync(ctx, Sheets.Mode.PREVIEW) } }
    }
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        onConnected(runCatching { GoogleAuth.client(ctx).getAuthorizationResultFromIntent(res.data).accessToken != null }.getOrDefault(false))
    }
    fun connect() {
        GoogleAuth.authorize(ctx)
            .addOnSuccessListener { r ->
                if (r.hasResolution()) consent.launch(IntentSenderRequest.Builder(r.pendingIntent!!.intentSender).build()) else onConnected(true)
            }
            .addOnFailureListener { sheetStatus = "Couldn't connect: ${it.message}" }
    }
    var status by remember { mutableStateOf("") }
    var alertStatus by remember { mutableStateOf("") }
    val history by remember { dao.historyCount() }.collectAsState(initial = 0)
    val alerts by remember { dao.alerts() }.collectAsState(initial = emptyList())
    var listening by remember { mutableStateOf(false) }
    LifecycleResumeEffectCompat { listening = ctx.packageName in NotificationManagerCompat.getEnabledListenerPackages(ctx) }

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) Brain.scope.launch {
            status = runCatching {
                val text = ctx.contentResolver.openInputStream(uri)!!.bufferedReader().readText()
                "Imported ${Brain.importHistory(ctx, text)} purchases."
            }.getOrElse { "Import failed: ${it.message}" }
        }
    }

    val parsed = alerts.count { it.txnId != null }
    val sheetOn = connected && Sheets.idFrom(sheetLink) != null
    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Settings", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Card(Modifier.fillMaxWidth().padding(vertical = 8.dp).clickable(onClick = onCategories)) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Categories and budgets", fontWeight = FontWeight.SemiBold)
                    Text("Add, edit or archive categories", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
            }
        }
        SettingsSection("Appearance", when (Appearance.mode.value) { "light" -> "Light"; "dark" -> "Dark"; else -> "System default" }) {
            for ((m, label) in listOf("system" to "System default", "light" to "Light", "dark" to "Dark")) Row(
                Modifier.fillMaxWidth().selectable(Appearance.mode.value == m) { Appearance.set(ctx, m) }.padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                RadioButton(Appearance.mode.value == m, null)
                Column(Modifier.padding(start = 8.dp)) {
                    Text(label)
                    if (m == "system") Text("Matches your phone's light or dark setting", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        PrivacySettings()
        SettingsSection("Bank alerts", if (listening) "On · ${banks.size} apps" else "Notification access is off") {
            Text(if (listening) "Notification access is on. Alerts from the apps below are read as they arrive."
                 else "Notification access is off, so bank alerts can't be read.")
            OutlinedButton(onClick = { ctx.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }) { Text("Notification access settings") }
            BankPicker(banks) { banks = it; prefs.edit().putStringSet("banks", it).apply() }
        }

        SettingsSection("How much it asks",
            (if (light) "Light" else "Strict") + " · " + (if (threshold >= 1f) "auto-file off" else "auto-file at ${"%.2f".format(threshold)}")) {
            ModePicker(light) {
                light = it; threshold = Brain.defaultThreshold(it)
                prefs.edit().putString("mode", if (it) "light" else "strict").putFloat("auto_file", threshold).apply()
                Brain.scope.launch { Brain.refreshReview(ctx) }
            }
            Text("Auto-file", style = MaterialTheme.typography.labelLarge)
            Text(if (threshold >= 1f) "Off: always ask." else "File automatically at confidence ≥ ${"%.2f".format(threshold)} (undo from the Inbox).")
            Slider(threshold, { threshold = Math.round(it * 100) / 100f; prefs.edit().putFloat("auto_file", threshold).apply() }, valueRange = 0.5f..1f, steps = 49)
        }

        var weekMode by remember { mutableStateOf(Brain.loadFunWeekMode(ctx)) }
        var rollover by remember { mutableStateOf(Brain.weekRollover(ctx)) }
        SettingsSection("Fun weeks", weekMode.label + if (rollover) " · rollover on" else "") {
            Text("How a weekend budget like Fun is split into weeks. Changing this affects new purchases and the Month view; " +
                "purchases already filed keep their week.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            for (m in FunWeekMode.entries) Column {
                Radio(m.label, weekMode == m) { weekMode = m; Brain.setFunWeekMode(ctx, m) }
                Text(m.detail, Modifier.padding(start = 48.dp), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(rollover, { on -> rollover = on; prefs.edit().putBoolean("week_rollover", on).apply() })
                Column {
                    Text("Roll over to the next week")
                    Text("What a week doesn't spend is added to the next week's budget, and overspending comes out of it. " +
                        "Resets each month.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        var recap by remember { mutableStateOf(Reminders.recapOn(ctx)) }
        var billAlerts by remember { mutableStateOf(Reminders.billsOn(ctx)) }
        SettingsSection("Reminders", listOfNotNull("Monday recap".takeIf { recap }, "bill alerts".takeIf { billAlerts }).joinToString(" · ").ifEmpty { "Off" }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(recap, { on -> recap = on; prefs.edit().putBoolean("recap_on", on).apply() })
                Column {
                    Text("Monday recap")
                    Text("How the weekend's Fun went, this week's Fun budget, and where each other budget stands. " +
                        "Monday around 9am (Tuesday if the phone missed Monday).",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            TextButton(onClick = { Brain.scope.launch { Reminders.sendRecap(ctx) } }) { Text("Send a sample recap") }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(billAlerts, { on -> billAlerts = on; prefs.edit().putBoolean("bill_reminders_on", on).apply() })
                Column {
                    Text("Bill reminders")
                    Text("A notification ${Reminders.BILL_SOON_DAYS} days before an unpaid bill is due. Set due days in Month > Monthly bills.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        var pay by remember { mutableStateOf(Brain.paySchedule(ctx)) }
        var payday by remember { mutableStateOf(Brain.payAnchor(ctx)?.toString().orEmpty()) }
        SettingsSection("Pay schedule", pay?.label ?: "Not set") {
            PayPicker(pay, payday) { s, a ->
                pay = s; payday = a
                Brain.setPaySchedule(ctx, s, runCatching { LocalDate.parse(a.trim()) }.getOrNull())
            }
        }

        val goals = remember { loadGoals(ctx) }
        if (goals.isNotEmpty()) SettingsSection("Goals", "${goals.size} · ${money(goals.sumOf { it.monthlyCents })} a month") { GoalsSummary(goals) }

        SettingsSection("New merchants (Claude)", if (BankSync.backend(ctx).isNotBlank()) "On" else "Needs Bank sync") {
            Text("Merchants the app has never seen are identified by Claude through BudgetMe's server, the same one the bank sync " +
                "uses (signed in with Google). Only the merchant, amount, date, account and payment note are sent, plus your category " +
                "descriptions and example merchant names; the server keeps none of it. Claude's guesses are never filed without you.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        SettingsSection("Google Sheet", if (sheetOn) "Connected" else "Not connected") {
            Text("Purchases you file are written into your budget sheet's month tab, and edits, additions and deletions you make in " +
                "the sheet come back to the app. Last, this and next month sync; a new month's tab is copied from TEMPLATE. " +
                "Categories without a section in the sheet stay in the app only. Column A holds the app's row ids (#123).",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(sheetLink, { v ->
                sheetLink = v
                Sheets.idFrom(v).let { id -> prefs.edit().apply { if (id != null) putString("sheet_id", id) else remove("sheet_id") }.apply() }
            }, label = { Text("Spreadsheet link") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                isError = sheetLink.isNotBlank() && Sheets.idFrom(sheetLink) == null)
            // the account on its own row, then Preview and Sync now side by side (three in a row didn't fit)
            OutlinedButton(onClick = { connect() }, Modifier.fillMaxWidth()) { Text(if (connected) "Reconnect Google" else "Connect Google account") }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(enabled = sheetOn, modifier = Modifier.weight(1f), onClick = {
                    sheetStatus = "Checking…"; Brain.scope.launch { sheetStatus = Sheets.sync(ctx, Sheets.Mode.PREVIEW) }
                }) { Text("Preview") }
                Button(enabled = sheetOn, modifier = Modifier.weight(1f), onClick = {
                    sheetStatus = "Syncing…"; Brain.scope.launch { sheetStatus = Sheets.sync(ctx, Sheets.Mode.MANUAL) }
                }) { Text("Sync now") }
            }
            if (sheetStatus.isNotEmpty()) Text(sheetStatus, style = MaterialTheme.typography.bodySmall)
            prefs.getString("sheet_note", null)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }

        BankSettings()

        SettingsSection("History", "$history purchases imported") {
            Text("Import replaces them.")
            OutlinedButton(onClick = { pick.launch(arrayOf("text/*", "application/octet-stream")) }) { Text("Import labeled_transactions.csv") }
            if (status.isNotEmpty()) Text(status)
        }

        SettingsSection("Switching phones", "Backup and new-phone checklist") {
            Text("Purchases, categories and settings back up to your Google account about once a day (Android Settings > " +
                "Google > Backup; tap \"Back up now\" on the old phone before you switch). Restore that backup when you set up the " +
                "new phone, then install BudgetMe from the same computer (docs/SWITCHING_PHONES.md) and it comes back with your data. " +
                "Your Google Sheet is a second copy either way.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("On the new phone:", style = MaterialTheme.typography.labelLarge)
            TurnOnChecklist(banks, sheetDone = sheetOn)
        }

        SettingsSection("Captured alerts", "${alerts.size} alerts · ${alerts.size - parsed} not parsed") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(modifier = Modifier.weight(1f), onClick = { Brain.scope.launch { alertStatus = "Parsed ${Brain.reparse(ctx)} more alerts." } }) { Text("Parse again") }
                OutlinedButton(enabled = alerts.isNotEmpty(), modifier = Modifier.weight(1f), onClick = {
                    val dump = alerts.joinToString("\n") { "${it.pkg}\t${if (it.txnId != null) "parsed" else "UNPARSED"}\t${it.title}\t${it.text}" }
                    ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("alerts", dump))
                }) { Text("Copy all") }
            }
            if (alertStatus.isNotEmpty()) Text(alertStatus)
            Text("Every notification from the bank apps, raw. Share these to write exact per-bank parsers.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            for (a in alerts) Column {
                Text("${BANKS[a.pkg]?.label ?: a.pkg} · ${if (a.txnId != null) "parsed" else "not parsed"}", style = MaterialTheme.typography.labelMedium)
                Text("${a.title} — ${a.text}", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** Settings group: a tappable header with a one-line summary; the controls show when it's open. Starts closed. */
@Composable
fun SettingsSection(title: String, summary: String, content: @Composable ColumnScope.() -> Unit) =
    // the same card as Plan's rows: title and summary aligned, a chevron, the content inside the card
    Fold("settings:$title", title, summary) { Column(verticalArrangement = Arrangement.spacedBy(12.dp), content = content) }

/** Checklist line: true = done, false = still to do, null = the app can't tell. action: button that opens the right place. */
@Composable
fun Check(done: Boolean?, text: String, action: Pair<String, () -> Unit>? = null) = Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    Text(when (done) { true -> "✓"; false -> "○"; null -> "•" },
        color = if (done == true) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
    Column(Modifier.weight(1f)) {
        Text(text, style = MaterialTheme.typography.bodyMedium)
        if (action != null && done != true) TextButton(onClick = action.second, contentPadding = PaddingValues(0.dp)) { Text(action.first) }
    }
}

/**
 * Everything outside the app that has to be on for it to work. Shown at the end of first-run setup and in
 * Settings > Switching phones. sheetDone: null = optional, set up later in Settings.
 */
@Composable
fun TurnOnChecklist(banks: Set<String>, sheetDone: Boolean?) {
    val ctx = LocalContext.current
    var listening by remember { mutableStateOf(false) }
    var notifs by remember { mutableStateOf(false) }
    LifecycleResumeEffectCompat {
        listening = ctx.packageName in NotificationManagerCompat.getEnabledListenerPackages(ctx)
        notifs = NotificationManagerCompat.from(ctx).areNotificationsEnabled()
    }
    Check(notifs, "Notifications allowed, so BudgetMe can ask you about each purchase", "Allow notifications" to {
        ctx.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName))
    })
    Check(listening, "Notification access on, so BudgetMe can read your bank alerts", "Turn on notification access" to {
        ctx.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
    })
    // Android won't show another app's settings, so a bank is ticked once a notification from it has actually arrived.
    val heard by remember { AppDb.get(ctx).dao().alertApps() }.collectAsState(initial = emptyList())
    for (pkg in banks) {
        val name = BANKS[pkg]?.label ?: pkg
        val open = ctx.packageManager.getLaunchIntentForPackage(pkg)
        Check(if (pkg in heard) true else null, "$name: purchase alerts on, as push notifications, at the lowest amount" +
            if (pkg in heard) "" else ". Ticks after the first $name alert arrives.",
            open?.let { "Open $name" to { ctx.startActivity(it) } })
    }
    Check(sheetDone, "Optional: Google Sheet linked and Google account connected (Settings > Google Sheet)")
}

/** Re-check something whenever the screen resumes (e.g. coming back from system settings). */
@Composable
fun LifecycleResumeEffectCompat(block: () -> Unit) {
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e -> if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) block() }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
}

// ---------- Setup ----------

private fun installed(ctx: Context, pkg: String) = runCatching { ctx.packageManager.getPackageInfo(pkg, 0); true }.getOrDefault(false)

@Composable
fun ModePicker(light: Boolean, onChange: (Boolean) -> Unit) {
    Radio("Light: files purchases it's confident about without asking, and keeps one quiet \"N to review\" reminder for the rest", light) { onChange(true) }
    Radio("Strict: a notification with category buttons for every purchase it isn't sure about", !light) { onChange(false) }
}

@Composable
fun BankPicker(selected: Set<String>, onChange: (Set<String>) -> Unit) {
    val ctx = LocalContext.current
    val apps = remember { BANKS.entries.sortedByDescending { installed(ctx, it.key) }.map { it to installed(ctx, it.key) } }
    for ((e, inst) in apps) Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(e.key in selected, { on -> onChange(if (on) selected + e.key else selected - e.key) })
        Column {
            Text(e.value.label)
            val notes = listOfNotNull(if (!inst) "not installed" else null, if (!e.value.tested) "alert format not tested yet" else null)
            if (notes.isNotEmpty()) Text(notes.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * First run: a walkthrough (income, bills, spending, goals, budget) that ends in personalized categories, then light/strict
 * and bank apps. On an install that already has categories (from before setup existed), only the last step is asked.
 */
@Composable
fun SetupScreen(onDone: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val existing by produceState<Boolean?>(null) { value = AppDb.get(ctx).dao().categoryList().isNotEmpty() }
    val hasCategories = existing ?: return
    val catalog = rememberGuideCatalog()
    val g = remember { GuideState(catalog.goals) }
    // Plaid Link only works in the live app (the backend registers its package), so test copies under another id skip the bank step.
    val steps = listOfNotNull("Bank".takeIf { ctx.packageName == "com.budgetme" }, "Income", "Bills", "Spending", "Goals", "Budget", "Alerts")
    var step by remember { mutableIntStateOf(if (hasCategories) steps.lastIndex else 0) }
    var light by remember { mutableStateOf(!hasCategories) }
    var banks by remember { mutableStateOf(if (hasCategories) Brain.enabledBanks(ctx) else BANKS.keys.filter { installed(ctx, it) }.toSet()) }
    var pay by remember { mutableStateOf<PaySchedule?>(null) }
    var payday by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }

    // Last: choices are saved; walk through what has to be turned on outside the app.
    if (saved) return Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp).systemBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Turn these on", style = MaterialTheme.typography.headlineSmall)
        Text("BudgetMe works from your bank's purchase alerts, so a few switches outside the app need to be on. " +
            "Each one opens the right place; come back here when it's done.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        TurnOnChecklist(banks, sheetDone = null)
        Button(modifier = Modifier.padding(top = 8.dp), onClick = onDone) { Text("Start using BudgetMe") }
        Text("This list is also in Settings > Switching phones.", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        // Test builds only: wipe this install's data to walk through setup again (Android closes the app; reopen it).
        if (ctx.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            var confirmReset by remember { mutableStateOf(false) }
            TextButton(onClick = { confirmReset = true }) { Text("Start setup over (test builds)") }
            if (confirmReset) AlertDialog(onDismissRequest = { confirmReset = false }, title = { Text("Start over?") },
                text = { Text("Everything this install has saved is erased and the app closes. Open it again to start setup from the beginning.") },
                confirmButton = { TextButton(onClick = { ctx.getSystemService(android.app.ActivityManager::class.java).clearApplicationUserData() }) { Text("Erase and close") } },
                dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("Cancel") } })
        }
    }

    fun finish() {
        saving = true
        scope.launch {
            withContext(Dispatchers.IO) {
                if (hasCategories) pay?.let { Brain.setPaySchedule(ctx, it, runCatching { LocalDate.parse(payday.trim()) }.getOrNull()) }
                else {
                    g.pay?.let { Brain.setPaySchedule(ctx, it, g.anchor()) }
                    val month = YearMonth.now().toString()
                    saveGuide(ctx, g.categories(catalog), guideLines(month, if (g.pay != null) parseCents(g.paycheck) ?: 0L else 0,
                        (parseCents(g.other) ?: 0L) / 12, g.billList()), g.savedGoals(catalog))
                }
                Brain.setup(ctx, "starter_categories.json", light, banks)  // categories exist by now, so the template isn't used
                if (!hasCategories) Brain.startMonthLines(ctx, YearMonth.now().toString())  // Paycheck 2.. for the schedule
            }
            saved = true
        }
    }

    key(step) { Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp).systemBarsPadding(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!hasCategories) Text("Step ${step + 1} of ${steps.size} · ${steps[step]}", style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary)
        when (steps[step]) {
            "Bank" -> BankStep(g)
            "Income" -> IncomeStep(g, catalog)
            "Bills" -> BillsStep(g, catalog)
            "Spending" -> SpendingStep(g, catalog)
            "Goals" -> GoalsStep(g, catalog)
            "Budget" -> BudgetStep(g, catalog)
            else -> {
                Text(if (hasCategories) "Set up BudgetMe" else "Purchase alerts", style = MaterialTheme.typography.headlineSmall)
                Text("Every purchase gets filed into your own categories, as it happens. Everything stays on this phone.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("How much should it ask?", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
                ModePicker(light) { light = it }
                if (hasCategories) {
                    Text("How often are you paid?", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
                    PayPicker(pay, payday) { s, a -> pay = s; payday = a }
                }
                Text("Bank apps to listen to", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
                Text("Purchase alerts must be turned on in each bank's own app.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                BankPicker(banks) { banks = it }
            }
        }
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (step > 0 && !hasCategories) OutlinedButton(onClick = { step-- }) { Text("Back") }
            if (step < steps.lastIndex) Button(onClick = { if (steps[step] == "Goals") g.suggest(catalog); step++ }) { Text("Next") }
            else Button(enabled = !saving, onClick = ::finish) { Text("Finish") }
        }
    } }
}

/** Tap the month name: a year with ‹ › and its 12 months. Months with nothing in them are greyed out. */
@Composable
fun MonthPicker(current: YearMonth, onDone: () -> Unit, onPick: (YearMonth) -> Unit) {
    val ctx = LocalContext.current
    val now = YearMonth.now()
    val withData by produceState(emptySet<String>()) { value = withContext(Dispatchers.IO) { AppDb.get(ctx).dao().allMonths().toSet() } }
    val first = withData.minOrNull()?.let(YearMonth::parse)?.year ?: current.year
    val last = maxOf(now.year, withData.maxOrNull()?.let(YearMonth::parse)?.year ?: now.year)
    var year by remember { mutableIntStateOf(current.year) }
    AlertDialog(onDismissRequest = onDone,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { year-- }, enabled = year > first) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, "Previous year") }
                Text("$year", Modifier.weight(1f), textAlign = TextAlign.Center)
                IconButton(onClick = { year++ }, enabled = year < last) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "Next year") }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (row in (1..12).chunked(3)) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (mo in row) {
                        val ym = YearMonth.of(year, mo)
                        val label = ym.format(DateTimeFormatter.ofPattern("MMM"))
                        val enabled = ym.toString() in withData || ym == now
                        if (ym == current) Button(onClick = { onPick(ym) }, Modifier.weight(1f)) { Text(label) }
                        else OutlinedButton(onClick = { onPick(ym) }, Modifier.weight(1f), enabled = enabled) { Text(label) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onPick(now) }) { Text("This month") } },
        dismissButton = { TextButton(onClick = onDone) { Text("Cancel") } })
}
